package com.terminalia.db;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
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
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** Tools and who may launch them. Only the import writes them. */
public final class ToolStore {
  private static final Logger LOGGER = LogManager.getLogger(ToolStore.class);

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
   * which an import never leaves so for a tool that isn't, but the database may have it. With the base of each variant.
   */
  private static final String TOOLS =
      "SELECT t.id AS tool_id, t.version, v.definition, parent.id AS parent_id, zone.name AS zone_name,"
          + " IF(parent.id = zone.id, NULL, parent.name) AS system_name, zone.recording_optional, NULL AS rule_kind,"
          + " NULL AS rule_scope, NULL AS rule_target, NULL AS rule_decision, s.id AS scope_id, zone.id AS zone_id,"
          + " s.name AS tool_name, NULL AS roles_replace, NULL AS users_replace, t.variant_of"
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
          + " launch_all, NULL, NULL, NULL, roles_replace, users_replace, NULL FROM scopes"
          + " WHERE launch_all IS NOT NULL OR roles_replace <> 0 OR users_replace <> 0"
          + " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'ROLE' COLLATE ascii_bin, r.scope_id,"
          + " r.role_id, r.decision, NULL, NULL, NULL, NULL, NULL, NULL FROM user_roles ur"
          + " JOIN launch_role_rules r ON r.role_id = ur.role_id WHERE ur.user_id = ?"
          + " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'USER' COLLATE ascii_bin, scope_id,"
          + " user_id, decision, NULL, NULL, NULL, NULL, NULL, NULL FROM launch_user_rules WHERE user_id = ?";

  /**
   * The user's roles with their flags, in rows of {@link #RULES}' shape: in the same statement as the tools and the rules,
   * so that the kind and the tools are of one configuration. A single statement reads one view of the database, also at
   * READ COMMITTED, and two reads in a row, at that level, may not: an import in between could pair the launches before
   * it with the kind after it.
   */
  private static final String KINDS =
      " UNION ALL SELECT NULL, NULL, NULL, NULL, NULL, NULL, NULL, _ascii 'KIND' COLLATE ascii_bin, NULL, r.id, NULL,"
          + " NULL, NULL, NULL, r.admin, r.reviewer, NULL FROM user_roles ur JOIN roles r ON r.id = ur.role_id"
          + " WHERE ur.user_id = ?";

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

  /** With its base, if it's a variant: whether the variant can be used depends on it. */
  public CompletableFuture<Optional<ToolAccess>> permitted(String userId, String toolId) {
    return database
        .read(
            c ->
                c.preparedQuery(TOOLS + " AND (t.id = ? OR t.id = (SELECT variant_of FROM tools WHERE id = ?))" + RULES)
                    .execute(Tuple.of(toolId, toolId, userId, userId)))
        .thenApply(rows -> access(rows, userId).stream().filter(a -> a.tool().id().equals(toolId)).findFirst());
  }

  /**
   * Which recordings the user sees: of the tools they may launch now, as {@link #permitted} finds them, their own or
   * everyone's, by their roles. In one read, so that a change in between can't mix the two.
   */
  public CompletableFuture<RecordingAccess> recordingAccess(String userId) {
    return database
        .read(c -> c.preparedQuery(TOOLS + RULES + KINDS).execute(Tuple.of(userId, userId, userId)))
        .thenApply(rows -> {
          List<RecordingAccess.Role> own = new ArrayList<>();
          for (Row row : rows) {
            if (KIND.equals(row.getString(7))) {
              own.add(new RecordingAccess.Role(
                  Objects.requireNonNull(row.getString(9)), flag(row.getInteger(14)), reviewer(row.getInteger(15))));
            }
          }
          List<String> launchable = access(rows, userId).stream().map(a -> a.tool().id()).toList();
          return RecordingAccess.of(userId, own, launchable);
        });
  }

  private static final String KIND = "KIND";

  /** Only 1: a damaged flag makes nobody a reviewer, as {@link Snapshot.Role#reviewer} reads it too. */
  static boolean reviewer(@Nullable Integer stored) {
    return stored != null && stored == 1;
  }

  private static List<ToolAccess> access(RowSet<Row> rows, String userId) {
    List<RuleRow> ruleRows = new ArrayList<>();
    List<Row> tools = new ArrayList<>();
    for (Row row : rows) {
      String kind = row.getString(7);
      if (kind == null) {
        tools.add(row);
      } else if (!kind.equals(KIND)) {
        ruleRows.add(new RuleRow(kind, row.getString(8), row.getString(9), row.getString(10), row.getInteger(14),
            row.getInteger(15)));
      }
    }
    LaunchRules rules = rules(ruleRows);
    Set<String> roles = roles(ruleRows);
    Map<String, @Nullable String> variantOf = new HashMap<>();
    tools.forEach(row -> variantOf.put(row.getString(0), row.getString(16)));
    List<Row> allowed = tools.stream().filter(row -> allowed(rules, row, userId, roles)).toList();
    // The others needn't be read any further, but for the bases of variants: whether they may launch those or not
    Set<String> needed = new HashSet<>();
    allowed.forEach(row -> {
      needed.add(row.getString(0));
      if (row.getString(16) != null) {
        needed.add(row.getString(16));
      }
    });
    Map<String, ToolAccess> alone = new HashMap<>();
    tools.stream()
        .filter(row -> needed.contains(row.getString(0)))
        .forEach(row -> usable(row).ifPresent(access -> alone.put(row.getString(0), access)));
    Map<String, ToolAccess> usable = Launchability.asStored(alone, variantOf::get, true);
    return allowed.stream().map(row -> usable.get(row.getString(0))).filter(Objects::nonNull).toList();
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
    String parent = row.getString(3);
    return Launchability.usable(
        row.getString(0), row.getLong(1), row.getString(2), row.getString(11), parent, row.getString(12),
        row.getString(4), row.getString(5), row.getBoolean(6), true);
  }

  /**
   * What a user the rules allow may do with the tool. Only a variant's limits narrow it, which
   * {@link com.terminalia.tool.CommandResolver} checks on every launch, whatever the browser sent.
   */
  static ToolAccess launchable(Tool tool, long version, ToolPath path, boolean recordingOptional) {
    return new ToolAccess(tool, version, path, recordingOptional);
  }

  /** Fails for anything that isn't a tool, also for JSON null, which would read as no tool at all. */
  public static Tool tool(String definition) {
    Tool tool = Json.MAPPER
        .readerFor(Tool.class)
        .without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .readValue(definition);
    if (tool == null) {
      throw new IllegalArgumentException("The definition is null");
    }
    return tool;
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
    if (tool == null || !isAsWritten(EXACT.readTree(definition), EXACT.readTree(Json.write(tool)))) {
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
   * @param exposedPeople the certificate identities of those who newly see one of those recordings
   */
  public record Preview(ImportPlan plan, int exposure, List<String> exposedPeople) {
    public String report() {
      return plan.report(exposure, exposedPeople);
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
                          Future<TerminalStore.Exposed> exposure =
                              plan.verdict() == ImportPlan.Verdict.CURRENT
                                  ? Future.succeededFuture(TerminalStore.Exposed.NOT_COUNTED)
                                  : TerminalStore.exposed(db, plan.exposedGroups());
                          return exposure.compose(
                              counted ->
                                  Configuration.read(db)
                                      .compose(
                                          last ->
                                              last.equals(first)
                                                  ? Future.succeededFuture(new Preview(
                                                      plan, counted.recordings(), counted.identities(plan.after())))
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
      return TerminalStore.exposed(db, plan.exposedGroups())
          .compose(
              exposed ->
                  write(plan.before(), plan.after())
                      .compose(
                          x -> Configuration.commit(db, current, Configuration.Source.IMPORT, null, plan.changes()))
                      .map(revision -> new Imported(
                          revision, plan.summary(),
                          plan.report(exposed.recordings(), exposed.identities(plan.after())))));
    }

    /** Only what's different, but for roles, memberships and rules: they're few, and refer to each other. */
    private Future<Void> write(Snapshot before, Snapshot after) {
      return SnapshotWrite.write(db, before, after);
    }
  }
}
