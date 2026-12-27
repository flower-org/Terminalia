package com.terminalia.db;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Snapshot.Permission;
import com.terminalia.tool.Access;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** Tools and permissions. Only the import writes them. */
public final class ToolStore {
  private static final Logger LOGGER = LogManager.getLogger(ToolStore.class);
  private static final TypeReference<Map<String, Limit>> LIMITS = new TypeReference<>() {};

  /** A name that isn't known or is there twice, or an empty number, could have been a limit. */
  private static final JsonMapper STRICT =
      Json.MAPPER
          .rebuild()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          .build();

  /** Numbers as they're written, not rounded to a double. */
  private static final JsonMapper EXACT =
      Json.MAPPER
          .rebuild()
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  /** Of the 65,535 bytes the column has. */
  private static final int MAX_DETAILS = 60_000;

  /** Each tool with the definition that's launched now. Terminals may have had earlier ones, which stay as well. */
  static final String CURRENT =
      " FROM tools t JOIN tool_versions v ON v.tool_id = t.id AND v.version = t.version";

  /** All tools with their zone, and the system if they're in one: the parent is either. */
  private static final String TOOLS =
      "SELECT t.id AS tool_id, t.version, v.definition, parent.id AS parent_id, zone.name AS zone_name,"
          + " IF(parent.id = zone.id, NULL, parent.name) AS system_name, zone.recording_optional, NULL AS role_id,"
          + " NULL AS setting_id, NULL AS launch, NULL AS limits, s.id AS scope_id, zone.id AS zone_id, s.name AS tool_name"
          + CURRENT + " JOIN scopes s ON s.id = t.scope_id JOIN scopes parent ON parent.id = s.parent_id"
          + " JOIN scopes zone ON zone.id = COALESCE(parent.parent_id, parent.id) WHERE s.retired = 0";

  /**
   * What the user's roles say about launches, in rows without a tool. It's in the same statement as the tools, as these
   * never go with the settings before or after an import, but not joined, as that reads every tool for each setting.
   */
  private static final String SETTINGS =
      " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, p.role_id, p.scope_id, p.launch, p.limits, NULL, NULL,"
          + " NULL FROM user_roles ur JOIN role_permissions p ON p.role_id = ur.role_id WHERE ur.user_id = ?"
          + " AND (p.launch IS NOT NULL OR p.limits IS NOT NULL)";

  /** What a user's roles say of recordings, and all zones and systems, with whether all may replay their own there. */
  private static final String RECORDING_RIGHTS =
      "SELECT p.role_id, p.scope_id, p.own_recordings, p.others_recordings FROM user_roles ur"
          + " JOIN role_permissions p ON p.role_id = ur.role_id WHERE ur.user_id = ?"
          + " AND (p.own_recordings IS NOT NULL OR p.others_recordings IS NOT NULL)"
          // MySQL only combines text of the same character set
          + " UNION ALL SELECT NULL, id, IF(own_replay = 1, _ascii 'REPLAY' COLLATE ascii_bin, NULL), NULL FROM scopes"
          + " WHERE kind IN ('ZONE', 'SYSTEM')";

  private final Database database;

  public ToolStore(Database database) {
    this.database = database;
  }

  /** The tools the user may run, by name. */
  public CompletableFuture<List<ToolAccess>> permitted(String userId) {
    return database
        .read(
            c ->
                c.preparedQuery(TOOLS + SETTINGS + " ORDER BY tool_name, tool_id").execute(Tuple.of(userId)))
        .thenApply(ToolStore::access);
  }

  public CompletableFuture<Optional<ToolAccess>> permitted(String userId, String toolId) {
    return database
        .read(
            c ->
                c.preparedQuery(TOOLS + " AND t.id = ?" + SETTINGS).execute(Tuple.of(toolId, userId)))
        .thenApply(rows -> access(rows).stream().findFirst());
  }

  /** Only for {@link Access#recordings}: it has nothing about launches. */
  public CompletableFuture<Access> recordingAccess(String userId) {
    return database
        .read(c -> c.preparedQuery(RECORDING_RIGHTS).execute(Tuple.of(userId)))
        .thenApply(
            rows -> {
              Access access = new Access();
              for (Row row : rows) {
                String role = row.getString(0);
                String scope = row.getString(1);
                if (role == null) {
                  access.addPlace(scope);
                  if (row.getString(2) != null) {
                    access.setOwnReplay(scope);
                  }
                } else {
                  access.setRecordings(
                      role, scope, level(role, scope, row.getString(2)), level(role, scope, row.getString(3)));
                }
              }
              return access;
            });
  }

  /** Null if it's inherited. Like {@link #launch}, what can't be understood allows nothing. */
  private static Access.@Nullable Level level(String role, String scope, @Nullable String level) {
    if (level == null) {
      return null;
    }
    try {
      return Access.Level.valueOf(level);
    } catch (IllegalArgumentException e) {
      LOGGER.error("Role {} gives no access to recordings of {}, as its setting isn't valid", role, scope);
      return Access.Level.NONE;
    }
  }

  private static List<ToolAccess> access(RowSet<Row> rows) {
    Access access = new Access();
    List<Row> tools = new ArrayList<>();
    for (Row row : rows) {
      String role = row.getString(7);
      if (role == null) {
        tools.add(row);
        continue;
      }
      Access.Launch launch = launch(role, row.getString(8), row.getString(9), row.getString(10));
      if (launch != null) {
        access.setLaunch(role, row.getString(8), launch);
      }
    }
    return tools.stream()
        // The others needn't be read any further
        .filter(row -> access.hasLaunches(row.getString(11), row.getString(3), row.getString(12)))
        .map(row -> usable(row, access))
        .flatMap(Optional::stream)
        .toList();
  }

  /** Empty also if its definition can't be read, or lacks something: the other tools can still be used. */
  private static Optional<ToolAccess> usable(Row row, Access access) {
    try {
      return access(row, access);
    } catch (RuntimeException e) {
      // Only its kind, as the message could have values in it
      LOGGER.error(
          "Tool {} can't be used until it's corrected and imported again: its definition isn't valid ({})",
          row.getString(0), e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** Empty if the user may not run it, or nobody can. */
  private static Optional<ToolAccess> access(Row row, Access access) {
    Tool tool = tool(row.getString(2));
    String id = row.getString(0);
    // Otherwise the settings found for one id would be looked up by another, and an exception could be missed
    if (!id.equals(tool.id()) || !row.getString(11).equals(ToolPath.toolId(id))
        || !ToolPath.isIn(row.getString(3), row.getString(12))) {
      LOGGER.error("Tool {} can't be used until it's corrected and imported again: its ids don't agree", id);
      return Optional.empty();
    }
    boolean recordingOptional = row.getBoolean(6);
    // Checked before anything can use the tool: not even an error message may have a value from such a one
    List<String> problems = ToolAccess.problems(tool, recordingOptional);
    if (!problems.isEmpty()) {
      LOGGER.error("Tool {} can't be used until it's corrected and imported again: {}", tool.id(), problems);
      return Optional.empty();
    }
    ToolPath path = ToolPath.of(row.getString(3), row.getString(4), row.getString(5));
    Access.Launches launches = access.launches(tool, path);
    if (!launches.problems().isEmpty()) {
      LOGGER.error("Tool {} has permissions that don't count: {}", tool.id(), launches.problems());
    }
    return launches.permissions().isEmpty()
        ? Optional.empty()
        : Optional.of(new ToolAccess(tool, row.getLong(1), path, recordingOptional, launches.permissions()));
  }

  /** Null if it's inherited. What can't be understood allows nothing, rather than what would be inherited. */
  private static Access.@Nullable Launch launch(
      String role, String scope, @Nullable String launch, @Nullable String limits) {
    if (launch == null && limits == null) {
      return null;
    }
    if ("ALLOW".equals(launch)) {
      try {
        return limits == null ? Access.Launch.ALLOW : new Access.Launch(true, limits(limits));
      } catch (JacksonException | IllegalArgumentException e) {
        // Without the reason, which could have values in it
        LOGGER.error("Role {} allows nothing on {}, as its limits can't be read", role, scope);
      }
    } else if (!"NONE".equals(launch)) {
      LOGGER.error("Role {} allows nothing on {}, as its launch setting isn't valid", role, scope);
    }
    return Access.Launch.NONE;
  }

  /** Fails if they aren't just as the import writes them. */
  static Map<String, Limit> limits(String json) {
    Map<String, Limit> limits = STRICT.readValue(json, LIMITS);
    if (limits == null
        || limits.values().stream()
            .anyMatch(l -> l == null || (l.values() != null && l.values().stream().anyMatch(Objects::isNull)))) {
      throw new IllegalArgumentException("null");
    }
    return limits;
  }

  /** From the database, where earlier versions may have stored it: what's new since then is missing, and off. */
  public static Tool tool(String definition) {
    return Json.MAPPER
        .readerFor(Tool.class)
        .without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .readValue(definition);
  }

  /**
   * Like {@link #tool}, but fails unless the definition is just as it would be written again: for an export, which
   * mustn't write a tool other than as it's stored. So no field may be there twice, or not be a tool's, or have a value
   * that's only taken for the one it's read as, such as a number for a choice, null for false or 9.0 for 9. A field that
   * is missing is allowed if it would be written as false, 0, null or empty, as earlier versions didn't write the fields
   * that are new since, and those are read so.
   */
  static Tool strictTool(String definition) {
    Tool tool =
        STRICT.readerFor(Tool.class).without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).readValue(definition);
    if (!isAsWritten(EXACT.readTree(definition), EXACT.readTree(Json.write(tool)))) {
      throw new IllegalArgumentException("Not as it would be written");
    }
    return tool;
  }

  private static boolean isAsWritten(JsonNode stored, JsonNode written) {
    if (stored.isObject() && written.isObject()) {
      for (String name : stored.propertyNames()) {
        if (!written.has(name)) {
          return false;
        }
      }
      for (Map.Entry<String, JsonNode> field : written.properties()) {
        JsonNode value = stored.get(field.getKey());
        if (value == null ? !isAsIfMissing(field.getValue()) : !isAsWritten(value, field.getValue())) {
          return false;
        }
      }
      return true;
    }
    if (stored.isArray() && written.isArray()) {
      if (stored.size() != written.size()) {
        return false;
      }
      for (int i = 0; i < stored.size(); i++) {
        if (!isAsWritten(stored.get(i), written.get(i))) {
          return false;
        }
      }
      return true;
    }
    // Of the same type, and also as numbers written the same: 9 isn't 9.0
    return stored.getNodeType() == written.getNodeType() && stored.equals(written);
  }

  private static boolean isAsIfMissing(JsonNode written) {
    return written.isNull()
        || (written.isBoolean() && !written.booleanValue())
        || (written.isIntegralNumber() && written.bigIntegerValue().signum() == 0)
        || (written.isContainer() && written.isEmpty());
  }

  /** The accounts Podman tools run as, retired tools included: they may have left containers. */
  public CompletableFuture<List<String>> podmanAccounts() {
    return database
        .read(c -> c.query("SELECT t.id, v.definition" + CURRENT).execute())
        .thenApply(
            rows -> {
              Set<String> accounts = new LinkedHashSet<>();
              for (Row row : rows) {
                try {
                  Tool tool = tool(row.getString(1));
                  if (tool.backend() == Tool.Backend.PODMAN) {
                    accounts.add(Objects.requireNonNull(tool.runAs()));
                  }
                } catch (RuntimeException e) {
                  // The gateway starts all the same
                  LOGGER.error(
                      "Containers that tool {} may have left aren't looked for: its definition isn't valid ({})",
                      row.getString(0), e.getClass().getSimpleName());
                }
              }
              return List.copyOf(accounts);
            });
  }

  /**
   * What an import has done.
   *
   * @param revision of the configuration, now
   * @param summary null if there was nothing to change. Then nothing was written either
   */
  public record Imported(Revision revision, @Nullable String summary) {}

  /** Like the other, whatever the revision is. */
  public CompletableFuture<Imported> replaceAll(ImportFile file) {
    return replaceAll(file, null);
  }

  /**
   * Makes the database match the file, in one transaction. Users that aren't in it are disabled. Roles that aren't are
   * deleted, with all their permissions. Zones, systems and tools that aren't are retired, and keep the permissions of
   * roles that are still there. Fails with a RejectedImportException if the file doesn't suit what's in the database.
   *
   * @param expected if it isn't null, the revision that the file was made for: it's rejected if there has been another
   *     since, unless there's nothing to change
   */
  public CompletableFuture<Imported> replaceAll(ImportFile file, @Nullable Revision expected) {
    return database.transaction(
        conn ->
            new Import(conn, file, expected)
                .run()
                .compose(
                    imported ->
                        imported.summary() == null
                            ? Future.succeededFuture(imported)
                            : Audit.insert(
                                    conn,
                                    new Audit.Event(
                                        Audit.Type.IMPORT, Audit.Outcome.ALLOWED, Audit.Actor.GATEWAY, null, null,
                                        limited(imported.summary())))
                                .map(imported)));
  }

  /** What there's room for in the audit log. The summary starts with what matters most. */
  private static String limited(String summary) {
    return summary.length() > MAX_DETAILS ? summary.substring(0, MAX_DETAILS) + "…" : summary;
  }

  /** The file is valid, but it can't follow what's in the database. Nothing was changed. */
  public static final class RejectedImportException extends RuntimeException {
    RejectedImportException(List<String> problems) {
      super(String.join("\n", problems));
    }
  }

  private static final class Import {
    /** Parents before what's in them. */
    private static final List<String> KINDS = List.of("ZONE", "SYSTEM", "TOOL");

    private final SqlClient db;
    private final ImportFile file;
    private final @Nullable Revision expected;

    Import(SqlConnection db, ImportFile file, @Nullable Revision expected) {
      this.db = db;
      this.file = file;
      this.expected = expected;
    }

    private Future<RowSet<Row>> run(String sql, @Nullable Object... values) {
      return db.preparedQuery(sql).execute(Tuple.from(values));
    }

    private static <T> Future<Void> each(Collection<T> items, Function<T, Future<?>> action) {
      Future<Void> done = Future.succeededFuture();
      for (T item : items) {
        done = done.compose(ignored -> action.apply(item).mapEmpty());
      }
      return done;
    }

    Future<Imported> run() {
      return Configuration.lock(db)
          .compose(current -> Snapshot.read(db).compose(before -> replace(current, before)));
    }

    private Future<Imported> replace(Configuration.State current, Snapshot before) {
      List<String> problems = new ArrayList<>(movedToOtherZones(before.scopes()));
      // Only if it's so already: that's how an export has them
      file.disabledAdmin()
          .filter(
              admin -> {
                Snapshot.User stored = before.users().get(admin.certIdentity());
                return stored == null || stored.enabled() != 0;
              })
          .ifPresent(
              admin ->
                  problems.add(
                      "user " + admin.certIdentity() + " can't be disabled, as the settings name them as an admin"
                          + " (terminalia.identity.admin). Change that first"));
      if (!problems.isEmpty()) {
        return Future.failedFuture(new RejectedImportException(problems));
      }
      Snapshot after = before.replacedBy(file);
      List<Configuration.Change> changes = Configuration.changes(before.items(), after.items());
      if (changes.isEmpty()) {
        return Future.succeededFuture(new Imported(current.revision(), null));
      }
      if (expected != null && !expected.equals(current.revision())) {
        return Future.failedFuture(
            new RejectedImportException(
                List.of(
                    "the configuration has changed since revision " + expected + ". It's now " + current.revision())));
      }
      return write(before, after)
          .compose(x -> Configuration.commit(db, current, Configuration.Source.IMPORT, null, changes))
          .map(revision -> new Imported(revision, summary(before, after)));
    }

    /** Only what's different, but for roles, memberships and permissions: they're few, and refer to each other. */
    private Future<Void> write(Snapshot before, Snapshot after) {
      List<Snapshot.Scope> scopes =
          after.scopes().values().stream()
              .filter(scope -> !scope.equals(before.scopes().get(scope.id())))
              .sorted(Comparator.comparingInt(scope -> KINDS.indexOf(scope.kind())))
              .toList();
      return run("DELETE FROM role_permissions")
          .compose(x -> run("DELETE FROM user_roles"))
          .compose(x -> run("DELETE FROM roles"))
          .compose(x -> each(after.roles().values(), r -> run(
              "INSERT INTO roles (id, description, manage_terminals, admin) VALUES (?, ?, ?, ?)",
              r.id(), r.description(), r.manageTerminals(), r.admin())))
          .compose(x -> each(after.users().values(), user -> write(before.users().get(user.certIdentity()), user)))
          .compose(x -> each(scopes, s -> run(
              "INSERT INTO scopes (id, kind, parent_id, name, recording_optional, own_replay, retired)"
                  + " VALUES (?, ?, ?, ?, ?, ?, ?)"
                  + " ON DUPLICATE KEY UPDATE kind = VALUES(kind), parent_id = VALUES(parent_id), name = VALUES(name),"
                  + " recording_optional = VALUES(recording_optional), own_replay = VALUES(own_replay),"
                  + " retired = VALUES(retired)",
              s.id(), s.kind(), s.parent(), s.name(), s.recordingOptional(), s.ownReplay(), s.retired())))
          .compose(x -> each(after.tools().values(), tool -> write(before.tools().get(tool.id()), tool)))
          .compose(x -> each(after.permissions(), p -> run(
              "INSERT INTO role_permissions (role_id, scope_id, launch, limits, own_recordings, others_recordings)"
                  + " VALUES (?, ?, ?, ?, ?, ?)",
              p.role(), p.scope(), p.launch(), p.limits(), p.own(), p.others())));
    }

    private Future<Void> write(Snapshot.@Nullable User before, Snapshot.User user) {
      Future<?> saved = Future.succeededFuture();
      if (before == null) {
        saved =
            run(
                "INSERT INTO users (id, cert_identity, display_name, enabled, created_at) VALUES (?, ?, ?, ?, ?)",
                user.id(), user.certIdentity(), user.displayName(), user.enabled(), Database.utc(Instant.now()));
      } else if (!before.equals(user)) {
        saved =
            run(
                "UPDATE users SET display_name = ?, enabled = ? WHERE id = ?",
                user.displayName(), user.enabled(), user.id());
      }
      return saved.compose(x -> each(user.roles(), role ->
          run("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user.id(), role)));
    }

    /** A tool that's only linked to the wrong scope keeps its version. */
    private Future<Void> write(Snapshot.@Nullable StoredTool before, Snapshot.StoredTool tool) {
      if (tool.equals(before)) {
        return Future.succeededFuture();
      }
      if (before != null && before.version() == tool.version()) {
        return run("UPDATE tools SET scope_id = ? WHERE id = ?", tool.scope(), tool.id()).mapEmpty();
      }
      LocalDateTime now = Database.utc(Instant.now());
      return run(
              "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES (?, ?, ?, ?)",
              tool.id(), tool.version(), tool.definition(), now)
          .compose(x -> run(
              before == null
                  ? "INSERT INTO tools (scope_id, version, updated_at, id) VALUES (?, ?, ?, ?)"
                  : "UPDATE tools SET scope_id = ?, version = ?, updated_at = ? WHERE id = ?",
              tool.scope(), tool.version(), now, tool.id()))
          .mapEmpty();
    }

    /**
     * What roles had for scopes that were retired, but the file doesn't have though it names them: it's inherited again.
     * Of those in {@code scopes}.
     */
    private static List<String> dropped(
        Snapshot before, Set<String> scopes, Map<List<String>, Permission> now, Set<String> roles) {
      return before.permissions().stream()
          .filter(p -> roles.contains(p.role()) && scopes.contains(p.scope()))
          .filter(p -> Objects.requireNonNull(before.scopes().get(p.scope())).isRetired())
          .flatMap(p -> p.dropped(now.get(List.of(p.role(), p.scope()))))
          .toList();
    }

    /** Its recordings would then belong to two zones, whose users have different rights. */
    private List<String> movedToOtherZones(Map<String, Snapshot.Scope> stored) {
      List<String> problems = new ArrayList<>();
      file.paths()
          .forEach(
              (tool, path) -> {
                Snapshot.Scope before = stored.get(ToolPath.toolId(tool));
                if (before != null && (before.parent() == null || !ToolPath.isParentId(before.parent()))) {
                  problems.add(
                      "tool " + tool + " isn't in a zone or system in the database, so its zone isn't known. Correct"
                          + " parent_id of " + ToolPath.toolId(tool) + " in scopes first");
                } else if (before != null && before.parent() != null) {
                  String zone = ToolPath.of(before.parent(), "", "").zone();
                  if (!zone.equals(path.zone())) {
                    String also = before.isRetired() ? ", also while it's retired" : "";
                    problems.add(
                        "tool " + tool + " belongs to zone " + zone + also + ". Give the one in zone " + path.zone()
                            + " another id");
                  }
                }
              });
      return problems;
    }

    private String summary(Snapshot before, Snapshot after) {
      Set<String> active =
          after.scopes().values().stream()
              .filter(scope -> !scope.isRetired())
              .map(Snapshot.Scope::id)
              .collect(Collectors.toSet());
      Map<List<String>, Permission> now =
          after.permissions().stream()
              .collect(Collectors.toMap(p -> List.of(p.role(), p.scope()), Function.identity()));
      List<String> dropped = dropped(before, active, now, after.roles().keySet());
      Set<String> stillRetired =
          Snapshot.scopesOf(file).stream()
              .filter(Snapshot.Scope::isRetired)
              .map(Snapshot.Scope::id)
              .collect(Collectors.toSet());
      List<String> droppedRetired = dropped(before, stillRetired, now, after.roles().keySet());
      long changedTools =
          after.tools().values().stream().filter(tool -> !tool.equals(before.tools().get(tool.id()))).count();
      Set<String> admins = admins(after);
      Set<String> adminsBefore = admins(before);
      List<String> retired = new ArrayList<>();
      List<String> back = new ArrayList<>();
      before.scopes().forEach(
          (id, scope) -> {
            if (scope.isRetired() && active.contains(id)) {
              back.add(id);
            } else if (!scope.isRetired() && !active.contains(id)) {
              retired.add(id);
            }
          });
      List<String> ownReplay =
          file.zones().stream()
              .filter(ImportFile.Zone::ownReplay)
              .map(zone -> ToolPath.zoneId(zone.id()))
              .filter(
                  id -> {
                    Snapshot.Scope scope = before.scopes().get(id);
                    // As recordingAccess() has it: anything else is off, also NULL
                    return scope != null && !Integer.valueOf(1).equals(scope.ownReplay());
                  })
              .toList();
      // Of those retired earlier, it was said then
      List<String> keptNow =
          after.permissions().stream().filter(p -> retired.contains(p.scope())).flatMap(Permission::named).toList();
      return String.format(
              "%d roles, %d users, %d zones, %d tools (%d new or changed), %d permissions",
              file.roles().size(), file.users().size(), file.zones().size(), file.tools().size(), changedTools,
              file.permissions().size())
          + named("Roles whose users are now admins", without(admins, adminsBefore))
          + named("Roles whose users are no longer admins", without(adminsBefore, admins))
          + named("Dropped permissions of what's back, as the file doesn't have them", dropped)
          + named("Dropped permissions of what's retired, as the file doesn't have them", droppedRetired)
          + named("All users may now replay their own recordings, also earlier ones, in", ownReplay)
          + named("Retired", retired)
          + named("Back again", back)
          + named("Kept permissions of what's retired", keptNow);
    }

    private static Set<String> admins(Snapshot snapshot) {
      return snapshot.roles().values().stream()
          .filter(Snapshot.Role::isAdmin)
          .map(Snapshot.Role::id)
          .collect(Collectors.toSet());
    }

    private static List<String> without(Set<String> ids, Set<String> others) {
      return ids.stream().filter(id -> !others.contains(id)).sorted().toList();
    }

    private static String named(String what, List<String> ids) {
      return ids.isEmpty() ? "" : ". " + what + ": " + String.join(", ", ids);
    }
  }
}
