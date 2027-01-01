package com.terminalia.db;

import com.terminalia.db.Configuration.Change;
import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Changes the configuration for an admin in the browser, one object at a time, as every Admin page does: against the
 * revision the admin saw, after checking again that they're an admin, with what it does shown first and confirmed where
 * that matters. The configuration, its revision, its history and the audit entry are written together, or nothing is.
 * Once something is saved, a file without a revision is never imported again.
 */
public final class AdminWriter {
  private final Database database;
  private final @Nullable String configuredAdmin;

  /**
   * Writes for admins.
   *
   * @param configuredAdmin the identity the settings name as an admin, if they do
   */
  public AdminWriter(Database database, @Nullable String configuredAdmin) {
    this.database = database;
    this.configuredAdmin = configuredAdmin;
  }

  /** Who saves: their user, and how the audit log names them. */
  public record Caller(String userId, Audit.Actor actor) {}

  /** One change in the browser: of a person, a role, or a scope's launch rules. */
  public interface Edit {
    /**
     * The configuration with this change. Fails with {@link Invalid} if it can't be made, or {@link NotFound} if what it
     * changes isn't there.
     */
    Snapshot apply(Snapshot before);

    /** Writes what's different, which is only this change. */
    Future<Void> write(SqlClient db, Snapshot before, Snapshot after);

    /** For the audit log: what was changed, without values of definitions. */
    String summary(Snapshot before, Snapshot after);

    /** The ID of what this changes, after it: of the user, for instance. */
    String subject(Snapshot after);

    /** Whether it removes a role, which has to be confirmed with what that takes away. */
    default boolean removesRole() {
      return false;
    }

    /** If it removes a role, what that takes away. */
    default RoleView.@Nullable Removal removal(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
      return null;
    }

    /** If it saves a scope's launch rules, the damaged rules it replaces and what an added {@code all: allow} does. */
    default RuleEdit.@Nullable Notice rules(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
      return null;
    }
  }

  /** What has to be confirmed before a change is saved. */
  public enum Confirmation {
    /** Someone becomes an admin. */
    ADMIN,
    /** Someone is disabled, which ends their terminals. */
    DISABLE,
    /** Someone may replay or download others' recordings they couldn't before. */
    RECORDINGS,
    /** A role is removed, with its memberships and all its settings. */
    REMOVAL,
    /** A scope's damaged launch rules are replaced or removed, as the save says. */
    DAMAGED
  }

  /**
   * What the person saving has confirmed, for the change they saved at its revision.
   *
   * @param recordings how many newly visible recordings: if there are more by the time it's saved, it's asked again
   */
  public record Confirmed(boolean admin, boolean disable, int recordings, boolean removal, boolean damaged) {
    public static final Confirmed NOTHING = new Confirmed(false, false, 0, false, false);

    public Confirmed(boolean admin, boolean disable, int recordings) {
      this(admin, disable, recordings, false, false);
    }

    public Confirmed(boolean admin, boolean disable, int recordings, boolean removal) {
      this(admin, disable, recordings, removal, false);
    }
  }

  /**
   * What a change does that matters before it's saved.
   *
   * @param newAdmins identities of those who become admins
   * @param lostAdmins identities of those who are no longer admins
   * @param ownAdminLost whether the one saving is among those
   * @param disabled identities of those who may no longer sign in
   * @param runningTerminals of those, which will end
   * @param exposure others' recordings that someone may replay or download, and couldn't before, up to {@link
   *     TerminalStore#COUNTED}
   * @param gainedManage identities of those who may manage all terminals, and couldn't before: shown, not confirmed
   * @param lostManage of those who no longer may
   * @param you the identity of the one saving, as these lists have it
   * @param removal what removing a role takes away, if the change does
   * @param launches who may launch a tool they couldn't before, or the other way round: shown, not confirmed
   * @param exposedPeople identities of everyone who newly sees one of the {@link #exposure} recordings: all of them, also
   *     when many see the same one, which counts once
   * @param rules for a save of a scope's launch rules, the damaged rules it replaces, and what an added {@code all:
   *     allow} does
   */
  public record Impact(
      List<String> newAdmins, List<String> lostAdmins, boolean ownAdminLost, List<String> disabled, int runningTerminals,
      int exposure, List<String> gainedManage, List<String> lostManage, String you, RoleView.@Nullable Removal removal,
      List<EffectiveAccess.PersonLaunches> launches, List<String> exposedPeople, RuleEdit.@Nullable Notice rules) {
    public Impact(
        List<String> newAdmins, List<String> lostAdmins, boolean ownAdminLost, List<String> disabled,
        int runningTerminals, int exposure, List<String> gainedManage, List<String> lostManage, String you,
        RoleView.@Nullable Removal removal, List<EffectiveAccess.PersonLaunches> launches, List<String> exposedPeople) {
      this(newAdmins, lostAdmins, ownAdminLost, disabled, runningTerminals, exposure, gainedManage, lostManage, you,
          removal, launches, exposedPeople, null);
    }

    public Impact(
        List<String> newAdmins, List<String> lostAdmins, boolean ownAdminLost, List<String> disabled,
        int runningTerminals, int exposure) {
      this(newAdmins, lostAdmins, ownAdminLost, disabled, runningTerminals, exposure, List.of(), List.of(), "", null,
          List.of(), List.of(), null);
    }

    public List<Confirmation> needs() {
      List<Confirmation> needs = new ArrayList<>();
      if (!newAdmins.isEmpty()) {
        needs.add(Confirmation.ADMIN);
      }
      if (!disabled.isEmpty()) {
        needs.add(Confirmation.DISABLE);
      }
      if (exposure > 0) {
        needs.add(Confirmation.RECORDINGS);
      }
      if (removal != null) {
        needs.add(Confirmation.REMOVAL);
      }
      if (replacesDamaged()) {
        needs.add(Confirmation.DAMAGED);
      }
      return needs;
    }

    /** Whether there are more recordings than {@link #exposure}, which aren't counted further. */
    public boolean exposureCapped() {
      return exposure >= TerminalStore.COUNTED;
    }

    boolean isConfirmed(Confirmed confirmed) {
      return (newAdmins.isEmpty() || confirmed.admin())
          && (disabled.isEmpty() || confirmed.disable())
          && confirmed.recordings() >= exposure
          && (removal == null || confirmed.removal())
          && (!replacesDamaged() || confirmed.damaged());
    }

    private boolean replacesDamaged() {
      return rules != null && !rules.damaged().isEmpty();
    }

    static final Impact NONE = new Impact(List.of(), List.of(), false, List.of(), 0, 0);
  }

  /** What a save, or a preview of one, would do against {@code revision}, which is the current one. */
  public record Preview(Revision revision, boolean changed, Impact impact) {}

  /**
   * What a save did.
   *
   * @param revision the new one, or the one it was if nothing changed
   * @param subject the ID of what was changed, as {@link Edit#subject}
   */
  public record Saved(Revision revision, boolean changed, String subject) {}

  /** Why a change isn't saved. Nothing was written. */
  public abstract static sealed class Refused extends RuntimeException
      permits Denied, Conflict, Invalid, NotFound, Taken, RoleTaken, ConfirmationNeeded {
    Refused(String message) {
      super(message, null, false, false);
    }
  }

  /** The caller isn't an admin who may sign in, as the configuration has it now. */
  public static final class Denied extends Refused {
    Denied() {
      super("Only admins may change the configuration");
    }
  }

  /** The configuration has changed since the revision the caller saw. */
  public static final class Conflict extends Refused {
    private final Revision current;

    Conflict(Revision current) {
      super("Something else has changed the configuration since. Review what you are changing, and save again");
      this.current = current;
    }

    public Revision current() {
      return current;
    }
  }

  /** The change isn't valid, or would leave the configuration so. */
  public static final class Invalid extends Refused {
    private final List<String> problems;

    public Invalid(List<String> problems) {
      super(String.join(". ", problems));
      this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
      return problems;
    }
  }

  /** What the change is of isn't there. */
  public static final class NotFound extends Refused {
    public NotFound() {
      super("Not found");
    }
  }

  /** Someone has that certificate identity already, also if they're disabled. */
  public static final class Taken extends Refused {
    private final Revision current;

    Taken(Revision current) {
      super("Someone has this certificate identity already, also if they're disabled");
      this.current = current;
    }

    public Revision current() {
      return current;
    }
  }

  /** There's a role with that id already. */
  public static final class RoleTaken extends Refused {
    private final Revision current;

    RoleTaken(Revision current) {
      super("There's a role with this id already");
      this.current = current;
    }

    public Revision current() {
      return current;
    }
  }

  /** What it does now needs confirming, which it hasn't been, or not for that much. */
  public static final class ConfirmationNeeded extends Refused {
    private final Preview preview;

    ConfirmationNeeded(Preview preview) {
      super("This change needs to be confirmed: review what it does, and save again");
      this.preview = preview;
    }

    public Preview preview() {
      return preview;
    }
  }

  /** Thrown by an {@link Edit} where the identity is taken; the revision is filled in here. */
  static final class TakenIdentity extends RuntimeException {
    TakenIdentity() {
      super(null, null, false, false);
    }
  }

  /** As {@link TakenIdentity}, for the id of a role. */
  static final class TakenRole extends RuntimeException {
    TakenRole() {
      super(null, null, false, false);
    }
  }

  /**
   * What it would do, against {@code expected}. Writes nothing. The revision is read again after the rest, as {@link
   * People} does: on another Galera node it may have changed in between.
   */
  public CompletableFuture<Preview> preview(Caller caller, Revision expected, Edit edit) {
    return database
        .transaction(
            db ->
                Configuration.read(db)
                    .compose(
                        current ->
                            Snapshot.read(db)
                                .compose(before -> planned(db, caller, expected, edit, current, before))
                                .compose(
                                    planned ->
                                        Configuration.read(db)
                                            .compose(
                                                last ->
                                                    last.equals(current)
                                                        ? Future.succeededFuture(planned.preview())
                                                        : Future.failedFuture(new Conflict(last.revision()))))))
        .exceptionallyCompose(AdminWriter::unwrapped);
  }

  /** So that callers see what was refused, not how it was carried. */
  private static <T> CompletableFuture<T> unwrapped(Throwable error) {
    return CompletableFuture.failedFuture(
        error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
  }

  /**
   * Saves it, if it's still against the current revision and confirmed as needed. Checked again on each retry of the
   * transaction, with what the caller gave.
   */
  public CompletableFuture<Saved> save(Caller caller, Revision expected, Edit edit, Confirmed confirmed) {
    return database
        .transaction(
        db ->
            Configuration.lock(db)
                .compose(
                    current ->
                        Snapshot.read(db).compose(before -> planned(db, caller, expected, edit, current, before)))
                .compose(
                    planned -> {
                      if (!planned.preview().changed()) {
                        return Future.succeededFuture(
                            new Saved(planned.current().revision(), false, edit.subject(planned.after())));
                      }
                      if (!planned.preview().impact().isConfirmed(confirmed)) {
                        return Future.failedFuture(new ConfirmationNeeded(planned.preview()));
                      }
                      return edit.write(db, planned.before(), planned.after())
                          .compose(
                              x ->
                                  Configuration.commit(
                                      db, planned.current(), Configuration.Source.ADMIN, caller.userId(),
                                      planned.changes()))
                          .compose(
                              revision ->
                                  Audit.insert(
                                          db,
                                          new Audit.Event(
                                              Audit.Type.CONFIGURE, Audit.Outcome.ALLOWED, caller.actor(), null, null,
                                              edit.summary(planned.before(), planned.after()) + ". Revision "
                                                  + revision.number()))
                                      .map(new Saved(revision, true, edit.subject(planned.after()))));
                    }))
        .exceptionallyCompose(AdminWriter::unwrapped);
  }

  private record Planned(State current, Snapshot before, Snapshot after, List<Change> changes, Preview preview) {}

  /** In this order: whether they're an admin, whether it's against this revision, whether it can be made. */
  private Future<Planned> planned(
      SqlClient db, Caller caller, Revision expected, Edit edit, State current, Snapshot before) {
    if (!isAdmin(before, caller.userId())) {
      return Future.failedFuture(new Denied());
    }
    if (!current.revision().equals(expected)) {
      return Future.failedFuture(new Conflict(current.revision()));
    }
    Snapshot after;
    try {
      after = edit.apply(before);
    } catch (TakenIdentity e) {
      return Future.failedFuture(new Taken(current.revision()));
    } catch (TakenRole e) {
      return Future.failedFuture(new RoleTaken(current.revision()));
    }
    List<Change> changes = Configuration.changes(before.items(), after.items());
    if (changes.isEmpty()) {
      return Future.succeededFuture(
          new Planned(current, before, after, changes, new Preview(current.revision(), false, Impact.NONE)));
    }
    List<String> problems = problems(before, after, configuredAdmin);
    if (!problems.isEmpty()) {
      return Future.failedFuture(new Invalid(problems));
    }
    List<EffectiveAccess.Person> was = EffectiveAccess.people(before, configuredAdmin);
    List<EffectiveAccess.Person> is = EffectiveAccess.people(after, configuredAdmin);
    Set<String> adminsBefore = admins(was);
    Set<String> adminsAfter = admins(is);
    String own =
        was.stream()
            .filter(p -> p.id().equals(caller.userId()))
            .map(EffectiveAccess.Person::certIdentity)
            .findFirst()
            .orElse("");
    Set<String> signedIn =
        was.stream()
            .filter(EffectiveAccess.Person::signsIn)
            .map(EffectiveAccess.Person::id)
            .collect(Collectors.toSet());
    List<EffectiveAccess.Person> disabled =
        is.stream().filter(p -> !p.signsIn() && signedIn.contains(p.id())).toList();
    List<String> lost = without(adminsBefore, adminsAfter);
    Set<String> manageBefore = managers(was);
    Set<String> manageAfter = managers(is);
    RoleView.Removal removal = edit.removal(before, after, configuredAdmin);
    return TerminalStore.running(
                  db, disabled.stream().map(EffectiveAccess.Person::id).collect(Collectors.toSet()))
              .compose(
                  running ->
                      TerminalStore.exposed(db, Exposure.groups(before, after, configuredAdmin))
                          .map(
                              exposed ->
                                  new Planned(
                                      current, before, after, changes,
                                      new Preview(
                                          current.revision(), true,
                                          new Impact(
                                              without(adminsAfter, adminsBefore), lost, lost.contains(own),
                                              disabled.stream().map(EffectiveAccess.Person::certIdentity).sorted().toList(),
                                              running, exposed.recordings(), without(manageAfter, manageBefore),
                                              without(manageBefore, manageAfter), own, removal,
                                              EffectiveAccess.changes(before, after, configuredAdmin),
                                              exposed.identities(after), edit.rules(before, after, configuredAdmin))))));
  }

  /** As the gateway has it: may sign in, and is an admin. */
  private boolean isAdmin(Snapshot snapshot, String userId) {
    return EffectiveAccess.people(snapshot, configuredAdmin).stream()
        .anyMatch(p -> p.id().equals(userId) && p.signsIn() && p.admin());
  }

  static Set<String> admins(List<EffectiveAccess.Person> people) {
    return people.stream()
        .filter(p -> p.signsIn() && p.admin())
        .map(EffectiveAccess.Person::certIdentity)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /** Those who may sign in, and manage all terminals. */
  private static Set<String> managers(List<EffectiveAccess.Person> people) {
    return people.stream()
        .filter(p -> p.signsIn() && p.manageTerminals())
        .map(EffectiveAccess.Person::certIdentity)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static List<String> without(Set<String> these, Set<String> those) {
    return these.stream().filter(id -> !those.contains(id)).toList();
  }

  /** What no change in the browser may do, whatever it's of. */
  static List<String> problems(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    List<String> problems = new ArrayList<>();
    if (configuredAdmin != null) {
      Snapshot.User was = before.users().get(configuredAdmin);
      Snapshot.User is = after.users().get(configuredAdmin);
      // As the import has it: only if it's so already
      if (is != null && is.enabled() == 0 && (was == null || was.enabled() != 0)) {
        problems.add(
            "user " + configuredAdmin + " can't be disabled here, as the settings name them as an admin"
                + " (terminalia.identity.admin). Change that first");
      }
    }
    if (admins(EffectiveAccess.people(after, configuredAdmin)).isEmpty()) {
      problems.add(
          "nobody could administer Terminalia then: someone has to stay an admin who may sign in, unless the settings"
              + " name an admin whose user is there");
    }
    return problems;
  }
}
