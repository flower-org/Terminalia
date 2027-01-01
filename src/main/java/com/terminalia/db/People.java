package com.terminalia.db;

import com.terminalia.db.Configuration.Revision;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/** People, roles and what they may do, for admins: as committed, with the revision it's of. Writes nothing. */
public final class People {
  private final Database database;
  private final @Nullable String configuredAdmin;

  /** @param configuredAdmin the identity the settings name as an admin, if they do */
  public People(Database database, @Nullable String configuredAdmin) {
    this.database = database;
    this.configuredAdmin = configuredAdmin;
  }

  /**
   * Everyone, also those disabled.
   *
   * @param recoveryIdentity the one the settings name as an admin, if they do
   * @param recoveryStored whether a user has that identity: without, nobody can sign in with it
   */
  public record Listing(
      Revision revision, @Nullable String recoveryIdentity, boolean recoveryStored, List<EffectiveAccess.Person> people,
      List<RoleChoice> roles) {}

  /** A role someone can be given. */
  public record RoleChoice(
      String id, @Nullable String description, boolean admin, boolean reviewer, boolean manageTerminals) {}

  /**
   * The last change to someone's user.
   *
   * @param by the display name of the admin who saved it, or null for an import
   */
  public record LastChange(Revision revision, Configuration.Source source, @Nullable String by, Instant at) {}

  /**
   * Someone, as an admin sees them.
   *
   * @param lastChange null if there's no history of them
   */
  public record Details(Revision revision, EffectiveAccess.Details access, @Nullable LastChange lastChange) {}

  public CompletableFuture<Listing> list() {
    return read(
        (revision, snapshot) ->
            new Listing(
                revision, configuredAdmin, configuredAdmin != null && snapshot.users().containsKey(configuredAdmin),
                EffectiveAccess.people(snapshot, configuredAdmin),
                snapshot.roles().values().stream()
                    .map(r -> new RoleChoice(
                        r.id(), r.description(), r.admin() == 1, r.reviewer() == 1, r.manageTerminals() == 1))
                    .toList()));
  }

  /** Every role, with who has it and what it allows, at one revision. */
  public record RoleListing(Revision revision, List<RoleView.Role> roles) {}

  public CompletableFuture<RoleListing> roles() {
    return read((revision, snapshot) -> new RoleListing(revision, RoleView.roles(snapshot, configuredAdmin)));
  }

  /** Every zone with its systems and tools, retired ones included, at one revision. */
  public record RulesTree(Revision revision, List<RuleView.Node> zones) {}

  public CompletableFuture<RulesTree> rulesTree() {
    return read((revision, snapshot) -> new RulesTree(revision, RuleView.tree(snapshot)));
  }

  /** A zone's, system's or tool's launch rules, at one revision. */
  public record ScopeRules(Revision revision, RuleView.Details details) {}

  /**
   * Empty if there's no zone, system or tool with that ID.
   *
   * @param scopeId as {@link com.terminalia.tool.ToolPath} makes them
   */
  public CompletableFuture<Optional<ScopeRules>> rules(String scopeId) {
    return read(
        (revision, snapshot) ->
            RuleView.of(snapshot, scopeId, configuredAdmin).map(details -> new ScopeRules(revision, details)));
  }

  /** Empty if there's nobody with that id. */
  public CompletableFuture<Optional<Details>> person(String userId) {
    return read(
            (revision, snapshot) ->
                EffectiveAccess.of(snapshot, userId, configuredAdmin).map(access -> new Details(revision, access, null)))
        .thenCompose(
            found ->
                found.isEmpty()
                    ? CompletableFuture.completedFuture(found)
                    : database
                        .read(db -> lastChange(db, userId))
                        .thenApply(last -> found.map(d -> new Details(d.revision(), d.access(), last))));
  }

  /** It may be newer than the rest, which is only a reason to look again. */
  private static Future<@Nullable LastChange> lastChange(SqlClient db, String userId) {
    return db.preparedQuery(
            "SELECT r.revision, r.revision_id, r.source, u.display_name, r.changed_at"
                + " FROM configuration_changes c JOIN configuration_revisions r ON r.revision = c.revision"
                + " LEFT JOIN users u ON u.id = r.user_id"
                + " WHERE c.kind = 'USER' AND c.item_id = ? ORDER BY c.revision DESC LIMIT 1")
        .execute(Tuple.of(userId))
        .map(
            rows -> {
              if (rows.size() == 0) {
                return null;
              }
              Row row = rows.iterator().next();
              return new LastChange(
                  new Revision(row.getLong(0), row.getString(1)), Configuration.Source.valueOf(row.getString(2)),
                  row.getString(3), Database.utc(row.getLocalDateTime(4)).toInstant());
            });
  }

  private <T> CompletableFuture<T> read(BiFunction<Revision, Snapshot, T> what) {
    return read(what, 3);
  }

  private <T> CompletableFuture<T> read(BiFunction<Revision, Snapshot, T> what, int tries) {
    return database
        .transaction(db -> read(db, what))
        .exceptionallyCompose(
            error -> {
              Throwable cause = error instanceof CompletionException ? error.getCause() : error;
              return cause instanceof ChangedException && tries > 1
                  ? read(what, tries - 1)
                  : CompletableFuture.failedFuture(cause);
            });
  }

  /** The revision before and after everything else, as an export reads it: if it's the same, so is what's between. */
  private static <T> Future<T> read(SqlClient db, BiFunction<Revision, Snapshot, T> what) {
    return Configuration.read(db)
        .compose(
            first ->
                Snapshot.read(db)
                    .compose(
                        snapshot ->
                            Configuration.read(db)
                                .compose(
                                    last ->
                                        last.equals(first)
                                            ? Future.succeededFuture(what.apply(first.revision(), snapshot))
                                            : Future.failedFuture(new ChangedException()))));
  }

  /** Changed while it was read, as only on Galera it can be. */
  private static final class ChangedException extends RuntimeException {
    ChangedException() {
      super("The configuration changed while it was read");
    }
  }
}
