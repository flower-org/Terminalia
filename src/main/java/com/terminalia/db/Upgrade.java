package com.terminalia.db;

import static com.terminalia.db.SchemaFacts.column;
import static com.terminalia.db.SchemaFacts.foreignKey;
import static com.terminalia.db.SchemaFacts.index;
import static com.terminalia.db.SchemaFacts.table;

import com.terminalia.db.SchemaFacts.Fact;
import com.terminalia.db.SchemaFacts.State;
import com.terminalia.db.SchemaFacts.Step;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.io.PrintStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Brings a database of version 8 to version 9, offline: launch settings of roles become launch rules and variants. See
 * docs/PLAN-4.8a.md#the-upgrade. Each stage can be interrupted and run again; before the data stage, it can be rolled
 * back to a plain version 8.
 *
 * <p>Stages: P preflight (writes nothing), B set-up, M mark (version -9), L lockout, S schema, D data, V validate, C
 * clean up, F finish (version 9). Each schema change is checked against information_schema first, and run only if the
 * tables are as before it.
 */
public final class Upgrade {
  static final int FROM = Database.SCHEMA_VERSION - 1;
  static final int TO = Database.SCHEMA_VERSION;

  /** Of the gateway, which the upgrade takes while it runs. */
  private static final String LEASE = "gateway";

  private static final String SCHEMA_UPGRADE =
      "CREATE TABLE IF NOT EXISTS schema_upgrade ("
          + " id INT NOT NULL PRIMARY KEY,"
          + " target INT NOT NULL,"
          + " stage VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
          + " preflight_revision BIGINT NOT NULL,"
          + " revision BIGINT NULL,"
          + " started_at DATETIME(3) NOT NULL,"
          + " updated_at DATETIME(3) NOT NULL,"
          + " finished_at DATETIME(3) NULL"
          + ") ENGINE = InnoDB";

  /** Recorded in schema_upgrade.stage. Lockout and schema go by what information_schema says. */
  enum Stage {
    MARKED,
    DATA,
    VALIDATED,
    FINISHED
  }

  private static final String ASCII = "ascii";
  private static final String BIN = "ascii_bin";

  static final Step CLAIMS =
      new Step(
          "L1 rename gateway_claims to gateway_leases", "RENAME TABLE gateway_claims TO gateway_leases",
          List.of(table("gateway_claims")), List.of(table("gateway_leases")));
  static final Step LAUNCH =
      new Step(
          "L2 rename role_permissions.launch to launch_v8",
          "ALTER TABLE role_permissions RENAME COLUMN launch TO launch_v8",
          List.of(column("role_permissions", "launch", "varchar(8)", ASCII, BIN, true, null)),
          List.of(column("role_permissions", "launch_v8", "varchar(8)", ASCII, BIN, true, null)));
  static final Step LIMITS =
      new Step(
          "L3 rename role_permissions.limits to limits_v8",
          "ALTER TABLE role_permissions RENAME COLUMN limits TO limits_v8",
          List.of(column("role_permissions", "limits", "text", "utf8mb4", SchemaFacts.ANY, true, null)),
          List.of(column("role_permissions", "limits_v8", "text", "utf8mb4", SchemaFacts.ANY, true, null)));
  static final Step SCOPES =
      new Step(
          "S1 add the launch columns of scopes",
          "ALTER TABLE scopes"
              + " ADD COLUMN launch_all VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NULL,"
              + " ADD COLUMN roles_replace BOOLEAN NOT NULL DEFAULT 0,"
              + " ADD COLUMN users_replace BOOLEAN NOT NULL DEFAULT 0",
          List.of(),
          List.of(
              column("scopes", "launch_all", "varchar(8)", ASCII, BIN, true, null),
              column("scopes", "roles_replace", "tinyint(1)", null, null, false, "0"),
              column("scopes", "users_replace", "tinyint(1)", null, null, false, "0")));
  static final Step ROLE_RULES =
      new Step(
          "S2 create launch_role_rules",
          "CREATE TABLE launch_role_rules ("
              + " scope_id VARCHAR(136) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " role_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " decision VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " PRIMARY KEY (scope_id, role_id),"
              + " KEY idx_role (role_id),"
              + " FOREIGN KEY (scope_id) REFERENCES scopes (id),"
              + " FOREIGN KEY (role_id) REFERENCES roles (id)"
              + ") ENGINE = InnoDB",
          List.of(),
          rules("launch_role_rules", "role_id", "varchar(64)", "idx_role", "roles"));
  static final Step USER_RULES =
      new Step(
          "S3 create launch_user_rules",
          "CREATE TABLE launch_user_rules ("
              + " scope_id VARCHAR(136) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " user_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " decision VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
              + " PRIMARY KEY (scope_id, user_id),"
              + " KEY idx_user (user_id),"
              + " FOREIGN KEY (scope_id) REFERENCES scopes (id),"
              + " FOREIGN KEY (user_id) REFERENCES users (id)"
              + ") ENGINE = InnoDB",
          List.of(),
          rules("launch_user_rules", "user_id", "varchar(36)", "idx_user", "users"));
  static final Step VARIANTS =
      new Step(
          "S4 add the variant columns of tools",
          "ALTER TABLE tools"
              + " ADD COLUMN variant_of VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,"
              + " ADD COLUMN variant_role VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,"
              + " ADD UNIQUE KEY uk_variant (variant_of, variant_role),"
              + " ADD FOREIGN KEY (variant_of) REFERENCES tools (id)",
          List.of(),
          List.of(
              column("tools", "variant_of", "varchar(64)", ASCII, BIN, true, null),
              column("tools", "variant_role", "varchar(64)", ASCII, BIN, true, null),
              index("tools", "uk_variant", true, "variant_of", "variant_role"),
              foreignKey("tools", List.of("variant_of"), "tools", List.of("id"))));
  static final Step DROP_LAUNCH =
      new Step(
          "C1 drop role_permissions.launch_v8", "ALTER TABLE role_permissions DROP COLUMN launch_v8",
          LAUNCH.after(), List.of());
  static final Step DROP_LIMITS =
      new Step(
          "C2 drop role_permissions.limits_v8", "ALTER TABLE role_permissions DROP COLUMN limits_v8",
          LIMITS.after(), List.of());

  static final List<Step> LOCKOUT = List.of(LAUNCH, LIMITS);
  static final List<Step> SCHEMA = List.of(SCOPES, ROLE_RULES, USER_RULES, VARIANTS);
  static final List<Step> CLEANUP = List.of(DROP_LAUNCH, DROP_LIMITS);

  private static List<Fact> rules(String table, String target, String type, String index, String targets) {
    return List.of(
        table(table),
        column(table, "scope_id", "varchar(136)", ASCII, BIN, false, null),
        column(table, target, type, ASCII, BIN, false, null),
        column(table, "decision", "varchar(8)", ASCII, BIN, false, null),
        index(table, "PRIMARY", true, "scope_id", target),
        index(table, index, false, target),
        foreignKey(table, List.of("scope_id"), "scopes", List.of("id")),
        foreignKey(table, List.of(target), targets, List.of("id")));
  }

  /** Stops the upgrade with what to do. What was done until then stays, and a rerun continues. */
  public static final class StoppedException extends RuntimeException {
    StoppedException(String message) {
      super(message);
    }
  }

  /** What's recorded in schema_upgrade. */
  record Progress(Stage stage, long preflightRevision, @Nullable Long revision) {}

  private final Database database;
  private final PrintStream out;
  private final GatewayClaim.Times times;
  private final AtomicBoolean lost = new AtomicBoolean();
  /**
   * Told where it is, for tests that stop it there, or make two of them overlap: "eligible", "owned", "unmarked"
   * (roll-back), the name of each step it ran, and those below. Nothing is told otherwise: it does nothing then.
   */
  private final Consumer<String> checkpoint;

  /** Once schema_upgrade is there, before the tables are marked. */
  static final String SET_UP = "B";
  /** In the transactions of the mark, the data and the finish, before each commits: stopped there, none of it is. */
  static final String MARKING = "M uncommitted";
  static final String WRITING = "D uncommitted";
  static final String FINISHING = "F uncommitted";
  /** Once the data is written, and committed. */
  static final String WRITTEN = "D";
  /** Once the validation is recorded, before the columns of version 8 are dropped. */
  static final String VALIDATED = "V";
  /** Once the tables are of version 9, and the lease given back. */
  static final String FINISHED = "F";
  /** In a roll-back, once schema_upgrade is dropped, before the claims table is renamed back. */
  static final String DROPPED = "schema_upgrade dropped";
  private @Nullable GatewayClaim lease;

  public Upgrade(Database database, PrintStream out) {
    this(database, out, GatewayClaim.Times.DEFAULT, point -> {});
  }

  Upgrade(Database database, PrintStream out, GatewayClaim.Times times, Consumer<String> checkpoint) {
    this.database = database;
    this.out = out;
    this.times = times;
    this.checkpoint = checkpoint;
  }

  /** What README says, and {@code upgrade --preview} prints. */
  static final String PROCEDURE =
      """
      Before the upgrade:
        1. Stop every gateway, and turn off automatic restarts, for example with systemctl disable --now.
        2. Stop any scheduled imports.
        3. Take an export and a database backup.
        4. Install the new JAR.
        5. Run upgrade --preview, then upgrade, with an account that can create, alter and drop tables in the database.
        6. Grant the gateway's account its privileges on the renamed table, start the new gateway, and turn restarts back on.
      """;

  // ---------------------------------------------------------------------------------------------------------- P

  /** Only preflight: writes nothing. */
  public void preview() {
    out.print(PROCEDURE);
    preflight();
  }

  /** What preflight found: the version, and the migration if the data stage is still to come. */
  private record Preflight(int version, @Nullable Progress progress, long revision) {}

  private Preflight preflight() {
    String server = join(database.read(db -> one(db, "SELECT VERSION()").map(row -> row.getString(0))));
    String unsupported = unsupported(server);
    if (unsupported != null) {
      throw new StoppedException(unsupported);
    }
    Set<String> tables = tables();
    if (!tables.contains("schema_version")) {
      throw new StoppedException("There's no schema_version: this isn't a Terminalia database");
    }
    int version = join(database.read(db -> one(db, "SELECT version FROM schema_version").map(row -> row.getInteger(0))));
    if (version == TO) {
      throw new StoppedException("The tables are of version " + TO + " already. There's nothing to upgrade");
    }
    if (version != FROM && version != Database.UPGRADING) {
      throw new StoppedException(
          "The tables are of version " + version + ". This upgrades version " + FROM + " to " + TO + " only");
    }
    Progress progress = version == Database.UPGRADING ? progress() : null;
    if (version == FROM) {
      if (!tables.contains("gateway_claims")) {
        throw new StoppedException(
            "There's no gateway_claims: a roll-back hasn't finished, or is under way. Run upgrade --roll-back");
      }
      requireNoLiveClaim("gateway_claims");
      privileges();
    }
    if (progress != null && progress.stage() != Stage.MARKED) {
      out.println("Resuming an upgrade that has written its data (stage " + progress.stage() + ")");
      return new Preflight(version, progress, progress.preflightRevision());
    }
    // Each column on its own: the lockout may have been interrupted between the two renamings
    Snapshot.Layout layout =
        Snapshot.Layout.v8(hasColumn("role_permissions", "launch_v8"), hasColumn("role_permissions", "limits_v8"));
    long[] revision = new long[1];
    join(database.transaction(db -> Configuration.share(db).compose(state -> {
          revision[0] = state.revision().number();
          return Snapshot.read(db, layout);
        }).map(before -> {
          LaunchMigration.Result result = LaunchMigration.migrate(before, Set.of());
          report(before, result, revision[0]);
          return result;
        })));
    if (progress != null) {
      out.println("Resuming an upgrade that has marked the tables (version " + Database.UPGRADING + ")");
    }
    return new Preflight(version, progress, revision[0]);
  }

  /** Null if the server can be upgraded in place: its schema changes have to be atomic. */
  static @Nullable String unsupported(String version) {
    Matcher matcher = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)").matcher(version);
    if (!matcher.find()) {
      return "The server's version can't be told from " + version;
    }
    int major = Integer.parseInt(matcher.group(1));
    int minor = Integer.parseInt(matcher.group(2));
    int patch = Integer.parseInt(matcher.group(3));
    if (version.contains("MariaDB")) {
      boolean atomic = major > 10 || (major == 10 && (minor > 6 || (minor == 6 && patch >= 1)));
      return atomic ? null
          : "MariaDB " + major + "." + minor + "." + patch + " doesn't change tables atomically, which the upgrade"
              + " relies on: it needs MariaDB 10.6.1 or later, or MySQL 8. Upgrade the server first, or import an"
              + " export into a new database of this version";
    }
    return major >= 8 ? null
        : "MySQL " + major + "." + minor + " doesn't change tables atomically, which the upgrade relies on: it needs"
            + " MySQL 8, or MariaDB 10.6.1 or later";
  }

  private void report(Snapshot before, LaunchMigration.Result result, long revision) {
    List<String> differences = LaunchMigration.differences(before, result);
    out.println("At revision " + revision + ", the launch settings become:");
    out.println("  launch rules on " + result.migrated().launch().size() + " zones, systems and tools");
    out.println("  " + result.variants().size() + " variants for limited grants"
        + (result.variants().isEmpty() ? "" : ": " + String.join(", ",
            result.variants().stream().map(made -> made.id() + " (of " + made.base() + ", for " + made.role() + ")")
                .toList())));
    result.notes().forEach(note -> out.println("  " + note));
    if (!differences.isEmpty()) {
      differences.forEach(difference -> out.println("  DIFFERENCE: " + difference));
      throw new StoppedException(
          "The launch rules wouldn't let everyone launch exactly what they may now. Nothing was changed");
    }
    out.println("Everyone may launch what they may now, and nothing else.");
  }

  /** MySQL doesn't carry privileges on a table over its renaming. Only those this account can see. */
  private void privileges() {
    List<String> grants =
        join(database.read(db -> db.query(
                "SELECT grantee, GROUP_CONCAT(privilege_type ORDER BY privilege_type SEPARATOR ', ')"
                    + " FROM information_schema.table_privileges WHERE table_schema = DATABASE()"
                    + " AND table_name = 'gateway_claims' GROUP BY grantee")
            .execute()
            .map(rows -> {
              List<String> found = new ArrayList<>();
              rows.forEach(row -> found.add("GRANT " + row.getString(1) + " ON gateway_leases TO " + row.getString(0)));
              return found;
            })));
    out.println("gateway_claims becomes gateway_leases. Privileges granted on the table itself don't follow it on MySQL:");
    if (grants.isEmpty()) {
      out.println("  none that this account can see. If the gateway's account has some on gateway_claims, grant the"
          + " same on gateway_leases after the upgrade");
    } else {
      grants.forEach(grant -> out.println("  after the upgrade: " + grant + ";"));
    }
  }

  private void requireNoLiveClaim(String table) {
    List<String> live =
        join(database.read(db -> db.preparedQuery(
                "SELECT name, host FROM " + table + " WHERE renewed_at >= UTC_TIMESTAMP(3) - INTERVAL ? SECOND")
            .execute(Tuple.of(times.expiry().toSeconds()))
            .map(rows -> {
              List<String> found = new ArrayList<>();
              rows.forEach(row -> found.add(row.getString(1)));
              return found;
            })));
    if (!live.isEmpty()) {
      throw new StoppedException(
          "A gateway is running, on " + String.join(", ", live) + ", or stopped less than "
              + times.expiry().toSeconds() + " s ago. Stop every gateway first. Nothing was changed");
    }
  }

  // ---------------------------------------------------------------------------------------------------------- run

  /** The whole upgrade, or what's left of it. */
  public void run() {
    Preflight preflight = preflight();
    try {
      if (preflight.version() == FROM) {
        // B
        join(database.unretried(db -> db.query(SCHEMA_UPGRADE).execute().mapEmpty()));
        checkpoint.accept(SET_UP);
        // M
        mark(preflight.revision());
        out.println("M: the tables are marked as being upgraded (version " + Database.UPGRADING + ")");
      }
      checkpoint.accept("eligible");
      // What preflight found may be out of date by now: only what the tables say with the lease counts
      Owned owned = own();
      Progress at = owned.progress();
      if (at == null) {
        // Put back only for version 8. At version 9 another upgrade finished with this renaming, and the gateways of
        // version 9 need the table as it is now
        if (owned.version() == FROM && owned.renamed()) {
          undo(CLAIMS, UNDO_CLAIMS);
        }
        throw new StoppedException(
            "The tables are of version " + owned.version() + " now: something else changed them while this upgrade"
                + " waited. Nothing was changed. Run upgrade --preview to see where they are");
      }
      if (at.stage() == Stage.MARKED) {
        steps(LOCKOUT);
        out.println("L: gateways and imports of version " + FROM + " are kept out");
        steps(SCHEMA);
        out.println("S: the tables of version " + TO + " are there");
        data(at.preflightRevision());
        at = progress();
      }
      if (at.stage() == Stage.DATA) {
        validate();
        at = progress();
      }
      if (at.stage() == Stage.VALIDATED) {
        cleanUp();
        finish();
      }
      out.println("The tables are of version " + TO + ". Start the gateway.");
    } finally {
      GatewayClaim held = lease;
      if (held != null) {
        held.close();
      }
    }
  }

  private void mark(long revision) {
    join(database.transaction(db -> Configuration.lockForUpgrade(db)
        .compose(state -> one(db, "SELECT version FROM schema_version FOR UPDATE"))
        .compose(row -> {
          if (row.getInteger(0) != FROM) {
            throw new StoppedException("The tables are of version " + row.getInteger(0) + " now. Nothing was changed");
          }
          return db.preparedQuery(
                  "SELECT host FROM gateway_claims WHERE renewed_at >= UTC_TIMESTAMP(3) - INTERVAL ? SECOND FOR UPDATE")
              .execute(Tuple.of(times.expiry().toSeconds()));
        })
        .compose(rows -> {
          if (rows.size() > 0) {
            throw new StoppedException("A gateway has started. Stop every gateway first. Nothing was changed");
          }
          return db.preparedQuery(
                  "INSERT INTO schema_upgrade (id, target, stage, preflight_revision, revision, started_at, updated_at)"
                      + " VALUES (1, ?, ?, ?, NULL, ?, ?)")
              .execute(Tuple.of(TO, Stage.MARKED.name(), revision, now(), now()));
        })
        .compose(x -> db.preparedQuery("UPDATE schema_version SET version = ?").execute(Tuple.of(Database.UPGRADING)))
        .map(x -> {
          checkpoint.accept(MARKING);
          return x;
        })
        .mapEmpty()));
  }

  private static final String UNDO_CLAIMS = "RENAME TABLE gateway_leases TO gateway_claims";

  /** What the tables said once this had the lease, and whether this renamed the claims table to get it. */
  private record Owned(int version, @Nullable Progress progress, boolean renamed) {}

  /**
   * Takes over: from here on, nobody else changes the tables. Another upgrade or roll-back may have looked at them at the
   * same time, and changed them since this one did, so what this does next goes by what they say once it has the lease,
   * never by what it found before.
   *
   * <p>Before the lockout's first step there's no lease to take: this takes that step, renaming the claims table. That's
   * what keeps gateways of version 8 out, and the upgrade's mark as well, which locks the old claims. Roll-back renames
   * it back last of all.
   *
   * @return with no progress if the tables aren't marked as being upgraded any more; the lease is given back then
   */
  private Owned own() {
    boolean renamed = false;
    switch (state(CLAIMS)) {
      case BEFORE -> {
        try {
          requireNoLiveClaim("gateway_claims");
        } catch (CompletionException e) {
          // Renamed meanwhile, by another upgrade or roll-back
          if (!isMissingTable(e) || state(CLAIMS) != State.AFTER) {
            throw e;
          }
        }
        renamed = state(CLAIMS) == State.BEFORE && runUnlessDone(CLAIMS);
        // A gateway that started as the table was renamed. Not another upgrade or roll-back, which may have taken the
        // lease since: that's for the lease to sort out
        if (renamed && hasSlippedClaim()) {
          undo(CLAIMS, UNDO_CLAIMS);
          throw new StoppedException(
              "A gateway started just as the claims table was renamed. It was put back: stop every gateway, and run"
                  + " this again");
        }
      }
      case AFTER -> {}
      case NEITHER -> throw new StoppedException(CLAIMS.difference(facts(CLAIMS)));
    }
    takeLease();
    checkpoint.accept("owned");
    boolean claimsRenamed = renamed;
    Owned owned =
        join(database.transaction(db -> Configuration.lockForUpgrade(db)
            .compose(x -> one(db, "SELECT version FROM schema_version FOR UPDATE"))
            .compose(row -> {
              int version = row.getInteger(0);
              return version == Database.UPGRADING
                  ? progress(db).map(progress -> new Owned(version, progress, claimsRenamed))
                  : Future.succeededFuture(new Owned(version, null, claimsRenamed));
            })));
    if (owned.progress() == null) {
      giveBack();
    }
    return owned;
  }

  private void giveBack() {
    GatewayClaim held = lease;
    if (held == null) {
      return;
    }
    try {
      join(database.transaction(held::giveBack));
    } catch (CompletionException e) {
      if (!isMissingTable(e) || !rolledBack()) {
        throw e;
      }
      // It isn't renewed any more: that stopped before it was given back
      out.println("  The lease went with the claims table, which a roll-back renamed back meanwhile. It expires in "
          + times.expiry().toSeconds() + " s: a gateway of version " + FROM + " waits for that");
    }
    lease = null;
  }

  /** A table that isn't there, on either server. */
  private static boolean isMissingTable(Throwable error) {
    Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    return cause instanceof MySQLException mysql && mysql.getErrorCode() == ER_NO_SUCH_TABLE;
  }

  private static final int ER_NO_SUCH_TABLE = 1146;

  /** What a roll-back that finished leaves: version 8, with the claims table renamed back. */
  private boolean rolledBack() {
    Set<String> tables = tables();
    return tables.contains("gateway_claims") && !tables.contains("gateway_leases") && version() == FROM;
  }

  private static StoppedException rolledBackMeanwhile() {
    return new StoppedException(
        "A roll-back finished meanwhile: the tables are of version " + FROM + ", with the claims table renamed back."
            + " Nothing more was changed. Run upgrade --preview to see where they are");
  }

  /** A gateway's live claim in the renamed table: not the lease of an upgrade, or of a roll-back. */
  private boolean hasSlippedClaim() {
    try {
      return join(database.read(db -> db.preparedQuery(
              "SELECT 1 FROM gateway_leases WHERE renewed_at >= UTC_TIMESTAMP(3) - INTERVAL ? SECOND"
                  + " AND host NOT LIKE CONCAT(?, '%')")
          .execute(Tuple.of(times.expiry().toSeconds(), GatewayClaim.UPGRADE))
          .map(rows -> rows.size() > 0)));
    } catch (CompletionException e) {
      if (isMissingTable(e) && rolledBack()) {
        throw rolledBackMeanwhile();
      }
      throw e;
    }
  }

  /** Waits for the lease of an upgrade that was interrupted, as a gateway does: until it expires. */
  private void takeLease() {
    GatewayClaim claim =
        new GatewayClaim(database, LEASE, times, () -> lost.set(true), /* checksVersion= */ false);
    try {
      claim.take();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new StoppedException("Interrupted while waiting for the lease");
    } catch (IllegalStateException e) {
      throw new StoppedException("Something else holds the lease: another upgrade, or a gateway. " + e.getMessage());
    } catch (CompletionException e) {
      // As a roll-back that finished renames the table back
      if (isMissingTable(e) && rolledBack()) {
        throw rolledBackMeanwhile();
      }
      throw e;
    }
    lease = claim;
  }

  /**
   * M undone, giving the lease back with it: whoever takes it next finds version 8. Only while there's no data written,
   * which the lease kept anybody else from writing.
   */
  private void unmark() {
    GatewayClaim held = java.util.Objects.requireNonNull(lease);
    checkLease();
    join(database.transaction(db -> Configuration.lockForUpgrade(db)
        .compose(x -> db.preparedQuery("UPDATE schema_version SET version = ? WHERE version = ?")
            .execute(Tuple.of(FROM, Database.UPGRADING)))
        .compose(rows -> {
          if (rows.rowCount() != 1) {
            throw new StoppedException("The tables aren't marked as being upgraded any more");
          }
          return db.query("DELETE FROM schema_upgrade WHERE revision IS NULL").execute();
        })
        .compose(rows -> {
          if (rows.rowCount() != 1) {
            throw new StoppedException("The upgrade has written its data meanwhile. Nothing more was rolled back");
          }
          return held.giveBack(db);
        })));
    lease = null;
  }

  // ---------------------------------------------------------------------------------------------------------- D

  private void data(long preflightRevision) {
    String done =
        join(database.transaction(db -> Configuration.lockForUpgrade(db).compose(state -> one(db,
                "SELECT version FROM schema_version FOR UPDATE").compose(row -> {
          if (row.getInteger(0) != Database.UPGRADING) {
            throw new StoppedException("The tables aren't marked as being upgraded any more. Nothing was written");
          }
          return progress(db);
        }).compose(at -> {
          if (at.revision() != null) {
            return Future.succeededFuture("D: the data was written already, as revision " + at.revision());
          }
          return Snapshot.read(db, Snapshot.Layout.V8_RENAMED).compose(before -> {
            if (state.revision().number() != preflightRevision) {
              out.println("The configuration changed after preflight, at revision " + preflightRevision
                  + ". From revision " + state.revision().number() + ":");
            }
            // From scratch: never what preflight found
            LaunchMigration.Result migration = LaunchMigration.migrate(before, Set.of());
            if (state.revision().number() != preflightRevision) {
              report(before, migration, state.revision().number());
            }
            List<String> differences = LaunchMigration.differences(before, migration);
            if (!differences.isEmpty()) {
              throw new StoppedException(
                  "The launch rules wouldn't let everyone launch exactly what they may now: "
                      + String.join("; ", differences) + ". Nothing of the data was written: run upgrade --roll-back");
            }
            Snapshot after = migration.migrated();
            List<Configuration.Change> changes = Configuration.changes(before.items(), after.items());
            return SnapshotWrite.write(db, before, after, SnapshotWrite.Permissions.KEPT)
                .compose(x -> changes.isEmpty()
                    ? Future.succeededFuture(state.revision())
                    : Configuration.commit(db, state, Configuration.Source.UPGRADE, null, changes))
                .compose(revision -> Audit.insert(
                        db,
                        new Audit.Event(
                            Audit.Type.UPGRADE, Audit.Outcome.ALLOWED, Audit.Actor.GATEWAY, null, null,
                            "Upgraded the tables to version " + TO + ": launch rules on " + after.launch().size()
                                + " zones, systems and tools, " + migration.variants().size() + " variants"))
                    .compose(x -> db.preparedQuery(
                            "UPDATE schema_upgrade SET stage = ?, revision = ?, updated_at = ? WHERE id = 1")
                        .execute(Tuple.of(Stage.DATA.name(), revision.number(), now())))
                    .map(x -> {
                      checkpoint.accept(WRITING);
                      return "D: the launch rules and variants are written, as revision " + revision.number();
                    }));
          });
        }))));
    out.println(done);
    checkpoint.accept(WRITTEN);
  }

  // ---------------------------------------------------------------------------------------------------------- V

  /** Against the launch settings of version 8, which are still there. */
  private void validate() {
    checkLease();
    List<String> differences =
        join(database.transaction(db -> Configuration.lockForUpgrade(db)
            .compose(x -> Snapshot.read(db, Snapshot.Layout.V8_RENAMED))
            .compose(v8 -> Snapshot.read(db, Snapshot.Layout.V9_UPGRADING)
                .map(after -> validation(v8.permissions(), after)))));
    if (!differences.isEmpty()) {
      throw new StoppedException(
          "What was written doesn't let everyone launch exactly what they could: " + String.join("; ", differences)
              + ". The tables stay marked, with the settings of version " + FROM + ". Restore the backup");
    }
    join(database.transaction(db -> db.preparedQuery("UPDATE schema_upgrade SET stage = ?, updated_at = ? WHERE id = 1")
        .execute(Tuple.of(Stage.VALIDATED.name(), now()))
        .mapEmpty()));
    out.println("V: everyone may launch what they could, and nothing else");
    checkpoint.accept(VALIDATED);
  }

  /**
   * The differences between what was written and the settings of version 8, kept in {@code v8Permissions}: those of
   * version 8 are what was written without its variants and rules, with those settings.
   */
  static List<String> validation(List<Snapshot.Permission> v8Permissions, Snapshot after) {
    Set<String> variants = after.variants().keySet();
    Set<String> variantScopes = new TreeSet<>();
    variants.forEach(id -> variantScopes.add(ToolPath.toolId(id)));
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(after.tools());
    tools.keySet().removeAll(variants);
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(after.scopes());
    scopes.keySet().removeAll(variantScopes);
    Map<String, Long> latest = new HashMap<>(after.latestVersions());
    latest.keySet().removeAll(variants);
    List<Snapshot.Permission> permissions =
        v8Permissions.stream().filter(p -> !variantScopes.contains(p.scope())).toList();
    Snapshot v8 = new Snapshot(after.users(), after.roles(), scopes, tools, latest, permissions);
    List<LaunchMigration.Made> made = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    after.variants().forEach((id, variant) -> {
      var tool = after.tool(id);
      if (variant.role() == null || tool == null) {
        problems.add("Variant " + id + " wasn't made by the upgrade, or can't be read");
      } else {
        made.add(new LaunchMigration.Made(id, variant.of(), variant.role(), CommandResolver.limits(tool), false));
      }
    });
    problems.addAll(LaunchMigration.differences(v8, new LaunchMigration.Result(after, made, List.of())));
    return problems;
  }

  // ---------------------------------------------------------------------------------------------------------- C, F

  private void cleanUp() {
    checkLease();
    // Without launch_v8 a drop looks done: only once the lockout renamed the columns of version 8
    if (hasColumn("role_permissions", "launch") || hasColumn("role_permissions", "limits")) {
      throw new StoppedException(
          "role_permissions has its launch columns of version " + FROM + " again, though the upgrade validated what it"
              + " wrote. Restore the backup");
    }
    // Rows that only had a launch setting: kept for the validation, which has been recorded
    if (hasColumn("role_permissions", "launch_v8")) {
      join(database.unretried(db -> db.query(
              "DELETE FROM role_permissions WHERE own_recordings IS NULL AND others_recordings IS NULL")
          .execute()
          .mapEmpty()));
    }
    steps(CLEANUP);
    out.println("C: the launch settings of version " + FROM + " are dropped");
  }

  private void finish() {
    GatewayClaim held = java.util.Objects.requireNonNull(lease);
    checkLease();
    join(database.transaction(db -> Configuration.lockForUpgrade(db)
        .compose(x -> db.preparedQuery("UPDATE schema_version SET version = ? WHERE version = ?")
            .execute(Tuple.of(TO, Database.UPGRADING)))
        .compose(rows -> {
          if (rows.rowCount() != 1) {
            throw new StoppedException("The tables aren't marked as being upgraded any more");
          }
          return db.preparedQuery("UPDATE schema_upgrade SET stage = ?, updated_at = ?, finished_at = ? WHERE id = 1")
              .execute(Tuple.of(Stage.FINISHED.name(), now(), now()));
        })
        .map(x -> {
          checkpoint.accept(FINISHING);
          return x;
        })
        .compose(x -> held.giveBack(db))));
    lease = null;
    out.println("F: version " + TO);
    checkpoint.accept(FINISHED);
  }

  // ---------------------------------------------------------------------------------------------------------- roll-back

  /**
   * Back to a plain version 8, before the data stage. Can be interrupted and run again, and run while an upgrade or
   * another roll-back does: it decides with the lease, as {@link #own} says.
   */
  public void rollBack() {
    Set<String> tables = tables();
    int version = version();
    if (version == FROM && !tables.contains("schema_upgrade") && !tables.contains("gateway_leases")) {
      throw new StoppedException("There's no upgrade to roll back: the tables are of version " + FROM);
    }
    if (version != FROM && version != Database.UPGRADING) {
      throw new StoppedException("The tables are of version " + version + ": there's no upgrade to roll back");
    }
    if (version == Database.UPGRADING) {
      requireNoData(progress());
    }
    checkpoint.accept("eligible");
    try {
      Owned owned = own();
      Progress at = owned.progress();
      if (at != null) {
        if (at.revision() != null) {
          giveBack();
          requireNoData(at);
        }
        for (int i = SCHEMA.size() - 1; i >= 0; i--) {
          Step step = SCHEMA.get(i);
          undo(step, step.equals(VARIANTS) ? undoVariants() : undoSql(step));
        }
        for (int i = LOCKOUT.size() - 1; i >= 0; i--) {
          Step step = LOCKOUT.get(i);
          undo(step, step.equals(LAUNCH)
              ? "ALTER TABLE role_permissions RENAME COLUMN launch_v8 TO launch"
              : "ALTER TABLE role_permissions RENAME COLUMN limits_v8 TO limits");
        }
        unmark();
        checkpoint.accept("unmarked");
      } else if (owned.version() != FROM) {
        throw new StoppedException(
            "The tables are of version " + owned.version() + " now: an upgrade finished while this waited. Nothing was"
                + " rolled back");
      }
      // Version 8 now, with the claims table still renamed: no upgrade can mark the tables until it's back
      join(database.unretried(db -> db.query("DROP TABLE IF EXISTS schema_upgrade").execute().mapEmpty()));
      checkpoint.accept(DROPPED);
      undo(CLAIMS, UNDO_CLAIMS);
      out.println("Rolled back: the tables are of version " + FROM + ", as before");
    } finally {
      GatewayClaim held = lease;
      if (held != null) {
        held.close();
      }
    }
  }

  private static void requireNoData(Progress progress) {
    if (progress.revision() != null) {
      throw new StoppedException(
          "The upgrade has written its data, as revision " + progress.revision() + ". It can't be rolled back:"
              + " run upgrade to finish it, or restore the backup");
    }
  }

  private static String undoSql(Step step) {
    if (step.equals(SCOPES)) {
      return "ALTER TABLE scopes DROP COLUMN launch_all, DROP COLUMN roles_replace, DROP COLUMN users_replace";
    }
    if (step.equals(ROLE_RULES)) {
      return "DROP TABLE launch_role_rules";
    }
    if (step.equals(USER_RULES)) {
      return "DROP TABLE launch_user_rules";
    }
    throw new IllegalArgumentException(step.name());
  }

  /** The foreign key's name is the server's. */
  private String undoVariants() {
    String constraint =
        join(database.read(db -> db.query(
                "SELECT constraint_name FROM information_schema.key_column_usage WHERE table_schema = DATABASE()"
                    + " AND table_name = 'tools' AND column_name = 'variant_of' AND referenced_table_name IS NOT NULL")
            .execute()
            .map(rows -> rows.size() == 0 ? "" : rows.iterator().next().getString(0))));
    return "ALTER TABLE tools " + (constraint.isEmpty() ? "" : "DROP FOREIGN KEY `" + constraint + "`, ")
        + "DROP INDEX uk_variant, DROP COLUMN variant_of, DROP COLUMN variant_role";
  }

  private void undo(Step step, String sql) {
    Step undone = step.undone(sql);
    State state = state(undone);
    switch (state) {
      case BEFORE -> runUnlessDone(undone);
      case AFTER -> out.println("  " + undone.name() + ": undone already");
      case NEITHER -> throw new StoppedException(undone.difference(facts(undone)));
    }
  }

  /**
   * Runs it, unless something else did at the same time: only the claims table is renamed without the lease, by
   * whichever comes first, either way. False if it was the other. Any other step, or error, fails as it is.
   */
  private boolean runUnlessDone(Step step) {
    try {
      run(step);
      return true;
    } catch (CompletionException e) {
      if (!isClaimsRenaming(step) || !isRenameCollision(e) || state(step) != State.AFTER) {
        throw e;
      }
      out.println("  " + step.name() + ": done meanwhile, by something else");
      return false;
    }
  }

  private static boolean isClaimsRenaming(Step step) {
    return step.sql().equals(CLAIMS.sql()) || step.sql().equals(UNDO_CLAIMS);
  }

  /**
   * What a renaming that came second fails with: the table isn't there any more (1146, as MariaDB says), or the new
   * name is taken (1050, as MySQL says).
   */
  private static boolean isRenameCollision(Throwable error) {
    Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    return isMissingTable(error)
        || (cause instanceof MySQLException mysql && mysql.getErrorCode() == ER_TABLE_EXISTS);
  }

  private static final int ER_TABLE_EXISTS = 1050;

  private int version() {
    return join(database.read(db -> one(db, "SELECT version FROM schema_version").map(row -> row.getInteger(0))));
  }

  // ---------------------------------------------------------------------------------------------------------- helpers

  private void steps(List<Step> steps) {
    for (Step step : steps) {
      checkLease();
      switch (state(step)) {
        case BEFORE -> run(step);
        case AFTER -> out.println("  " + step.name() + ": done already");
        case NEITHER -> throw new StoppedException(step.difference(facts(step)));
      }
    }
  }

  private void run(Step step) {
    out.println("  " + step.name());
    join(database.unretried(db -> db.query(step.sql()).execute().mapEmpty()));
    if (state(step) != State.AFTER) {
      throw new StoppedException(step.difference(facts(step)));
    }
    checkpoint.accept(step.name());
  }

  private State state(Step step) {
    return step.state(facts(step));
  }

  private Map<String, Fact> facts(Step step) {
    return join(database.read(db -> SchemaFacts.read(db, step.tables())));
  }

  private void checkLease() {
    if (lost.get()) {
      throw new StoppedException("The lease couldn't be renewed. Run the upgrade again to continue");
    }
  }

  private Set<String> tables() {
    return join(database.read(db -> db.query(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()")
        .execute()
        .map(rows -> {
          Set<String> tables = new TreeSet<>();
          rows.forEach(row -> tables.add(row.getString(0)));
          return tables;
        })));
  }

  private boolean hasColumn(String table, String column) {
    return join(database.read(db -> db.preparedQuery(
            "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?"
                + " AND column_name = ?")
        .execute(Tuple.of(table, column))
        .map(rows -> rows.size() > 0)));
  }

  private Progress progress() {
    return join(database.read(Upgrade::progress));
  }

  private static Future<Progress> progress(SqlClient db) {
    return db.query("SELECT stage, preflight_revision, revision FROM schema_upgrade WHERE id = 1").execute()
        .map(rows -> {
          if (rows.size() != 1) {
            throw new StoppedException(
                "The tables are marked as being upgraded, but schema_upgrade doesn't say how far. Restore the backup");
          }
          Row row = rows.iterator().next();
          return new Progress(Stage.valueOf(row.getString(0)), row.getLong(1), row.getLong(2));
        });
  }

  private static Future<Row> one(SqlClient db, String sql) {
    return db.query(sql).execute().map((RowSet<Row> rows) -> {
      if (rows.size() != 1) {
        throw new StoppedException(sql + " found " + rows.size() + " rows, not one");
      }
      return rows.iterator().next();
    });
  }

  private static java.time.LocalDateTime now() {
    return Database.utc(Instant.now());
  }

  private static <T> T join(java.util.concurrent.CompletableFuture<T> future) {
    try {
      return future.join();
    } catch (CompletionException e) {
      if (e.getCause() instanceof StoppedException stopped) {
        throw stopped;
      }
      throw e;
    }
  }
}
