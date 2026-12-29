package com.terminalia.db;

import com.terminalia.tool.ImportFile;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A person added, or changed, in the browser: their name, whether they're enabled, their roles. Their certificate
 * identity is given once and stays. What's left out stays as it is, so that changing someone's name leaves alone what's
 * stored of whether they're enabled, also for the admin the settings name, who may sign in either way.
 *
 * @param userId null to add someone
 * @param certIdentity only to add someone
 */
public record PersonEdit(
    @Nullable String userId, @Nullable String certIdentity, @Nullable String displayName, @Nullable Boolean enabled,
    @Nullable List<String> roles) implements AdminWriter.Edit {

  public static PersonEdit add(
      String certIdentity, @Nullable String displayName, @Nullable Boolean enabled, @Nullable List<String> roles) {
    return new PersonEdit(null, certIdentity, displayName, enabled, roles);
  }

  public static PersonEdit change(
      String userId, @Nullable String displayName, @Nullable Boolean enabled, @Nullable List<String> roles) {
    return new PersonEdit(userId, null, displayName, enabled, roles);
  }

  @Override
  public Snapshot apply(Snapshot before) {
    List<String> problems = new ArrayList<>();
    if (userId == null) {
      String problem = ImportFile.identityProblem(certIdentity == null ? "" : certIdentity);
      if (problem != null) {
        problems.add("the certificate identity " + problem);
      }
    }
    if (displayName != null) {
      String problem = ImportFile.displayNameProblem(displayName);
      if (problem != null) {
        problems.add("the display name " + problem);
      }
    }
    for (String role : roles == null ? List.<@Nullable String>of() : roles) {
      if (role == null) {
        problems.add("a role can't be empty");
      } else if (!before.roles().containsKey(role)) {
        problems.add("there's no role " + role);
      }
    }
    Snapshot.User was =
        userId == null
            ? null
            : before.users().values().stream()
                .filter(u -> u.id().equals(userId))
                .findFirst()
                .orElseThrow(AdminWriter.NotFound::new);
    if (!problems.isEmpty()) {
      throw new AdminWriter.Invalid(problems);
    }
    Snapshot.User user;
    if (was == null) {
      String identity = Objects.requireNonNull(certIdentity);
      if (before.users().containsKey(identity)) {
        throw new AdminWriter.TakenIdentity();
      }
      // A new one for each attempt: nothing of an attempt that failed is there
      user =
          new Snapshot.User(
              UUID.randomUUID().toString(), identity, displayName == null ? ImportFile.nameOf(identity) : displayName,
              enabled == null || enabled ? 1 : 0, new TreeSet<>(roles == null ? List.of() : roles));
    } else {
      user =
          new Snapshot.User(
              was.id(), was.certIdentity(), displayName == null ? was.displayName() : displayName,
              enabled == null ? was.enabled() : enabled ? 1 : 0, roles == null ? was.roles() : new TreeSet<>(roles));
    }
    Map<String, Snapshot.User> users = new TreeMap<>(before.users());
    users.put(user.certIdentity(), user);
    return new Snapshot(
        users, before.roles(), before.scopes(), before.tools(), before.latestVersions(), before.permissions(),
        before.launch(), before.variants());
  }

  /** The user this is of, after it. */
  private Snapshot.User person(Snapshot after) {
    return after.users().values().stream()
        .filter(u -> userId == null ? u.certIdentity().equals(certIdentity) : u.id().equals(userId))
        .findFirst()
        .orElseThrow();
  }

  @Override
  public String subject(Snapshot after) {
    return person(after).id();
  }

  @Override
  public Future<Void> write(SqlClient db, Snapshot before, Snapshot after) {
    Snapshot.User user = person(after);
    Snapshot.User was = before.users().get(user.certIdentity());
    Future<?> saved = Future.succeededFuture();
    if (was == null) {
      saved =
          db.preparedQuery(
                  "INSERT INTO users (id, cert_identity, display_name, enabled, created_at) VALUES (?, ?, ?, ?, ?)")
              .execute(
                  Tuple.of(
                      user.id(), user.certIdentity(), user.displayName(), user.enabled() == 1,
                      Database.utc(Instant.now())));
    } else if (!was.displayName().equals(user.displayName()) || was.enabled() != user.enabled()) {
      saved =
          db.preparedQuery("UPDATE users SET display_name = ?, enabled = ? WHERE id = ?")
              .execute(Tuple.of(user.displayName(), user.enabled() == 1, user.id()));
    }
    if (was != null && was.roles().equals(user.roles())) {
      return saved.mapEmpty();
    }
    Future<?> roles =
        saved.compose(x -> db.preparedQuery("DELETE FROM user_roles WHERE user_id = ?").execute(Tuple.of(user.id())));
    for (String role : user.roles()) {
      roles =
          roles.compose(
              x ->
                  db.preparedQuery("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)")
                      .execute(Tuple.of(user.id(), role)));
    }
    return roles.mapEmpty();
  }

  @Override
  public String summary(Snapshot before, Snapshot after) {
    Snapshot.User user = person(after);
    Snapshot.User was = before.users().get(user.certIdentity());
    if (was == null) {
      return "Added user " + user.certIdentity() + " in the browser";
    }
    List<String> fields = new ArrayList<>();
    if (!was.displayName().equals(user.displayName())) {
      fields.add("displayName");
    }
    if (was.enabled() != user.enabled()) {
      fields.add(user.enabled() == 1 ? "enabled" : "disabled");
    }
    if (!was.roles().equals(user.roles())) {
      List<String> added = user.roles().stream().filter(r -> !was.roles().contains(r)).toList();
      List<String> removed = was.roles().stream().filter(r -> !user.roles().contains(r)).toList();
      fields.add(
          "roles"
              + (added.isEmpty() ? "" : " +" + String.join(" +", added))
              + (removed.isEmpty() ? "" : " -" + String.join(" -", removed)));
    }
    return "Changed user " + user.certIdentity() + " in the browser: " + String.join(", ", fields);
  }
}
