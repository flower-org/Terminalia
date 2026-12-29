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
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Writes what's changed from one snapshot to the next, in the tables of version 9: for an import, and for the upgrade's
 * data stage. Only after {@link Configuration#lock}, in the same transaction.
 */
final class SnapshotWrite {
  /** Parents before what's in them. */
  private static final List<String> KINDS = List.of("ZONE", "SYSTEM", "TOOL");

  /** How the rows of role_permissions are written. */
  enum Permissions {
    /** All again: they're few, and refer to roles, which are written again as well. */
    REPLACED,
    /**
     * Only added to or changed, by their recording settings: the upgrade's data stage keeps the launch settings of
     * version 8 in the rows it finds, for the validation that follows. Roles and users aren't written then.
     */
    KEPT
  }

  private final SqlClient db;

  private SnapshotWrite(SqlClient db) {
    this.db = db;
  }

  static Future<Void> write(SqlClient db, Snapshot before, Snapshot after, Permissions permissions) {
    return new SnapshotWrite(db).write(before, after, permissions);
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

  private Future<Void> write(Snapshot before, Snapshot after, Permissions mode) {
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
    Future<Void> done = run("DELETE FROM launch_role_rules").compose(x -> run("DELETE FROM launch_user_rules")).mapEmpty();
    if (mode == Permissions.REPLACED) {
      done =
          done.compose(x -> run("DELETE FROM role_permissions"))
              .compose(x -> run("DELETE FROM user_roles"))
              .compose(x -> run("DELETE FROM roles"))
              .compose(x -> each(after.roles().values(), r -> run(
                  "INSERT INTO roles (id, description, manage_terminals, admin) VALUES (?, ?, ?, ?)",
                  r.id(), r.description(), r.manageTerminals(), r.admin())))
              .compose(x -> each(after.users().values(), user -> user(before.users().get(user.certIdentity()), user)));
    }
    return done
        .compose(x -> each(scopes, s -> run(
            "INSERT INTO scopes (id, kind, parent_id, name, recording_optional, own_replay, retired)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE kind = VALUES(kind), parent_id = VALUES(parent_id), name = VALUES(name),"
                + " recording_optional = VALUES(recording_optional), own_replay = VALUES(own_replay),"
                + " retired = VALUES(retired)",
            s.id(), s.kind(), s.parent(), s.name(), s.recordingOptional(), s.ownReplay(), s.retired())))
        .compose(x -> each(tools, tool -> tool(before.tools().get(tool.id()), tool, after.variants().get(tool.id()))))
        .compose(x -> permissions(before, after, mode))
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
                "INSERT INTO tools (scope_id, version, updated_at, variant_of, variant_role, id) VALUES (?, ?, ?, ?, ?, ?)",
                tool.scope(), tool.version(), now, variant == null ? null : variant.of(),
                variant == null ? null : variant.role(), tool.id())
            : run(
                "UPDATE tools SET scope_id = ?, version = ?, updated_at = ? WHERE id = ?",
                tool.scope(), tool.version(), now, tool.id()))
        .mapEmpty();
  }

  private Future<Void> permissions(Snapshot before, Snapshot after, Permissions mode) {
    if (mode == Permissions.REPLACED) {
      return each(after.permissions(), p -> run(
          "INSERT INTO role_permissions (role_id, scope_id, own_recordings, others_recordings) VALUES (?, ?, ?, ?)",
          p.role(), p.scope(), p.own(), p.others()));
    }
    Map<List<String>, Snapshot.Permission> was = new java.util.HashMap<>();
    before.permissions().forEach(p -> was.put(List.of(p.role(), p.scope()), p));
    return each(
        after.permissions().stream()
            .filter(p -> {
              Snapshot.Permission old = was.get(List.of(p.role(), p.scope()));
              return old == null || !Objects.equals(old.own(), p.own()) || !Objects.equals(old.others(), p.others());
            })
            .toList(),
        p -> run(
            "INSERT INTO role_permissions (role_id, scope_id, own_recordings, others_recordings) VALUES (?, ?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE own_recordings = VALUES(own_recordings),"
                + " others_recordings = VALUES(others_recordings)",
            p.role(), p.scope(), p.own(), p.others()));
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
