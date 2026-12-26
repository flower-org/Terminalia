package com.terminalia.db;

import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

public final class UserStore {
  public record User(
      String id, String displayName, boolean enabled, Set<String> roles, boolean manageTerminals, boolean admin) {}

  private final Database database;

  /** The identity of a user who's always enabled, and an admin. */
  private final @Nullable String configuredAdmin;

  public UserStore(Database database, @Nullable String configuredAdmin) {
    this.database = database;
    this.configuredAdmin = configuredAdmin;
  }

  public CompletableFuture<Optional<User>> byIdentity(String certIdentity) {
    return database
        .read(
            c ->
                c.preparedQuery(
                        "SELECT u.id, u.display_name, u.enabled, r.id AS role, r.manage_terminals, r.admin,"
                            + " u.cert_identity"
                            + " FROM users u LEFT JOIN user_roles ur ON ur.user_id = u.id"
                            + " LEFT JOIN roles r ON r.id = ur.role_id WHERE u.cert_identity = ?")
                    .execute(Tuple.of(certIdentity)))
        .thenApply(
            rows -> {
              Set<String> roles = new TreeSet<>();
              boolean manage = false;
              boolean admin = certIdentity.equals(configuredAdmin);
              boolean configured = admin;
              Row last = null;
              for (Row row : rows) {
                last = row;
                if (row.getString("role") != null) {
                  roles.add(row.getString("role"));
                  manage |= row.getBoolean("manage_terminals");
                  admin |= row.getBoolean("admin");
                }
              }
              // The database ignores spaces at the end
              return last == null || !certIdentity.equals(last.getString("cert_identity"))
                  ? Optional.empty()
                  : Optional.of(
                      new User(
                          last.getString(0), last.getString(1), configured || last.getBoolean(2), roles, manage, admin));
            });
  }

  /** Those of {@code ids} whose users are disabled. */
  public CompletableFuture<Set<String>> disabled(Collection<String> ids) {
    return database
        .read(c -> c.query("SELECT id, cert_identity FROM users WHERE enabled = 0").execute())
        .thenApply(
            rows -> {
              Set<String> disabled = new HashSet<>();
              for (Row row : rows) {
                if (!row.getString(1).equals(configuredAdmin)) {
                  disabled.add(row.getString(0));
                }
              }
              disabled.retainAll(ids);
              return disabled;
            });
  }
}
