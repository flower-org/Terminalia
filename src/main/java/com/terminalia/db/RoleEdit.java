package com.terminalia.db;

import com.terminalia.tool.ImportFile;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * A role added, or changed, in the browser: its description, and whether it makes its users admins or reviewers or lets
 * them manage all terminals. Its id is given once and stays. What's left out stays as it is. Who may launch what is
 * changed only by import, for now.
 *
 * @param adding whether it's new
 * @param description an empty one takes it away
 */
public record RoleEdit(
    boolean adding, String roleId, @Nullable String description, @Nullable Boolean manageTerminals,
    @Nullable Boolean admin, @Nullable Boolean reviewer) implements AdminWriter.Edit {

  public static RoleEdit add(
      String roleId, @Nullable String description, @Nullable Boolean manageTerminals, @Nullable Boolean admin,
      @Nullable Boolean reviewer) {
    return new RoleEdit(true, roleId, description, manageTerminals, admin, reviewer);
  }

  public static RoleEdit change(
      String roleId, @Nullable String description, @Nullable Boolean manageTerminals, @Nullable Boolean admin,
      @Nullable Boolean reviewer) {
    return new RoleEdit(false, roleId, description, manageTerminals, admin, reviewer);
  }

  @Override
  public Snapshot apply(Snapshot before) {
    List<String> problems = new ArrayList<>();
    if (adding) {
      String problem = ImportFile.roleIdProblem(roleId);
      if (problem != null) {
        problems.add("the role id " + problem);
      }
    }
    if (description != null) {
      String problem = ImportFile.descriptionProblem(description);
      if (problem != null) {
        problems.add("the description " + problem);
      }
    }
    Snapshot.Role was = before.roles().get(roleId);
    if (!adding && was == null) {
      throw new AdminWriter.NotFound();
    }
    if (!problems.isEmpty()) {
      throw new AdminWriter.Invalid(problems);
    }
    Snapshot.Role role;
    if (adding) {
      if (was != null) {
        throw new AdminWriter.TakenRole();
      }
      role =
          new Snapshot.Role(
              roleId, description == null || description.isEmpty() ? null : description,
              Boolean.TRUE.equals(manageTerminals) ? 1 : 0, Boolean.TRUE.equals(admin) ? 1 : 0,
              Boolean.TRUE.equals(reviewer) ? 1 : 0);
    } else {
      Snapshot.Role stored = Objects.requireNonNull(was);
      // What's stored stays as it is, also a number that's neither 1 nor 0, unless it's changed here
      role =
          new Snapshot.Role(
              roleId,
              description == null ? stored.description() : description.isEmpty() ? null : description,
              manageTerminals == null ? stored.manageTerminals() : manageTerminals ? 1 : 0,
              admin == null ? stored.admin() : admin ? 1 : 0,
              reviewer == null ? stored.reviewer() : reviewer ? 1 : 0);
    }
    Map<String, Snapshot.Role> roles = new TreeMap<>(before.roles());
    roles.put(roleId, role);
    return new Snapshot(
        before.users(), roles, before.scopes(), before.tools(), before.latestVersions(), before.launch(),
        before.variants());
  }

  @Override
  public String subject(Snapshot after) {
    return roleId;
  }

  @Override
  public Future<Void> write(SqlClient db, Snapshot before, Snapshot after) {
    Snapshot.Role role = Objects.requireNonNull(after.roles().get(roleId));
    // As numbers: what isn't changed is written as it's stored
    Tuple values = Tuple.of(role.description(), role.manageTerminals(), role.admin(), role.reviewer(), roleId);
    return (before.roles().containsKey(roleId)
            ? db.preparedQuery(
                    "UPDATE roles SET description = ?, manage_terminals = ?, admin = ?, reviewer = ? WHERE id = ?")
                .execute(values)
            : db.preparedQuery(
                    "INSERT INTO roles (description, manage_terminals, admin, reviewer, id) VALUES (?, ?, ?, ?, ?)")
                .execute(values))
        .mapEmpty();
  }

  @Override
  public String summary(Snapshot before, Snapshot after) {
    Snapshot.Role role = Objects.requireNonNull(after.roles().get(roleId));
    Snapshot.Role was = before.roles().get(roleId);
    List<String> fields = new ArrayList<>();
    if (was == null) {
      if (role.admin() == 1) {
        fields.add("admin");
      }
      if (role.reviewer() == 1) {
        fields.add("reviewer");
      }
      if (role.manageTerminals() == 1) {
        fields.add("manageTerminals");
      }
      return "Added role " + roleId + " in the browser" + (fields.isEmpty() ? "" : ": " + String.join(", ", fields));
    }
    if (!Objects.equals(was.description(), role.description())) {
      fields.add("description");
    }
    if (was.admin() != role.admin()) {
      fields.add("admin " + (role.admin() == 1 ? "on" : "off"));
    }
    if (was.reviewer() != role.reviewer()) {
      fields.add("reviewer " + (role.reviewer() == 1 ? "on" : "off"));
    }
    if (was.manageTerminals() != role.manageTerminals()) {
      fields.add("manageTerminals " + (role.manageTerminals() == 1 ? "on" : "off"));
    }
    return "Changed role " + roleId + " in the browser: " + String.join(", ", fields);
  }
}
