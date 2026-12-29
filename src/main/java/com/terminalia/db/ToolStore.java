package com.terminalia.db;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Snapshot.Permission;
import com.terminalia.tool.Access;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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

  /**
   * All tools with their zone, and the system if they're in one: the parent is either. Not if any of them is retired,
   * which an import never leaves so for a tool that isn't, but the database may have it.
   */
  private static final String TOOLS =
      "SELECT t.id AS tool_id, t.version, v.definition, parent.id AS parent_id, zone.name AS zone_name,"
          + " IF(parent.id = zone.id, NULL, parent.name) AS system_name, zone.recording_optional, NULL AS rule_kind,"
          + " NULL AS rule_scope, NULL AS rule_target, NULL AS rule_decision, s.id AS scope_id, zone.id AS zone_id,"
          + " s.name AS tool_name, NULL AS roles_replace, NULL AS users_replace"
          + CURRENT + " JOIN scopes s ON s.id = t.scope_id JOIN scopes parent ON parent.id = s.parent_id"
          + " JOIN scopes zone ON zone.id = COALESCE(parent.parent_id, parent.id)"
          + " WHERE s.retired = 0 AND parent.retired = 0 AND zone.retired = 0";

  /**
   * The launch rules that can decide for the user, in rows without a tool: each zone's, system's and tool's rule for all
   * and whether it replaces, the rules for the user's roles, and those for the user. Only their roles' rules: no others
   * count for them, and a replacement still clears what's inherited. It's in the same statement as the tools, as these
   * never go with the rules before or after an import, but not joined, as that reads every tool for each rule.
   */
  private static final String RULES =
      // MySQL only combines text of the same character set
      " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'SCOPE' COLLATE ascii_bin, id, NULL,"
          + " launch_all, NULL, NULL, NULL, roles_replace, users_replace FROM scopes"
          + " WHERE launch_all IS NOT NULL OR roles_replace <> 0 OR users_replace <> 0"
          + " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'ROLE' COLLATE ascii_bin, r.scope_id,"
          + " r.role_id, r.decision, NULL, NULL, NULL, NULL, NULL FROM user_roles ur"
          + " JOIN launch_role_rules r ON r.role_id = ur.role_id WHERE ur.user_id = ?"
          + " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'USER' COLLATE ascii_bin, scope_id,"
          + " user_id, decision, NULL, NULL, NULL, NULL, NULL FROM launch_user_rules WHERE user_id = ?";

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
                c.preparedQuery(TOOLS + RULES + " ORDER BY tool_name, tool_id").execute(Tuple.of(userId, userId)))
        .thenApply(rows -> access(rows, userId));
  }

  public CompletableFuture<Optional<ToolAccess>> permitted(String userId, String toolId) {
    return database
        .read(
            c ->
                c.preparedQuery(TOOLS + " AND t.id = ?" + RULES).execute(Tuple.of(toolId, userId, userId)))
        .thenApply(rows -> access(rows, userId).stream().findFirst());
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
  static Access.@Nullable Level level(String role, String scope, @Nullable String level) {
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

  private static List<ToolAccess> access(RowSet<Row> rows, String userId) {
    List<RuleRow> ruleRows = new ArrayList<>();
    List<Row> tools = new ArrayList<>();
    for (Row row : rows) {
      String kind = row.getString(7);
      if (kind == null) {
        tools.add(row);
      } else {
        ruleRows.add(new RuleRow(kind, row.getString(8), row.getString(9), row.getString(10), row.getInteger(14),
            row.getInteger(15)));
      }
    }
    LaunchRules rules = rules(ruleRows);
    Set<String> roles = roles(ruleRows);
    return tools.stream()
        // The others needn't be read any further
        .filter(row -> allowed(rules, row, userId, roles))
        .map(ToolStore::usable)
        .flatMap(Optional::stream)
        .toList();
  }

  /**
   * A row of {@link #RULES}.
   *
   * @param kind SCOPE for a zone's, system's or tool's rule for all and its replacements, ROLE or USER for a rule
   * @param target the role's or the user's id, null for SCOPE
   * @param decision of the rule, or for all: as stored, which may not be valid
   * @param rolesReplace for SCOPE only
   */
  record RuleRow(
      String kind, String scope, @Nullable String target, @Nullable String decision, @Nullable Integer rolesReplace,
      @Nullable Integer usersReplace) {}

  /** The rules of the rows. What can't be understood denies, and any number but 0 replaces, as {@link Snapshot} has it. */
  static LaunchRules rules(List<RuleRow> rows) {
    Map<String, LaunchRules.Decision> all = new HashMap<>();
    Map<String, boolean[]> replace = new HashMap<>();
    Map<String, Map<String, LaunchRules.Decision>> roleRules = new HashMap<>();
    Map<String, Map<String, LaunchRules.Decision>> userRules = new HashMap<>();
    for (RuleRow row : rows) {
      String scope = row.scope();
      String target = Objects.requireNonNullElse(row.target(), "");
      switch (row.kind()) {
        case "SCOPE" -> {
          if (row.decision() != null) {
            all.put(scope, decision(scope, "all", row.decision()));
          }
          replace.put(scope, new boolean[] {flag(row.rolesReplace()), flag(row.usersReplace())});
        }
        case "ROLE" -> roleRules.computeIfAbsent(scope, s -> new HashMap<>())
            .put(target, decision(scope, "role " + target, row.decision()));
        default -> userRules.computeIfAbsent(scope, s -> new HashMap<>())
            .put(target, decision(scope, "its user", row.decision()));
      }
    }
    LaunchRules rules = new LaunchRules();
    Set<String> scopes = new HashSet<>(all.keySet());
    scopes.addAll(replace.keySet());
    scopes.addAll(roleRules.keySet());
    scopes.addAll(userRules.keySet());
    for (String scope : scopes) {
      boolean[] replaces = replace.getOrDefault(scope, new boolean[2]);
      rules.set(scope, new LaunchRules.Block(all.get(scope), replaces[0], roleRules.getOrDefault(scope, Map.of()),
          replaces[1], userRules.getOrDefault(scope, Map.of())));
    }
    return rules;
  }

  /** The user's roles that have rules: only those can decide. */
  static Set<String> roles(List<RuleRow> rows) {
    Set<String> roles = new HashSet<>();
    rows.stream().filter(row -> row.kind().equals("ROLE")).forEach(row -> roles.add(Objects.requireNonNull(row.target())));
    return roles;
  }

  private static boolean flag(@Nullable Integer stored) {
    return stored != null && stored != 0;
  }

  /** Whether the rules along its path, as the row has it, let the user launch the tool. */
  private static boolean allowed(LaunchRules rules, Row row, String userId, Set<String> roles) {
    String zone = row.getString(12);
    String parent = row.getString(3);
    List<String> path = new ArrayList<>();
    path.add(zone);
    if (!parent.equals(zone)) {
      path.add(parent);
    }
    path.add(row.getString(11));
    return LaunchRules.decide(rules.effective(path), userId, roles).allowed();
  }

  /** What can't be understood denies: never what would be inherited instead. */
  private static LaunchRules.Decision decision(String scope, String whose, @Nullable String stored) {
    if ("ALLOW".equals(stored)) {
      return LaunchRules.Decision.ALLOW;
    }
    if (!"DENY".equals(stored)) {
      LOGGER.error("The launch rule of {} on {} denies, as it isn't valid", whose, scope);
    }
    return LaunchRules.Decision.DENY;
  }

  /** Empty also if its definition can't be read, or lacks something: the other tools can still be used. */
  private static Optional<ToolAccess> usable(Row row) {
    try {
      return access(row);
    } catch (RuntimeException e) {
      // Only its kind, as the message could have values in it
      LOGGER.error(
          "Tool {} can't be used until it's corrected and imported again: its definition isn't valid ({})",
          row.getString(0), e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** Empty if nobody can run it: the rules allowed it to the user. */
  private static Optional<ToolAccess> access(Row row) {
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
    return Optional.of(launchable(tool, row.getLong(1), path, recordingOptional));
  }

  /**
   * What a user the rules allow may do with the tool. Unlimited: no role narrows it; a variant's own limits do, which
   * {@link com.terminalia.tool.CommandResolver} checks on every launch, whatever the browser sent.
   */
  static ToolAccess launchable(Tool tool, long version, ToolPath path, boolean recordingOptional) {
    return new ToolAccess(tool, version, path, recordingOptional, List.of(Map.of()));
  }

  /**
   * A role's launch setting of version 8, for the migration: null if it's inherited. What can't be understood allows
   * nothing, rather than what would be inherited.
   */
  static Access.@Nullable Launch launch(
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
   * @param report what {@link ImportPlan#report} says of it, null as the summary is
   */
  public record Imported(Revision revision, @Nullable String summary, @Nullable String report) {}

  /** Like the other, for the revision the file has, if it has one. */
  public CompletableFuture<Imported> replaceAll(ImportFile file) {
    return replaceAll(file, null);
  }

  /**
   * What importing the file would do now, with a report even if it would refuse it. Writes nothing, and holds no lock
   * once it's done. Only for a database that has the tables: see {@link ImportPlan#ofEmpty}.
   *
   * @param exposure of the report: -1 if it isn't counted, as there's nothing to do
   */
  public record Preview(ImportPlan plan, int exposure) {
    public String report() {
      return plan.report(exposure);
    }
  }

  public CompletableFuture<Preview> preview(ImportFile file) {
    return preview(file, 3);
  }

  private CompletableFuture<Preview> preview(ImportFile file, int tries) {
    return database
        .transaction(conn -> preview(conn, file))
        .exceptionallyCompose(
            error -> {
              Throwable cause = error instanceof CompletionException ? error.getCause() : error;
              return cause instanceof ChangedException && tries > 1
                  ? preview(file, tries - 1)
                  : CompletableFuture.failedFuture(cause);
            });
  }

  /** As committed, and the same before and after: only on Galera can it change meanwhile, which this then repeats. */
  private static Future<Preview> preview(SqlClient db, ImportFile file) {
    return Configuration.read(db)
        .compose(
            first ->
                Snapshot.read(db)
                    .compose(
                        before -> {
                          ImportPlan plan = ImportPlan.of(first, before, file, null);
                          Future<Integer> exposure =
                              plan.verdict() == ImportPlan.Verdict.CURRENT
                                  ? Future.succeededFuture(-1)
                                  : TerminalStore.count(db, plan.exposure());
                          return exposure.compose(
                              counted ->
                                  Configuration.read(db)
                                      .compose(
                                          last ->
                                              last.equals(first)
                                                  ? Future.succeededFuture(new Preview(plan, counted))
                                                  : Future.failedFuture(new ChangedException())));
                        }));
  }

  /** Changed while it was read, as only on Galera it can be. */
  private static final class ChangedException extends RuntimeException {
    ChangedException() {
      super("The configuration changed while it was read");
    }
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
    private final SqlClient db;
    private final ImportFile file;
    private final @Nullable Revision expected;

    Import(SqlConnection db, ImportFile file, @Nullable Revision expected) {
      this.db = db;
      this.file = file;
      this.expected = expected;
    }

    Future<Imported> run() {
      return Configuration.lock(db)
          .compose(current -> Snapshot.read(db).compose(before -> replace(current, before)));
    }

    private Future<Imported> replace(Configuration.State current, Snapshot before) {
      ImportPlan plan = ImportPlan.of(current, before, file, expected);
      if (plan.verdict() == ImportPlan.Verdict.REFUSED) {
        return Future.failedFuture(new RejectedImportException(plan.problems()));
      }
      if (plan.verdict() == ImportPlan.Verdict.CURRENT) {
        return Future.succeededFuture(new Imported(current.revision(), null, null));
      }
      return TerminalStore.count(db, plan.exposure())
          .compose(
              exposure ->
                  write(plan.before(), plan.after())
                      .compose(
                          x -> Configuration.commit(db, current, Configuration.Source.IMPORT, null, plan.changes()))
                      .map(revision -> new Imported(revision, plan.summary(), plan.report(exposure))));
    }

    /** Only what's different, but for roles, memberships, permissions and rules: they're few, and refer to each other. */
    private Future<Void> write(Snapshot before, Snapshot after) {
      return SnapshotWrite.write(db, before, after, SnapshotWrite.Permissions.REPLACED);
    }
  }
}
