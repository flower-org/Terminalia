package com.terminalia.db;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Writes what's changed from one snapshot to the next: for an import, or an admin's change. Roles, memberships and launch
 * rules are written again, as they're few and refer to each other. Only after {@link Configuration#lock}, in the same
 * transaction.
 */
final class SnapshotWrite {
  /** Parents before what's in them. */
  private static final List<String> KINDS = List.of("ZONE", "SYSTEM", "TOOL");

  private final SqlClient db;

  private SnapshotWrite(SqlClient db) {
    this.db = db;
  }

  static Future<Void> write(SqlClient db, Snapshot before, Snapshot after) {
    return new SnapshotWrite(db).write(before, after);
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

  private Future<Void> write(Snapshot before, Snapshot after) {
    List<Snapshot.Scope> scopes =
        after.scopes().values().stream()
            .filter(scope -> !scope.equals(before.scopes().get(scope.id())))
            .sorted(Comparator.comparingInt(scope -> KINDS.indexOf(scope.kind())))
            .toList();
    // Bases before their variants, which refer to them
    List<Snapshot.StoredTool> tools =
        after.tools().values().stream()
            .sorted(Comparator.comparing((Snapshot.StoredTool tool) -> after.variants().containsKey(tool.id())))
            .toList();
    return run("DELETE FROM launch_role_rules")
        .compose(x -> run("DELETE FROM launch_user_rules"))
        .compose(x -> run("DELETE FROM user_roles"))
        .compose(x -> run("DELETE FROM roles"))
        .compose(x -> each(after.roles().values(), r -> run(
            "INSERT INTO roles (id, description, manage_terminals, admin, reviewer) VALUES (?, ?, ?, ?, ?)",
            r.id(), r.description(), r.manageTerminals(), r.admin(), r.reviewer())))
        .compose(x -> each(after.users().values(), user -> user(before.users().get(user.certIdentity()), user)))
        .compose(x -> each(scopes, s -> run(
            "INSERT INTO scopes (id, kind, parent_id, name, recording_optional, retired) VALUES (?, ?, ?, ?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE kind = VALUES(kind), parent_id = VALUES(parent_id), name = VALUES(name),"
                + " recording_optional = VALUES(recording_optional), retired = VALUES(retired)",
            s.id(), s.kind(), s.parent(), s.name(), s.recordingOptional(), s.retired())))
        .compose(x -> each(tools, tool -> tool(before.tools().get(tool.id()), tool, after.variants().get(tool.id()))))
        .compose(x -> launch(before, after));
  }

  private Future<Void> user(Snapshot.@Nullable User before, Snapshot.User user) {
    Future<?> saved = Future.succeededFuture();
    if (before == null) {
      saved =
          run(
              "INSERT INTO users (id, cert_identity, display_name, enabled, created_at) VALUES (?, ?, ?, ?, ?)",
              user.id(), user.certIdentity(), user.displayName(), user.enabled(), Database.utc(Instant.now()));
    } else if (!before.equals(user)) {
      saved =
          run("UPDATE users SET display_name = ?, enabled = ? WHERE id = ?", user.displayName(), user.enabled(), user.id());
    }
    return saved.compose(x -> each(user.roles(), role ->
        run("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user.id(), role)));
  }

  /** A tool that's only linked to the wrong scope keeps its version. What makes it a variant is only ever inserted. */
  private Future<Void> tool(
      Snapshot.@Nullable StoredTool before, Snapshot.StoredTool tool, Snapshot.@Nullable Variant variant) {
    if (tool.equals(before)) {
      return Future.succeededFuture();
    }
    if (before != null && before.version() == tool.version()) {
      return run("UPDATE tools SET scope_id = ? WHERE id = ?", tool.scope(), tool.id()).mapEmpty();
    }
    LocalDateTime now = Database.utc(Instant.now());
    Future<?> version =
        run(
            "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES (?, ?, ?, ?)",
            tool.id(), tool.version(), tool.definition(), now);
    return version
        .compose(x -> before == null
            ? run(
                "INSERT INTO tools (scope_id, version, updated_at, variant_of, id) VALUES (?, ?, ?, ?, ?)",
                tool.scope(), tool.version(), now, variant == null ? null : variant.of(), tool.id())
            : run(
                "UPDATE tools SET scope_id = ?, version = ?, updated_at = ? WHERE id = ?",
                tool.scope(), tool.version(), now, tool.id()))
        .mapEmpty();
  }

  /** The flags of every scope whose rules changed, and all rules, which were deleted. */
  private Future<Void> launch(Snapshot before, Snapshot after) {
    Set<String> changed = new TreeSet<>();
    before.launch().forEach((scope, rules) -> {
      if (!rules.equals(after.launch().get(scope))) {
        changed.add(scope);
      }
    });
    after.launch().forEach((scope, rules) -> {
      if (!rules.equals(before.launch().get(scope))) {
        changed.add(scope);
      }
    });
    Snapshot.Launch none = new Snapshot.Launch(null, 0, Map.of(), 0, Map.of());
    return each(changed, scope -> {
          Snapshot.Launch rules = after.launch().getOrDefault(scope, none);
          return run(
              "UPDATE scopes SET launch_all = ?, roles_replace = ?, users_replace = ? WHERE id = ?",
              rules.all(), rules.rolesReplace(), rules.usersReplace(), scope);
        })
        .compose(x -> each(after.launch().entrySet(), entry -> each(new TreeSet<>(entry.getValue().roles().keySet()),
            role -> run(
                "INSERT INTO launch_role_rules (scope_id, role_id, decision) VALUES (?, ?, ?)",
                entry.getKey(), role, entry.getValue().roles().get(role)))))
        .compose(x -> each(after.launch().entrySet(), entry -> each(new TreeSet<>(entry.getValue().users().keySet()),
            user -> run(
                "INSERT INTO launch_user_rules (scope_id, user_id, decision) VALUES (?, ?, ?)",
                entry.getKey(), user, entry.getValue().users().get(user)))));
  }
}
