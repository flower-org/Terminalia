package com.terminalia.db;

import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

public final class UserStore {
  public record User(
      String id, String displayName, boolean enabled, Set<String> roles, boolean viewRecordings,
      boolean downloadRecordings, boolean manageTerminals) {}

  private final Database database;

  public UserStore(Database database) {
    this.database = database;
  }

  public CompletableFuture<Optional<User>> byIdentity(String certIdentity) {
    return database
        .read(
            c ->
                c.preparedQuery(
                        "SELECT u.id, u.display_name, u.enabled, r.id AS role, r.view_recordings,"
                            + " r.download_recordings, r.manage_terminals"
                            + " FROM users u LEFT JOIN user_roles ur ON ur.user_id = u.id"
                            + " LEFT JOIN roles r ON r.id = ur.role_id WHERE u.cert_identity = ?")
                    .execute(Tuple.of(certIdentity)))
        .thenApply(
            rows -> {
              Set<String> roles = new TreeSet<>();
              boolean view = false;
              boolean download = false;
              boolean manage = false;
              Row last = null;
              for (Row row : rows) {
                last = row;
                if (row.getString("role") != null) {
                  roles.add(row.getString("role"));
                  view |= row.getBoolean("view_recordings");
                  download |= row.getBoolean("download_recordings");
                  manage |= row.getBoolean("manage_terminals");
                }
              }
              return last == null
                  ? Optional.empty()
                  : Optional.of(
                      new User(
                          last.getString(0), last.getString(1), last.getBoolean(2), roles, view, download, manage));
            });
  }

  /** Those of {@code ids} whose users are disabled. */
  public CompletableFuture<Set<String>> disabled(Collection<String> ids) {
    return database
        .read(c -> c.query("SELECT id FROM users WHERE enabled = 0").execute())
        .thenApply(
            rows -> {
              Set<String> disabled = new HashSet<>();
              rows.forEach(row -> disabled.add(row.getString(0)));
              disabled.retainAll(ids);
              return disabled;
            });
  }
}
