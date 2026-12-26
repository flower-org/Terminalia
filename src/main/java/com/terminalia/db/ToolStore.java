package com.terminalia.db;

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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;

/** Tools and permissions. Only the import writes them. */
public final class ToolStore {
  private static final Logger LOGGER = LogManager.getLogger(ToolStore.class);
  private static final TypeReference<Map<String, Limit>> LIMITS = new TypeReference<>() {};

  /** Tools with their zone, and the system if they're in one: the parent is either. */
  private static final String PERMITTED =
      "SELECT t.id, t.version, t.definition, p.constraints, parent.id, zone.name,"
          + " IF(parent.id = zone.id, NULL, parent.name), zone.recording_optional"
          + " FROM user_roles ur JOIN tool_permissions p ON p.role_id = ur.role_id JOIN tools t ON t.id = p.tool_id"
          + " JOIN scopes s ON s.id = t.scope_id JOIN scopes parent ON parent.id = s.parent_id"
          + " JOIN scopes zone ON zone.id = COALESCE(parent.parent_id, parent.id)"
          + " WHERE s.retired = 0 AND ur.user_id = ?";

  private final Database database;

  public ToolStore(Database database) {
    this.database = database;
  }

  /** The tools the user may run, by name. */
  public CompletableFuture<List<ToolAccess>> permitted(String userId) {
    return database
        .read(c -> c.preparedQuery(PERMITTED + " ORDER BY s.name, t.id, p.role_id").execute(Tuple.of(userId)))
        .thenApply(ToolStore::access);
  }

  public CompletableFuture<Optional<ToolAccess>> permitted(String userId, String toolId) {
    return database
        .read(c -> c.preparedQuery(PERMITTED + " AND t.id = ?").execute(Tuple.of(userId, toolId)))
        .thenApply(rows -> access(rows).stream().findFirst());
  }

  private static List<ToolAccess> access(RowSet<Row> rows) {
    Map<String, ToolAccess> tools = new LinkedHashMap<>();
    for (Row row : rows) {
      tools
          .computeIfAbsent(
              row.getString(0),
              id ->
                  new ToolAccess(
                      tool(row.getString(2)), row.getLong(1),
                      ToolPath.of(row.getString(4), row.getString(5), row.getString(6)), row.getBoolean(7),
                      new ArrayList<>()))
          .permissions()
          .add(Json.MAPPER.readValue(row.getString(3), LIMITS));
    }
    // Checked before anything can use them: not even an error message may have a value from such a tool
    return tools.values().stream().filter(ToolStore::isUsable).toList();
  }

  private static boolean isUsable(ToolAccess access) {
    List<String> problems = access.problems();
    if (!problems.isEmpty()) {
      LOGGER.error("Tool {} can't be used until it's corrected and imported again: {}", access.tool().id(), problems);
    }
    return problems.isEmpty();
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
        .read(c -> c.query("SELECT definition FROM tools").execute())
        .thenApply(
            rows -> {
              List<Tool> tools = new ArrayList<>();
              rows.forEach(row -> tools.add(tool(row.getString(0))));
              return tools.stream()
                  .filter(t -> t.backend() == Tool.Backend.PODMAN)
                  .map(Tool::runAs)
                  .distinct()
                  .toList();
            });
  }

  /**
   * Makes the database match the file, in one transaction. Users that aren't in it are disabled, zones, systems and
   * tools that aren't are retired, and roles and permissions that aren't are deleted. Returns a summary. Fails with a
   * RejectedImportException if the file doesn't suit what the database has.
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
                                    Audit.Type.IMPORT, Audit.Outcome.ALLOWED, Audit.Actor.GATEWAY, null, null, summary))
                            .map(summary)));
  }

  /** The file is valid, but it can't follow what's in the database. Nothing was changed. */
  public static final class RejectedImportException extends RuntimeException {
    RejectedImportException(List<String> problems) {
      super(String.join("\n", problems));
    }
  }

  /** A row of the table with that name. */
  private record Scope(
      String id, String kind, @Nullable String parent, String name, @Nullable Boolean recordingOptional) {}

  private record StoredScope(@Nullable String parent, boolean retired) {}

  private static final class Import {
    private static final int MAX_NAMED = 100;

    private final SqlClient db;
    private final ImportFile file;
    private int changedTools;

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
          .compose(x -> run("SELECT id, parent_id, retired FROM scopes FOR UPDATE"))
          .compose(this::replace);
    }

    private Future<String> replace(RowSet<Row> rows) {
      Map<String, StoredScope> stored = new TreeMap<>();
      rows.forEach(row -> stored.put(row.getString(0), new StoredScope(row.getString(1), row.getBoolean(2))));
      List<String> problems = movedToOtherZones(stored);
      if (!problems.isEmpty()) {
        return Future.failedFuture(new RejectedImportException(problems));
      }
      List<Scope> scopes = scopes();
      return run("DELETE FROM tool_permissions")
          .compose(x -> run("DELETE FROM user_roles"))
          .compose(x -> run("DELETE FROM roles"))
          .compose(x -> each(file.roles(), r -> run(
              "INSERT INTO roles (id, description, view_recordings, download_recordings, manage_terminals)"
                  + " VALUES (?, ?, ?, ?, ?)",
              r.id(), r.description(), r.viewRecordings(), r.downloadRecordings(), r.manageTerminals())))
          .compose(x -> users())
          .compose(x -> run("UPDATE scopes SET retired = 1"))
          .compose(x -> each(scopes, s -> run(
              "INSERT INTO scopes (id, kind, parent_id, name, recording_optional, retired) VALUES (?, ?, ?, ?, ?, 0)"
                  + " ON DUPLICATE KEY UPDATE parent_id = VALUES(parent_id), name = VALUES(name),"
                  + " recording_optional = VALUES(recording_optional), retired = 0",
              s.id(), s.kind(), s.parent(), s.name(), s.recordingOptional())))
          .compose(x -> tools())
          .compose(x -> each(file.permissions(), p -> run(
              "INSERT INTO tool_permissions (role_id, tool_id, constraints) VALUES (?, ?, ?)",
              p.role(), p.tool(), Json.write(p.constraints()))))
          .map(x -> summary(stored, scopes));
    }

    /** Its recordings would then belong to two zones, whose users have different rights. */
    private List<String> movedToOtherZones(Map<String, StoredScope> stored) {
      List<String> problems = new ArrayList<>();
      file.paths()
          .forEach(
              (tool, path) -> {
                StoredScope before = stored.get(ToolPath.toolId(tool));
                if (before != null && before.parent() != null) {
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
        scopes.add(new Scope(zoneId, "ZONE", null, zone.name(), zone.recordingOptional()));
        zone.systems()
            .forEach(
                s -> scopes.add(new Scope(ToolPath.systemId(zone.id(), s.id()), "SYSTEM", zoneId, s.name(), null)));
      }
      for (Tool tool : file.tools()) {
        String parent = Objects.requireNonNull(file.paths().get(tool.id())).parentId();
        scopes.add(new Scope(ToolPath.toolId(tool.id()), "TOOL", parent, tool.name(), null));
      }
      return scopes;
    }

    private String summary(Map<String, StoredScope> stored, List<Scope> scopes) {
      Set<String> now = scopes.stream().map(Scope::id).collect(Collectors.toSet());
      List<String> retired = new ArrayList<>();
      List<String> back = new ArrayList<>();
      stored.forEach(
          (id, before) -> {
            if (before.retired() && now.contains(id)) {
              back.add(id);
            } else if (!before.retired() && !now.contains(id)) {
              retired.add(id);
            }
          });
      return String.format(
              "%d roles, %d users, %d zones, %d tools (%d new or changed), %d permissions",
              file.roles().size(), file.users().size(), file.zones().size(), file.tools().size(), changedTools,
              file.permissions().size())
          + named("Retired", retired)
          + named("Back again", back);
    }

    /** Not all of them if there are many, as the audit log's entries are limited. */
    private static String named(String what, List<String> ids) {
      if (ids.isEmpty()) {
        return "";
      }
      String more = ids.size() > MAX_NAMED ? " and " + (ids.size() - MAX_NAMED) + " more" : "";
      return ". " + what + ": " + String.join(", ", ids.subList(0, Math.min(ids.size(), MAX_NAMED))) + more;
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

    private Future<Void> tools() {
      return run("SELECT id, version, definition FROM tools FOR UPDATE")
          .compose(
              rows -> {
                changedTools = 0;
                Map<String, Tool.Versioned> old = new HashMap<>();
                rows.forEach(
                    row -> old.put(row.getString(0), new Tool.Versioned(tool(row.getString(2)), row.getLong(1))));
                return each(file.tools(), tool -> {
                  Tool.Versioned before = old.get(tool.id());
                  if (before != null && before.tool().equals(tool)) {
                    return Future.succeededFuture();
                  }
                  changedTools++;
                  return run(
                      before == null
                          ? "INSERT INTO tools (scope_id, version, definition, updated_at, id) VALUES (?, ?, ?, ?, ?)"
                          : "UPDATE tools SET scope_id = ?, version = ?, definition = ?, updated_at = ? WHERE id = ?",
                      ToolPath.toolId(tool.id()), before == null ? 1L : before.version() + 1, Json.write(tool),
                      Database.utc(Instant.now()), tool.id());
                });
              });
    }
  }
}
