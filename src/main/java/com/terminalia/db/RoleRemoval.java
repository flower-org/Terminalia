package com.terminalia.db;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * A role removed in the browser, as an import that leaves it out removes it: its memberships and all its settings go,
 * also those kept for what's retired. Adding a role of that id again gives it none of them back.
 */
public record RoleRemoval(String roleId) implements AdminWriter.Edit {

  @Override
  public Snapshot apply(Snapshot before) {
    if (!before.roles().containsKey(roleId)) {
      throw new AdminWriter.NotFound();
    }
    Map<String, Snapshot.Role> roles = new TreeMap<>(before.roles());
    roles.remove(roleId);
    Map<String, Snapshot.User> users = new TreeMap<>();
    before
        .users()
        .forEach(
            (identity, u) -> {
              if (u.roles().contains(roleId)) {
                TreeSet<String> left = new TreeSet<>(u.roles());
                left.remove(roleId);
                u = new Snapshot.User(u.id(), u.certIdentity(), u.displayName(), u.enabled(), left);
              }
              users.put(identity, u);
            });
    List<Snapshot.Permission> permissions =
        before.permissions().stream().filter(p -> !p.role().equals(roleId)).toList();
    // Its rules go for good. A replacement stays, also if it's empty now: it still keeps out what's inherited
    Map<String, Snapshot.Launch> launch = new TreeMap<>();
    before.launch().forEach(
        (scope, rules) -> {
          Map<String, String> left = new TreeMap<>(rules.roles());
          left.remove(roleId);
          Snapshot.Launch now =
              new Snapshot.Launch(rules.all(), rules.rolesReplace(), left, rules.usersReplace(), rules.users());
          if (now.all() != null || now.rolesReplace() != 0 || !left.isEmpty() || now.usersReplace() != 0
              || !now.users().isEmpty()) {
            launch.put(scope, now);
          }
        });
    return new Snapshot(
        users, roles, before.scopes(), before.tools(), before.latestVersions(), permissions, launch,
        before.variants());
  }

  @Override
  public String subject(Snapshot after) {
    return roleId;
  }

  /** What refers to the role first. */
  @Override
  public Future<Void> write(SqlClient db, Snapshot before, Snapshot after) {
    Tuple id = Tuple.of(roleId);
    return db.preparedQuery("DELETE FROM user_roles WHERE role_id = ?")
        .execute(id)
        .compose(x -> db.preparedQuery("DELETE FROM role_permissions WHERE role_id = ?").execute(id))
        // Its launch rules. The replace flags stay, also where it had the only rule
        .compose(x -> db.preparedQuery("DELETE FROM launch_role_rules WHERE role_id = ?").execute(id))
        .compose(x -> db.preparedQuery("DELETE FROM roles WHERE id = ?").execute(id))
        .mapEmpty();
  }

  @Override
  public String summary(Snapshot before, Snapshot after) {
    long memberships = before.users().values().stream().filter(u -> u.roles().contains(roleId)).count();
    List<RoleView.Setting> settings = RoleView.settings(before, roleId);
    long retired = settings.stream().filter(RoleView.Setting::retired).count();
    return "Removed role " + roleId + " in the browser: " + memberships + " membership" + (memberships == 1 ? "" : "s")
        + ", " + settings.size() + " setting" + (settings.size() == 1 ? "" : "s")
        + (retired == 0 ? "" : " (" + retired + " for what's retired)");
  }

  @Override
  public boolean removesRole() {
    return true;
  }

  @Override
  public RoleView.Removal removal(
      Snapshot before, Snapshot after, @Nullable String configuredAdmin, Set<List<String>> launchPaths) {
    return RoleView.removal(before, after, roleId, configuredAdmin, launchPaths);
  }
}
