package com.terminalia.db;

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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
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

  /** Of the 65,535 bytes the column has. */
  private static final int MAX_DETAILS = 60_000;

  /** Each tool with the definition that's launched now. Terminals may have had earlier ones, which stay as well. */
  private static final String CURRENT =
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
   * Makes the database match the file, in one transaction. Users that aren't in it are disabled. Roles that aren't are
   * deleted, with all their permissions. Zones, systems and tools that aren't are retired, and keep the permissions of
   * roles that are still there. Returns a summary. Fails with a RejectedImportException if the file doesn't suit what's
   * in the database.
   */
  public CompletableFuture<String> replaceAll(ImportFile file) {
    return database.transaction(
        conn ->
            new Import(conn, file)
                .run()
                .compose(
                    summary ->
                        Audit.insert(
                                conn,
                                new Audit.Event(
                                    Audit.Type.IMPORT, Audit.Outcome.ALLOWED, Audit.Actor.GATEWAY, null, null,
                                    limited(summary)))
                            .map(summary)));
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

  /** A row of the table with that name. */
  private record Scope(
      String id, String kind, @Nullable String parent, String name, @Nullable Boolean recordingOptional,
      @Nullable Boolean ownReplay) {}

  private record StoredScope(@Nullable String parent, boolean retired, @Nullable Boolean ownReplay) {}

  /** A row of role_permissions, as it's stored: it may not be valid. */
  private record Permission(
      String role, String scope, @Nullable String launch, @Nullable String limits, @Nullable String own,
      @Nullable String others) {
    static Permission of(ImportFile.Permission permission) {
      Access.Launch launch = permission.launch();
      Access.Level own = permission.ownRecordings();
      Access.Level others = permission.othersRecordings();
      return new Permission(
          permission.role(), permission.scope(), launch == null ? null : launch.allowed() ? "ALLOW" : "NONE",
          launch == null || launch.limits() == null ? null : Json.write(launch.limits()),
          own == null ? null : own.name(), others == null ? null : others.name());
    }

    /** Null if it has none of these settings. */
    private @Nullable String named(@Nullable String... settings) {
      String all = Arrays.stream(settings).filter(Objects::nonNull).collect(Collectors.joining(", "));
      return all.isEmpty() ? null : role + " on " + scope + " (" + all + ")";
    }

    private static @Nullable String named(String setting, @Nullable String value) {
      return value == null ? null : setting + ": " + value.toLowerCase(Locale.ROOT);
    }

    private @Nullable String namedLaunch() {
      return launch == null || limits == null ? named("launch", launch) : named("launch", launch) + ", with limits";
    }

    Stream<String> named() {
      return Stream.ofNullable(
          named(namedLaunch(), named("ownRecordings", own), named("othersRecordings", others)));
    }

    /** What would be inherited, or not limited any more, with {@code now} instead of this. */
    Stream<String> dropped(@Nullable Permission now) {
      boolean unlimited = limits != null && now != null && now.limits() == null && "ALLOW".equals(now.launch());
      return Stream.ofNullable(
          named(
              now == null || now.launch() == null ? namedLaunch() : unlimited ? "limits" : null,
              now == null || now.own() == null ? named("ownRecordings", own) : null,
              now == null || now.others() == null ? named("othersRecordings", others) : null));
    }
  }

  private static final class Import {
    private final SqlClient db;
    private final ImportFile file;
    private int changedTools;
    private final Set<String> adminsBefore = new TreeSet<>();

    Import(SqlConnection db, ImportFile file) {
      this.db = db;
      this.file = file;
    }

    private Future<RowSet<Row>> run(String sql, @Nullable Object... values) {
      return db.preparedQuery(sql).execute(Tuple.from(values));
    }

    private static <T> Future<Void> each(List<T> items, Function<T, Future<?>> action) {
      Future<Void> done = Future.succeededFuture();
      for (T item : items) {
        done = done.compose(ignored -> action.apply(item).mapEmpty());
      }
      return done;
    }

    Future<String> run() {
      // One import at a time. A lock on the scopes isn't enough: the first import finds none to lock
      return run("SELECT version FROM schema_version FOR UPDATE")
          .compose(x -> run("SELECT id FROM roles WHERE admin = 1"))
          .onSuccess(rows -> rows.forEach(row -> adminsBefore.add(row.getString(0))))
          .compose(x -> run("SELECT id, parent_id, retired, own_replay FROM scopes FOR UPDATE"))
          .compose(this::replace);
    }

    private Future<String> replace(RowSet<Row> rows) {
      Map<String, StoredScope> stored = new TreeMap<>();
      rows.forEach(row -> stored.put(row.getString(0), new StoredScope(row.getString(1), row.getBoolean(2), row.getBoolean(3))));
      List<String> problems = movedToOtherZones(stored);
      if (!problems.isEmpty()) {
        return Future.failedFuture(new RejectedImportException(problems));
      }
      return run(
              "SELECT role_id, scope_id, launch, limits, own_recordings, others_recordings FROM role_permissions"
                  + " ORDER BY scope_id, role_id FOR UPDATE")
          .compose(
              found -> {
                List<Permission> permissions = new ArrayList<>();
                found.forEach(
                    row ->
                        permissions.add(
                            new Permission(
                                row.getString(0), row.getString(1), row.getString(2), row.getString(3),
                                row.getString(4), row.getString(5))));
                return replace(stored, permissions);
              });
    }

    private Future<String> replace(Map<String, StoredScope> stored, List<Permission> before) {
      List<Scope> scopes = scopes();
      Set<String> active = scopes.stream().map(Scope::id).collect(Collectors.toSet());
      Set<String> roles = file.roles().stream().map(ImportFile.Role::id).collect(Collectors.toSet());
      List<Permission> now = file.permissions().stream().map(Permission::of).toList();
      List<Permission> kept =
          before.stream().filter(p -> roles.contains(p.role()) && !active.contains(p.scope())).toList();
      return run("DELETE FROM role_permissions")
          .compose(x -> run("DELETE FROM user_roles"))
          .compose(x -> run("DELETE FROM roles"))
          .compose(x -> each(file.roles(), r -> run(
              "INSERT INTO roles (id, description, manage_terminals, admin) VALUES (?, ?, ?, ?)",
              r.id(), r.description(), r.manageTerminals(), r.admin())))
          .compose(x -> users())
          .compose(x -> run("UPDATE scopes SET retired = 1"))
          .compose(x -> each(scopes, s -> run(
              "INSERT INTO scopes (id, kind, parent_id, name, recording_optional, own_replay, retired)"
                  + " VALUES (?, ?, ?, ?, ?, ?, 0)"
                  + " ON DUPLICATE KEY UPDATE parent_id = VALUES(parent_id), name = VALUES(name),"
                  + " recording_optional = VALUES(recording_optional), own_replay = VALUES(own_replay), retired = 0",
              s.id(), s.kind(), s.parent(), s.name(), s.recordingOptional(), s.ownReplay())))
          .compose(x -> tools())
          .compose(x -> each(Stream.concat(now.stream(), kept.stream()).toList(), p -> run(
              "INSERT INTO role_permissions (role_id, scope_id, launch, limits, own_recordings, others_recordings)"
                  + " VALUES (?, ?, ?, ?, ?, ?)",
              p.role(), p.scope(), p.launch(), p.limits(), p.own(), p.others())))
          .map(x -> summary(stored, active, dropped(stored, before, now, active, roles), kept));
    }

    /** What roles had for scopes that are back, but the file doesn't have: it's inherited again. */
    private static List<String> dropped(
        Map<String, StoredScope> stored, List<Permission> before, List<Permission> now, Set<String> active,
        Set<String> roles) {
      Map<List<String>, Permission> byKey =
          now.stream().collect(Collectors.toMap(p -> List.of(p.role(), p.scope()), Function.identity()));
      return before.stream()
          .filter(p -> roles.contains(p.role()) && active.contains(p.scope()))
          .filter(p -> Objects.requireNonNull(stored.get(p.scope())).retired())
          .flatMap(p -> p.dropped(byKey.get(List.of(p.role(), p.scope()))))
          .toList();
    }

    /** Its recordings would then belong to two zones, whose users have different rights. */
    private List<String> movedToOtherZones(Map<String, StoredScope> stored) {
      List<String> problems = new ArrayList<>();
      file.paths()
          .forEach(
              (tool, path) -> {
                StoredScope before = stored.get(ToolPath.toolId(tool));
                if (before != null && (before.parent() == null || !ToolPath.isParentId(before.parent()))) {
                  problems.add(
                      "tool " + tool + " isn't in a zone or system in the database, so its zone isn't known. Correct"
                          + " parent_id of " + ToolPath.toolId(tool) + " in scopes first");
                } else if (before != null && before.parent() != null) {
                  String zone = ToolPath.of(before.parent(), "", "").zone();
                  if (!zone.equals(path.zone())) {
                    String also = before.retired() ? ", also while it's retired" : "";
                    problems.add(
                        "tool " + tool + " belongs to zone " + zone + also + ". Give the one in zone " + path.zone()
                            + " another id");
                  }
                }
              });
      return problems;
    }

    /** All that the file has, with parents before what's in them. */
    private List<Scope> scopes() {
      List<Scope> scopes = new ArrayList<>();
      for (ImportFile.Zone zone : file.zones()) {
        String zoneId = ToolPath.zoneId(zone.id());
        scopes.add(new Scope(zoneId, "ZONE", null, zone.name(), zone.recordingOptional(), zone.ownReplay()));
        zone.systems()
            .forEach(
                s -> scopes.add(new Scope(ToolPath.systemId(zone.id(), s.id()), "SYSTEM", zoneId, s.name(), null, null)));
      }
      for (Tool tool : file.tools()) {
        String parent = Objects.requireNonNull(file.paths().get(tool.id())).parentId();
        scopes.add(new Scope(ToolPath.toolId(tool.id()), "TOOL", parent, tool.name(), null, null));
      }
      return scopes;
    }

    private String summary(
        Map<String, StoredScope> stored, Set<String> active, List<String> dropped, List<Permission> kept) {
      Set<String> admins =
          file.roles().stream().filter(ImportFile.Role::admin).map(ImportFile.Role::id).collect(Collectors.toSet());
      List<String> retired = new ArrayList<>();
      List<String> back = new ArrayList<>();
      stored.forEach(
          (id, before) -> {
            if (before.retired() && active.contains(id)) {
              back.add(id);
            } else if (!before.retired() && !active.contains(id)) {
              retired.add(id);
            }
          });
      List<String> ownReplay =
          file.zones().stream()
              .filter(ImportFile.Zone::ownReplay)
              .map(zone -> ToolPath.zoneId(zone.id()))
              .filter(
                  id -> {
                    StoredScope before = stored.get(id);
                    return before != null && Boolean.FALSE.equals(before.ownReplay());
                  })
              .toList();
      // Of those retired earlier, it was said then
      List<String> keptNow =
          kept.stream().filter(p -> retired.contains(p.scope())).flatMap(Permission::named).toList();
      return String.format(
              "%d roles, %d users, %d zones, %d tools (%d new or changed), %d permissions",
              file.roles().size(), file.users().size(), file.zones().size(), file.tools().size(), changedTools,
              file.permissions().size())
          + named("Roles whose users are now admins", without(admins, adminsBefore))
          + named("Roles whose users are no longer admins", without(adminsBefore, admins))
          + named("Dropped permissions of what's back, as the file doesn't have them", dropped)
          + named("All users may now replay their own recordings, also earlier ones, in", ownReplay)
          + named("Retired", retired)
          + named("Back again", back)
          + named("Kept permissions of what's retired", keptNow);
    }

    private static List<String> without(Set<String> ids, Set<String> others) {
      return ids.stream().filter(id -> !others.contains(id)).sorted().toList();
    }

    private static String named(String what, List<String> ids) {
      return ids.isEmpty() ? "" : ". " + what + ": " + String.join(", ", ids);
    }

    private Future<Void> users() {
      return run("SELECT id, cert_identity FROM users FOR UPDATE")
          .compose(
              rows -> {
                Map<String, String> ids = new HashMap<>();
                rows.forEach(row -> ids.put(row.getString(1), row.getString(0)));
                return run("UPDATE users SET enabled = 0")
                    .compose(x -> each(file.users(), user -> {
                      String existing = ids.get(user.certIdentity());
                      String id = existing == null ? UUID.randomUUID().toString() : existing;
                      Future<RowSet<Row>> saved =
                          existing == null
                              ? run(
                                  "INSERT INTO users (id, cert_identity, display_name, enabled, created_at)"
                                      + " VALUES (?, ?, ?, ?, ?)",
                                  id, user.certIdentity(), user.displayName(), user.enabled(), Database.utc(Instant.now()))
                              : run(
                                  "UPDATE users SET display_name = ?, enabled = ? WHERE id = ?",
                                  user.displayName(), user.enabled(), id);
                      return saved.compose(y -> each(user.roles(), role ->
                          run("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", id, role)));
                    }));
              });
    }

    /** No if the stored one can't be read: the tool gets a new version then. */
    private static boolean isSame(@Nullable String stored, Tool tool) {
      try {
        return stored != null && tool.equals(tool(stored));
      } catch (JacksonException e) {
        return false;
      }
    }

    /**
     * A changed definition is a new version, after the latest there ever was: none is overwritten. A tool that's only
     * linked to the wrong scope keeps its version.
     */
    private Future<Void> tools() {
      Map<String, Long> latest = new HashMap<>();
      return run("SELECT tool_id, MAX(version) FROM tool_versions GROUP BY tool_id")
          .onSuccess(rows -> rows.forEach(row -> latest.put(row.getString(0), row.getLong(1))))
          .compose(x -> run("SELECT t.id, v.definition, t.scope_id" + CURRENT + " FOR UPDATE"))
          .compose(
              rows -> {
                changedTools = 0;
                Map<String, String> definitions = new HashMap<>();
                Set<String> linked = new HashSet<>();
                rows.forEach(
                    row -> {
                      definitions.put(row.getString(0), row.getString(1));
                      if (row.getString(2).equals(ToolPath.toolId(row.getString(0)))) {
                        linked.add(row.getString(0));
                      }
                    });
                return each(file.tools(), tool -> {
                  boolean stored = definitions.containsKey(tool.id());
                  boolean same = isSame(definitions.get(tool.id()), tool);
                  if (same && linked.contains(tool.id())) {
                    return Future.succeededFuture();
                  }
                  changedTools++;
                  String scope = ToolPath.toolId(tool.id());
                  if (same) {
                    return run("UPDATE tools SET scope_id = ? WHERE id = ?", scope, tool.id());
                  }
                  long version = latest.getOrDefault(tool.id(), 0L) + 1;
                  LocalDateTime now = Database.utc(Instant.now());
                  return run(
                          "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES (?, ?, ?, ?)",
                          tool.id(), version, Json.write(tool), now)
                      .compose(x -> run(
                          stored
                              ? "UPDATE tools SET scope_id = ?, version = ?, updated_at = ? WHERE id = ?"
                              : "INSERT INTO tools (scope_id, version, updated_at, id) VALUES (?, ?, ?, ?)",
                          scope, version, now, tool.id()));
                });
              });
    }
  }
}
