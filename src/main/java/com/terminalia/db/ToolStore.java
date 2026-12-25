package com.terminalia.db;

import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;

/** Tools and permissions. Only the import writes them. */
public final class ToolStore {
  private static final Logger LOGGER = LogManager.getLogger(ToolStore.class);
  private static final TypeReference<Map<String, Limit>> LIMITS = new TypeReference<>() {};

  private static final String PERMITTED =
      "SELECT t.id, t.version, t.definition, p.constraints FROM user_roles ur"
          + " JOIN tool_permissions p ON p.role_id = ur.role_id JOIN tools t ON t.id = p.tool_id"
          + " WHERE t.enabled = 1 AND ur.user_id = ?";

  private final Database database;

  public ToolStore(Database database) {
    this.database = database;
  }

  /** The tools the user may run, by name. */
  public CompletableFuture<List<ToolAccess>> permitted(String userId) {
    return database
        .read(c -> c.preparedQuery(PERMITTED + " ORDER BY t.name, t.id, p.role_id").execute(Tuple.of(userId)))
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
              id -> new ToolAccess(tool(row.getString(2)), row.getLong(1), new ArrayList<>()))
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

  /** The accounts Podman tools run as, disabled tools included: they may have left containers. */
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
   * Makes the database match the file, in one transaction: users and tools that aren't in it are disabled, roles and
   * permissions that aren't are deleted. Returns a summary.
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

  private static final class Import {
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
      return run("DELETE FROM tool_permissions")
          .compose(x -> run("DELETE FROM user_roles"))
          .compose(x -> run("DELETE FROM roles"))
          .compose(x -> each(file.roles(), r -> run(
              "INSERT INTO roles (id, description, view_recordings, download_recordings, manage_terminals)"
                  + " VALUES (?, ?, ?, ?, ?)",
              r.id(), r.description(), r.viewRecordings(), r.downloadRecordings(), r.manageTerminals())))
          .compose(x -> users())
          .compose(x -> tools())
          .compose(x -> each(file.permissions(), p -> run(
              "INSERT INTO tool_permissions (role_id, tool_id, constraints) VALUES (?, ?, ?)",
              p.role(), p.tool(), Json.write(p.constraints()))))
          .map(x -> String.format(
              "%d roles, %d users, %d tools (%d new or changed), %d permissions",
              file.roles().size(), file.users().size(), file.tools().size(), changedTools, file.permissions().size()));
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
                return run("UPDATE tools SET enabled = 0")
                    .compose(x -> each(file.tools(), tool -> {
                      Tool.Versioned before = old.get(tool.id());
                      if (before != null && before.tool().equals(tool)) {
                        return run("UPDATE tools SET enabled = 1 WHERE id = ?", tool.id());
                      }
                      changedTools++;
                      return run(
                          before == null
                              ? "INSERT INTO tools (name, version, definition, updated_at, enabled, id) VALUES (?, ?, ?, ?, 1, ?)"
                              : "UPDATE tools SET name = ?, version = ?, definition = ?, updated_at = ?, enabled = 1 WHERE id = ?",
                          tool.name(), before == null ? 1L : before.version() + 1, Json.write(tool),
                          Database.utc(Instant.now()), tool.id());
                    }));
              });
    }
  }
}
