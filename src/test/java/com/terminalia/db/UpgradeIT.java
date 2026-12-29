package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.tool.ImportFile;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The upgrade against a real database, as in docs/PLAN-4.8a.md#testing: {@code TERMINALIA_MYSQL_HOST}, or it's skipped.
 * Each test has databases of its own, made of the schema of version 8 as it was committed, and named terminalia_upgrade_
 * and a number: the account has to be allowed to create them, or the test is skipped.
 *
 * <p>Two upgrades, or an upgrade and a roll-back, are two {@link Upgrade}s with databases of their own, as two processes
 * would be. Each is told where it is, which lets a test stop one there, or hold it until the other has run.
 */
@EnabledIfEnvironmentVariable(named = "TERMINALIA_MYSQL_HOST", matches = ".+")
class UpgradeIT {
  /** Short, so that a lease left behind expires within the test. */
  private static final GatewayClaim.Times TIMES =
      new GatewayClaim.Times(Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofSeconds(3));

  private static final AtomicInteger NEXT = new AtomicInteger();

  /** Launch settings of version 8: a zone grant, a limited grant, an explicit tool, and a role without launch. */
  private static final String OLD =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow, ownRecordings: download }
            - { tool: t, launch: allow, limits: { service: [billing] } }
            - { tool: purge, launch: allow }
        viewers: { access: [{ tool: t, launch: none, othersRecordings: replay }] }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=val, roles: [viewers, support] }
        - { certIdentity: CN=off, roles: [support], enabled: false }
      zones:
        a: { name: A, systems: { s: { name: S } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders], required: true } }
        - { id: purge, zone: a, runAs: me, executable: /bin/true, explicitLaunch: true }
      """;

  /** The same, with recording settings only: the migration changes none of the configuration. */
  private static final String UNLAUNCHED =
      """
      roles:
        support:
          access:
            - { zone: a, ownRecordings: download }
            - { tool: t, ownRecordings: replay }
        viewers: { access: [{ tool: t, othersRecordings: replay }] }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=val, roles: [viewers, support] }
      zones:
        a: { name: A, systems: { s: { name: S } } }
      tools:
        - { id: t, zone: a, system: s, runAs: me, executable: /bin/true }
      """;

  private final List<Database> opened = new ArrayList<>();
  private final List<String> created = new ArrayList<>();
  private final ByteArrayOutputStream output = new ByteArrayOutputStream();
  private final PrintStream out = new PrintStream(output, true, StandardCharsets.UTF_8);

  private static String env(String name, String fallback) {
    String value = System.getenv("TERMINALIA_MYSQL_" + name);
    return value == null ? fallback : value;
  }

  private Database open(String name) {
    Database database =
        new Database(
            new TerminaliaProperties.Database(
                List.of(env("HOST", "")), name, env("USER", "terminalia"), env("PASSWORD", "terminalia"), 4, false,
                false, Duration.ofSeconds(20)),
            Runnable::run);
    opened.add(database);
    return database;
  }

  @AfterEach
  void dropDatabases() {
    opened.forEach(Database::close);
    opened.clear();
    if (!created.isEmpty()) {
      Database database = open(env("DATABASE", "terminalia"));
      for (String name : created) {
        database.unretried(c -> c.query("DROP DATABASE IF EXISTS " + name).execute()).join();
      }
      database.close();
    }
  }

  /** A new, empty database of version 8, as its schema had it. Skips the test if the account can't create one. */
  private String v8() throws IOException {
    String name = empty();
    V8Database.createTables(open(name));
    return name;
  }

  /** A new database without tables. Skips the test if the account can't create one. */
  private String empty() {
    String name = "terminalia_upgrade_" + ProcessHandle.current().pid() + "_" + NEXT.incrementAndGet();
    Database server = open(env("DATABASE", "terminalia"));
    boolean allowed;
    try {
      server.unretried(c -> c.query("CREATE DATABASE " + name).execute()).join();
      allowed = true;
    } catch (CompletionException e) {
      allowed = false;
    }
    assumeTrue(allowed, "The account may not create databases");
    created.add(name);
    return name;
  }

  /** A database of version 8 with what {@code v8} has, written as version 8 wrote it. */
  private String v8(Snapshot v8) throws IOException {
    String name = v8();
    V8Database.write(open(name), v8);
    return name;
  }

  private static Future<?> run(SqlClient db, String sql, @Nullable Object... values) {
    return V8Database.run(db, sql, values);
  }

  private Upgrade upgrade(String name) {
    return upgrade(name, point -> {});
  }

  private Upgrade upgrade(String name, Consumer<String> checkpoint) {
    return upgrade(name, TIMES, checkpoint);
  }

  private Upgrade upgrade(String name, GatewayClaim.Times times, Consumer<String> checkpoint) {
    return new Upgrade(open(name), out, times, checkpoint);
  }

  /** As a process that's killed there. */
  private static Consumer<String> stopAt(String where) {
    return point -> {
      if (point.equals(where)) {
        throw new IllegalStateException("Stopped at " + point);
      }
    };
  }

  /** Waits there until {@code go}, once it has said so with {@code there}. */
  private static Consumer<String> holdAt(String where, CountDownLatch there, CountDownLatch go) {
    return point -> {
      if (point.equals(where)) {
        there.countDown();
        try {
          assertTrue(go.await(60, TimeUnit.SECONDS), "Never let go at " + point);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
      }
    };
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out");
  }

  private static String stopped(CompletableFuture<?> run) {
    var error = assertThrows(CompletionException.class, run::join);
    assertTrue(error.getCause() instanceof Upgrade.StoppedException, String.valueOf(error.getCause()));
    return String.valueOf(error.getCause().getMessage());
  }

  private Object scalar(String name, String sql) {
    return open(name).read(c -> c.query(sql).execute()).join().iterator().next().getValue(0);
  }

  private long count(String name, String sql) {
    return ((Number) scalar(name, sql)).longValue();
  }

  private Set<String> tables(String name) {
    Set<String> tables = new TreeSet<>();
    open(name).read(c -> c.query("SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()")
            .execute())
        .join()
        .forEach(row -> tables.add(row.getString(0)));
    return tables;
  }

  private Set<String> columns(String name, String table) {
    Set<String> columns = new TreeSet<>();
    open(name).read(c -> c.preparedQuery(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?")
            .execute(Tuple.of(table)))
        .join()
        .forEach(row -> columns.add(row.getString(0)));
    return columns;
  }

  /** What it has, with the rows of role_permissions in an order of their own. */
  private String read(String name, Snapshot.Layout layout) {
    Snapshot snapshot = open(name).transaction(db -> Snapshot.read(db, layout)).join();
    List<String> permissions = new ArrayList<>();
    snapshot.permissions().forEach(p -> permissions.add(p.toString()));
    permissions.sort(null);
    return snapshot.users() + "\n" + snapshot.roles() + "\n" + snapshot.scopes() + "\n" + snapshot.tools() + "\n"
        + new java.util.TreeMap<>(snapshot.latestVersions()) + "\n" + permissions + "\n" + snapshot.launch() + "\n"
        + snapshot.variants();
  }

  /** A plain version 8, with what it had. */
  private void assertVersion8(String name, String had) {
    assertEquals(8, ((Number) scalar(name, "SELECT version FROM schema_version")).intValue(), output.toString(StandardCharsets.UTF_8));
    Set<String> tables = tables(name);
    assertTrue(tables.contains("gateway_claims"), tables.toString());
    for (String table : List.of("gateway_leases", "schema_upgrade", "launch_role_rules", "launch_user_rules")) {
      assertFalse(tables.contains(table), table + " " + tables);
    }
    Set<String> permissions = columns(name, "role_permissions");
    assertTrue(permissions.containsAll(Set.of("launch", "limits")), permissions.toString());
    assertFalse(permissions.contains("launch_v8") || permissions.contains("limits_v8"), permissions.toString());
    assertFalse(columns(name, "scopes").contains("launch_all"));
    assertFalse(columns(name, "tools").contains("variant_of"));
    assertEquals(had, read(name, Snapshot.Layout.V8));
  }

  private void assertVersion9(String name) {
    assertEquals(9, ((Number) scalar(name, "SELECT version FROM schema_version")).intValue(), output.toString(StandardCharsets.UTF_8));
    Set<String> tables = tables(name);
    assertTrue(tables.containsAll(Set.of("gateway_leases", "launch_role_rules", "launch_user_rules")), tables.toString());
    assertFalse(tables.contains("gateway_claims"), tables.toString());
    Set<String> permissions = columns(name, "role_permissions");
    for (String column : List.of("launch", "limits", "launch_v8", "limits_v8")) {
      assertFalse(permissions.contains(column), column);
    }
    assertEquals(0, count(name, "SELECT COUNT(*) FROM gateway_leases"), "The lease was given back");
    assertEquals("FINISHED", scalar(name, "SELECT stage FROM schema_upgrade"));
  }

  // ---------------------------------------------------------------------------------------------------- finding 1

  /** Stopped after launch was renamed, before limits was: preflight reads each column by the name it has. */
  @Test
  void resumesBetweenTheTwoRenamings() throws Exception {
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD));
    String straight = v8(v8);
    upgrade(straight).run();
    assertVersion9(straight);

    String name = v8(v8);
    var error = assertThrows(IllegalStateException.class, () -> upgrade(name, stopAt(Upgrade.LAUNCH.name())).run());
    assertTrue(error.getMessage().contains("Stopped at L2"), error.getMessage());
    Set<String> permissions = columns(name, "role_permissions");
    assertTrue(permissions.containsAll(Set.of("launch_v8", "limits")) && !permissions.contains("launch"),
        permissions.toString());
    upgrade(name).preview();
    upgrade(name).run();
    assertVersion9(name);
    assertEquals(read(straight, Snapshot.Layout.V9), read(name, Snapshot.Layout.V9));
  }

  @Test
  void rollsBackFromBetweenTheTwoRenamings() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    String had = read(name, Snapshot.Layout.V8);
    assertThrows(IllegalStateException.class, () -> upgrade(name, stopAt(Upgrade.LAUNCH.name())).run());
    upgrade(name).rollBack();
    assertVersion8(name, had);
    // And then all of it
    upgrade(name).run();
    assertVersion9(name);
  }

  // ---------------------------------------------------------------------------------------------------- finding 3

  /** At revision 0, as a new installation is: an export of before the upgrade still applies to it. */
  @Test
  void aPristineDatabaseKeepsRevisionZero() throws Exception {
    String name = v8();
    upgrade(name).run();
    assertVersion9(name);
    assertEquals(0, count(name, "SELECT revision FROM configuration"));
    assertEquals(0, count(name, "SELECT admin_edited FROM configuration"));
    assertEquals(0, count(name, "SELECT COUNT(*) FROM configuration_revisions"));
    assertEquals(0, count(name, "SELECT revision FROM schema_upgrade"));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));
  }

  @Test
  void anUpgradeThatChangesNoConfigurationKeepsItsRevision() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(UNLAUNCHED)));
    open(name).unretried(c -> c.query("UPDATE configuration SET revision = 3, admin_edited = 1").execute()).join();
    String id = String.valueOf(scalar(name, "SELECT revision_id FROM configuration"));
    upgrade(name).run();
    assertVersion9(name);
    assertEquals(3, count(name, "SELECT revision FROM configuration"));
    assertEquals(id, String.valueOf(scalar(name, "SELECT revision_id FROM configuration")));
    assertEquals(1, count(name, "SELECT admin_edited FROM configuration"));
    assertEquals(0, count(name, "SELECT COUNT(*) FROM configuration_revisions WHERE source = 'UPGRADE'"));
    assertEquals(3, count(name, "SELECT revision FROM schema_upgrade"));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));
    // The recording settings are all still there
    assertEquals(3, count(name, "SELECT COUNT(*) FROM role_permissions"));
  }

  @Test
  void anUpgradeThatChangesTheConfigurationMakesOneRevision() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    open(name).unretried(c -> c.query("UPDATE configuration SET revision = 3, admin_edited = 1").execute()).join();
    upgrade(name).run();
    assertVersion9(name);
    assertEquals(4, count(name, "SELECT revision FROM configuration"));
    assertEquals(1, count(name, "SELECT admin_edited FROM configuration"));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM configuration_revisions WHERE source = 'UPGRADE'"));
    assertEquals(4, count(name, "SELECT revision FROM schema_upgrade"));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));
  }

  // ---------------------------------------------------------------------------------------------------- finding 2

  /** A database whose upgrade was stopped, and what it had before. */
  private record Stopped(String name, String had) {}

  /** Marked, with the claims table renamed and launch too: an upgrade that was stopped in the lockout. */
  private Stopped stoppedInTheLockout() throws Exception {
    return stoppedAt(Upgrade.LAUNCH.name());
  }

  private Stopped stoppedAt(String where) throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    String had = read(name, Snapshot.Layout.V8);
    assertThrows(IllegalStateException.class, () -> upgrade(name, stopAt(where)).run());
    return new Stopped(name, had);
  }

  /** It found no data written, then waited while an upgrade wrote it and finished: it mustn't undo any of that. */
  @Test
  void aRollBackThatWaitedUndoesNothingAnUpgradeFinished() throws Exception {
    String name = stoppedInTheLockout().name();
    CountDownLatch there = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var rollBack = CompletableFuture.runAsync(() -> upgrade(name, holdAt("eligible", there, go)).rollBack());
    await(there);
    upgrade(name).run();
    go.countDown();
    assertTrue(stopped(rollBack).contains("an upgrade finished"), output.toString(StandardCharsets.UTF_8));
    assertVersion9(name);
  }

  /** It found the tables marked, then waited while a roll-back undid all of it: it mustn't redo any of that. */
  @Test
  void anUpgradeThatWaitedRedoesNothingARollBackUndid() throws Exception {
    Stopped stopped = stoppedInTheLockout();
    String name = stopped.name();
    CountDownLatch there = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt("eligible", there, go)).run());
    await(there);
    upgrade(name).rollBack();
    go.countDown();
    assertTrue(stopped(upgrade).contains("now: something else changed them"), output.toString(StandardCharsets.UTF_8));
    assertVersion8(name, stopped.had());
  }

  /** Marked, with the claims table not renamed yet: there's no lease to take until one of them renames it. */
  private Stopped stoppedAfterTheMark() throws Exception {
    Stopped stopped = stoppedAt("eligible");
    assertTrue(tables(stopped.name()).contains("gateway_claims"));
    assertEquals(Database.UPGRADING, ((Number) scalar(stopped.name(), "SELECT version FROM schema_version")).intValue());
    return stopped;
  }

  @Test
  void beforeTheLockoutAnUpgradeKeepsARollBackOut() throws Exception {
    String name = stoppedAfterTheMark().name();
    CountDownLatch there = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt("owned", there, go)).run());
    await(there);
    var rollBack = CompletableFuture.runAsync(() -> upgrade(name).rollBack());
    assertTrue(stopped(rollBack).contains("holds the lease"), output.toString(StandardCharsets.UTF_8));
    go.countDown();
    upgrade.join();
    assertVersion9(name);
  }

  @Test
  void beforeTheLockoutARollBackKeepsAnUpgradeOut() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch there = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var rollBack = CompletableFuture.runAsync(() -> upgrade(name, holdAt("owned", there, go)).rollBack());
    await(there);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name).run());
    assertTrue(stopped(upgrade).contains("holds the lease"), output.toString(StandardCharsets.UTF_8));
    go.countDown();
    rollBack.join();
    assertVersion8(name, stopped.had());
  }

  /**
   * What the tables became, checked first, whatever either of them threw: a plain version 8 with what it had, or a
   * version 9. Then that exactly one finished, and the other refused, without an error of its own.
   */
  private void assertOneWon(Stopped stopped, CompletableFuture<?> upgrade, CompletableFuture<?> rollBack) {
    CompletableFuture.allOf(upgrade, rollBack).handle((x, e) -> null).join();
    String log = output.toString(StandardCharsets.UTF_8);
    int version = ((Number) scalar(stopped.name(), "SELECT version FROM schema_version")).intValue();
    if (version == 9) {
      assertVersion9(stopped.name());
    } else {
      assertEquals(8, version, log);
      assertVersion8(stopped.name(), stopped.had());
    }
    assertFalse(upgrade.isCompletedExceptionally() && rollBack.isCompletedExceptionally(), "Neither finished: " + log);
    CompletableFuture<?> lost = version == 9 ? rollBack : upgrade;
    assertFalse((version == 9 ? upgrade : rollBack).isCompletedExceptionally(), log);
    stopped(lost);
  }

  /** Both found the tables marked, and the claims table as it was: whichever is first, the other changes nothing. */
  @Test
  void beforeTheLockoutAnUpgradeAndARollBackThatStartTogetherDontMix() throws Exception {
    for (int i = 0; i < 5; i++) {
      Stopped stopped = stoppedAfterTheMark();
      String name = stopped.name();
      CountDownLatch there = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt("eligible", there, go)).run());
      var rollBack = CompletableFuture.runAsync(() -> upgrade(name, holdAt("eligible", there, go)).rollBack());
      await(there);
      go.countDown();
      assertOneWon(stopped, upgrade, rollBack);
    }
  }

  // Each with one of them held just after it renamed the claims table, before it looked for a gateway's claim there

  /** The roll-back's lease, taken in between, isn't a gateway's claim: the upgrade leaves the table as it is. */
  @Test
  void anUpgradeThatRenamedTheClaimsTableIsKeptOutByARollBacksLease() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch renamed = new CountDownLatch(1);
    CountDownLatch goUpgrade = new CountDownLatch(1);
    CountDownLatch owned = new CountDownLatch(1);
    CountDownLatch goRollBack = new CountDownLatch(1);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.CLAIMS.name(), renamed, goUpgrade)).run());
    await(renamed);
    var rollBack = CompletableFuture.runAsync(() -> upgrade(name, holdAt("owned", owned, goRollBack)).rollBack());
    await(owned);
    goUpgrade.countDown();
    assertTrue(stopped(upgrade).contains("holds the lease"), output.toString(StandardCharsets.UTF_8));
    goRollBack.countDown();
    assertOneWon(stopped, upgrade, rollBack);
  }

  /** The roll-back finished in between, and renamed the table back: the upgrade finds that, and refuses. */
  @Test
  void anUpgradeThatRenamedTheClaimsTableFindsARollBackFinished() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch renamed = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.CLAIMS.name(), renamed, go)).run());
    await(renamed);
    var rollBack = CompletableFuture.runAsync(() -> upgrade(name).rollBack());
    rollBack.join();
    go.countDown();
    assertOneWon(stopped, upgrade, rollBack);
    assertTrue(stopped(upgrade).contains("A roll-back finished meanwhile"), output.toString(StandardCharsets.UTF_8));
  }

  /**
   * Another upgrade finished in between, with the table this one renamed: this one finds version 9, and leaves the
   * table renamed, as the gateways of version 9 need it.
   */
  @Test
  void anUpgradeThatRenamedTheClaimsTableFindsAnUpgradeFinished() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch renamed = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var first = CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.CLAIMS.name(), renamed, go)).run());
    await(renamed);
    assertTrue(tables(name).contains("gateway_leases"), "Held after L1");
    upgrade(name).run();
    go.countDown();
    String why = stopped(first);
    assertTrue(why.contains("version 9"), why + "\n" + output.toString(StandardCharsets.UTF_8));
    assertVersion9(name);
    assertEquals(1, count(name, "SELECT COUNT(*) FROM configuration_revisions WHERE source = 'UPGRADE'"));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));
    // A gateway of version 9 starts, as it would: it checks the tables, then claims the database
    Database gateway = open(name);
    gateway.prepare(false).join();
    GatewayClaim claim = new GatewayClaim(gateway, "gateway", TIMES, () -> {});
    claim.take();
    try {
      assertEquals(1, count(name, "SELECT COUNT(*) FROM gateway_leases"));
    } finally {
      claim.close();
    }
  }

  /** The upgrade's lease, taken in between, isn't a gateway's claim: the roll-back leaves the table as it is. */
  @Test
  void aRollBackThatRenamedTheClaimsTableIsKeptOutByAnUpgradesLease() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch renamed = new CountDownLatch(1);
    CountDownLatch goRollBack = new CountDownLatch(1);
    CountDownLatch owned = new CountDownLatch(1);
    CountDownLatch goUpgrade = new CountDownLatch(1);
    var rollBack =
        CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.CLAIMS.name(), renamed, goRollBack)).rollBack());
    await(renamed);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt("owned", owned, goUpgrade)).run());
    await(owned);
    goRollBack.countDown();
    assertTrue(stopped(rollBack).contains("holds the lease"), output.toString(StandardCharsets.UTF_8));
    goUpgrade.countDown();
    assertOneWon(stopped, upgrade, rollBack);
  }

  /** The upgrade finished in between: the roll-back finds version 9, and undoes nothing, not even its renaming. */
  @Test
  void aRollBackThatRenamedTheClaimsTableFindsAnUpgradeFinished() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch renamed = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var rollBack =
        CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.CLAIMS.name(), renamed, go)).rollBack());
    await(renamed);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name).run());
    upgrade.join();
    go.countDown();
    assertOneWon(stopped, upgrade, rollBack);
    assertTrue(stopped(rollBack).contains("an upgrade finished"), output.toString(StandardCharsets.UTF_8));
  }

  // ---------------------------------------------------------------------------------------------------- the lease left

  /** A gateway of version 8 claims the database with these, as it did: see docs/PLAN-4.8a.md#testing. */
  private static final String V8_FIND =
      "SELECT instance, host, CAST(renewed_at AS CHAR), renewed_at < UTC_TIMESTAMP(3) - INTERVAL ? SECOND"
          + " FROM gateway_claims WHERE name = ? FOR UPDATE";

  private static final String V8_ADD =
      "INSERT INTO gateway_claims (instance, host, renewed_at, name) VALUES (?, ?, UTC_TIMESTAMP(3), ?)";
  private static final String V8_TAKE_OVER =
      "UPDATE gateway_claims SET instance = ?, host = ?, renewed_at = UTC_TIMESTAMP(3) WHERE name = ?";

  /** Long enough to see the lease that's left still there, whatever the server's speed. */
  private static final GatewayClaim.Times LONGER =
      new GatewayClaim.Times(Duration.ofMillis(200), Duration.ofSeconds(4), Duration.ofSeconds(10));

  /** As a gateway of version 8 took its claim, with the expiry of {@link #LONGER}: whether it has it now. */
  private boolean claimAsVersion8(String name, String host) {
    String instance = java.util.UUID.randomUUID().toString();
    return open(name).transaction(db -> db.preparedQuery(V8_FIND)
            .execute(Tuple.of(LONGER.expiry().toSeconds(), "gateway"))
            .compose(rows -> {
              var row = rows.size() == 0 ? null : rows.iterator().next();
              if (row != null && !row.getBoolean(3)) {
                return Future.succeededFuture(false);
              }
              return db.preparedQuery(row == null ? V8_ADD : V8_TAKE_OVER)
                  .execute(Tuple.of(instance, host, "gateway"))
                  .map(x -> true);
            }))
        .join();
  }

  private String leftLease(String name) {
    return String.valueOf(scalar(name,
        "SELECT CONCAT_WS(' ', COUNT(*), MAX(CAST(renewed_at AS CHAR))) FROM gateway_claims"
            + " WHERE host LIKE '[upgrade] %'"));
  }

  /**
   * The upgrade took the lease the roll-back gave back, and the roll-back then renamed the claims table back, with it
   * in: it's left there, not renewed. Until it expires, a gateway of version 8 waits; then it takes over.
   */
  @Test
  void aLeaseLeftInTheClaimsTableExpiresForAGatewayOfVersion8() throws Exception {
    Stopped stopped = stoppedAfterTheMark();
    String name = stopped.name();
    CountDownLatch eligible = new CountDownLatch(1);
    CountDownLatch goOwn = new CountDownLatch(1);
    CountDownLatch unmarked = new CountDownLatch(1);
    CountDownLatch goRollBack = new CountDownLatch(1);
    CountDownLatch owned = new CountDownLatch(1);
    CountDownLatch goUpgrade = new CountDownLatch(1);
    // Past preflight while the tables are still marked: preflight refuses version 8 without gateway_claims
    var upgrade =
        CompletableFuture.runAsync(() -> upgrade(name, LONGER,
                holdAt("eligible", eligible, goOwn).andThen(holdAt("owned", owned, goUpgrade)))
            .run());
    await(eligible);
    // Version 8 again, with the lease given back, and the claims table not renamed back yet
    var rollBack =
        CompletableFuture.runAsync(() -> upgrade(name, LONGER, holdAt("unmarked", unmarked, goRollBack)).rollBack());
    await(unmarked);
    // The upgrade takes the lease the roll-back gave back
    goOwn.countDown();
    await(owned);
    goRollBack.countDown();
    rollBack.join();
    goUpgrade.countDown();
    assertOneWon(stopped, upgrade, rollBack);
    assertTrue(stopped(upgrade).contains("now: something else changed them"), output.toString(StandardCharsets.UTF_8));
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("The lease went with the claims table"));

    String left = leftLease(name);
    assertTrue(left.startsWith("1 "), left);
    Thread.sleep(TIMES.renewal().toMillis() * 5);
    assertEquals(left, leftLease(name), "Nothing renews it");
    // Version 8 as it was, which a gateway of version 8 waits for, as for one that stopped
    assertVersion8(name, stopped.had());
    assertFalse(claimAsVersion8(name, "gateway-8"));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LONGER.expiry().toSeconds() + 10);
    while (!claimAsVersion8(name, "gateway-8")) {
      assertTrue(System.nanoTime() < deadline, "Never expired: " + leftLease(name));
      Thread.sleep(200);
    }
    assertEquals("gateway-8", scalar(name, "SELECT host FROM gateway_claims WHERE name = 'gateway'"));
    assertEquals("0", leftLease(name));
  }

  // ---------------------------------------------------------------------------------------------------- step 7

  /**
   * Of version 8, with what the upgrade must keep: a zone grant, a limited grant, a tool that needs its own grants, a
   * role that denies, retired tools and a retired system, a disabled user and one without roles, and an admin.
   */
  private static final String POPULATED =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow, ownRecordings: download }
            - { tool: t, launch: allow, limits: { service: [billing] } }
            - { tool: purge, launch: allow }
            - { zone: b, system: b5, launch: allow, othersRecordings: replay }
        viewers:
          access:
            - { tool: t, launch: none, othersRecordings: replay }
            - { zone: b, othersRecordings: download }
        dba: { access: [{ tool: t, launch: allow }] }
        admins: { admin: true }
      users:
        - { certIdentity: CN=alice, roles: [admins] }
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=val, roles: [viewers, support] }
        - { certIdentity: CN=dee, roles: [support, dba] }
        - { certIdentity: CN=off, roles: [support], enabled: false }
        - { certIdentity: CN=new }
      zones:
        a: { name: A, systems: { s: { name: S } } }
        b: { name: B, systems: { b5: { name: B5 }, old: { name: Old, retired: true } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders], required: true } }
        - { id: purge, zone: a, runAs: me, executable: /bin/true, explicitLaunch: true }
        - { id: report, zone: b, system: b5, runAs: me, executable: /bin/true }
        - { id: gone, zone: a, runAs: me, executable: /bin/true, retired: true }
        - { id: archived, zone: b, system: old, runAs: me, executable: /bin/true, retired: true }
      """;

  /** The same people, places, tools and history, with recording settings only: the upgrade changes no configuration. */
  private static final String QUIET =
      """
      roles:
        support:
          access:
            - { zone: a, ownRecordings: download }
            - { zone: b, system: b5, othersRecordings: replay }
        viewers:
          access:
            - { tool: t, othersRecordings: replay }
            - { zone: b, othersRecordings: download }
        dba: { access: [{ tool: t, ownRecordings: replay }] }
        admins: { admin: true }
      users:
        - { certIdentity: CN=alice, roles: [admins] }
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=val, roles: [viewers, support] }
        - { certIdentity: CN=dee, roles: [support, dba] }
        - { certIdentity: CN=off, roles: [support], enabled: false }
        - { certIdentity: CN=new }
      zones:
        a: { name: A, systems: { s: { name: S } } }
        b: { name: B, systems: { b5: { name: B5 }, old: { name: Old, retired: true } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders], required: true } }
        - { id: report, zone: b, system: b5, runAs: me, executable: /bin/true }
        - { id: gone, zone: a, runAs: me, executable: /bin/true, retired: true }
        - { id: archived, zone: b, system: old, runAs: me, executable: /bin/true, retired: true }
      """;

  private static String uuid(int n) {
    return String.format("00000000-0000-4000-8000-%012d", n);
  }

  private static String id(Snapshot v8, String identity) {
    return java.util.Objects.requireNonNull(v8.users().get(identity)).id();
  }

  /**
   * Written as version 8 wrote it, with history: a second version of t, terminals and recordings (one launched before t
   * moved into its system, one of a retired tool, one in a retired system, one deleted), two revisions of the
   * configuration, one saved in the browser, and audit entries.
   */
  private String populated(Snapshot v8) throws IOException {
    String name = v8(v8);
    String alice = id(v8, "CN=alice");
    String bob = id(v8, "CN=bob");
    String val = id(v8, "CN=val");
    String dee = id(v8, "CN=dee");
    String first = java.util.Objects.requireNonNull(v8.tools().get("t")).definition();
    String second = first.replace("\"executable\":\"/bin/echo\"", "\"executable\":\"/usr/bin/printf\"");
    assertFalse(first.equals(second), first);
    LocalDateTime at = LocalDateTime.of(2026, 3, 1, 9, 30, 15, 123_000_000);
    LocalDateTime expires = LocalDateTime.of(2099, 1, 1, 0, 0);
    String terminal =
        "INSERT INTO terminals (id, user_id, tool_id, parent_id, zone_name, system_name, tool_name, tool_version,"
            + " backend, host, command, state, termination_reason, exit_code, recording_required, recorded, created_at,"
            + " ended_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'local', NULL, ?, 'EXITED', NULL, 0, 1, 1, ?, ?)";
    String recording =
        "INSERT INTO recordings (id, user_id, tool_id, parent_id, terminal_id, input_recorded, state, problem,"
            + " size_bytes, duration_millis, started_at, expires_at, deleted_at, deleted_by, file_deleted_at)"
            + " VALUES (?, ?, ?, ?, ?, 0, 'COMPLETE', NULL, 10, 100, ?, ?, ?, ?, NULL)";
    open(name).transaction(db -> run(db,
            "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES ('t', 2, ?, ?)", second, at)
        .compose(x -> run(db, "UPDATE tools SET version = 2 WHERE id = 't'"))
        // Launched before t moved into system s: from the zone
        .compose(x -> run(db, terminal, uuid(1), bob, "t", "zone:a", "A", null, "t", 1, "[\"/bin/echo\",\"billing\"]", at, at))
        .compose(x -> run(db, terminal, uuid(2), val, "report", "system:b/b5", "B", "B5", "report", 1, "[\"/bin/true\"]", at, at))
        .compose(x -> run(db, terminal, uuid(3), bob, "gone", "zone:a", "A", null, "gone", 1, "[\"/bin/true\"]", at, at))
        .compose(x -> run(db, terminal, uuid(4), dee, "archived", "system:b/old", "B", "Old", "archived", 1, "[\"/bin/true\"]", at, at))
        .compose(x -> run(db, terminal, uuid(5), dee, "t", "system:a/s", "A", "S", "t", 2, "[\"/usr/bin/printf\",\"orders\"]", at, at))
        .compose(x -> run(db, recording, uuid(11), bob, "t", "zone:a", uuid(1), at, expires, null, null))
        .compose(x -> run(db, recording, uuid(12), val, "report", "system:b/b5", uuid(2), at, expires, null, null))
        .compose(x -> run(db, recording, uuid(13), bob, "gone", "zone:a", uuid(3), at, expires, at, alice))
        .compose(x -> run(db, recording, uuid(14), dee, "archived", "system:b/old", uuid(4), at, expires, null, null))
        .compose(x -> run(db, recording, uuid(15), dee, "t", "system:a/s", uuid(5), at, expires, null, null))
        .compose(x -> run(db,
            "INSERT INTO configuration_revisions (revision, revision_id, changed_at, source, user_id) VALUES"
                + " (1, ?, ?, 'IMPORT', NULL), (2, ?, ?, 'ADMIN', ?)",
            uuid(21), at, uuid(22), at.plusDays(1), alice))
        .compose(x -> run(db,
            "INSERT INTO configuration_changes (revision, kind, item_id, details) VALUES"
                + " (1, 'USER', ?, '{\"displayName\":{\"before\":null,\"after\":\"Bob\"}}'),"
                + " (2, 'ROLE', 'viewers', '{\"description\":{\"before\":null,\"after\":\"Watches\"}}')",
            bob))
        .compose(x -> run(db, "UPDATE configuration SET revision = 2, revision_id = ?, admin_edited = 1", uuid(22)))
        .compose(x -> run(db,
            "INSERT INTO audit_events (id, occurred_at, event_type, outcome, user_id, cert_serial, source_address,"
                + " terminal_id, tool_id, details) VALUES"
                + " (?, ?, 'LAUNCH', 'ALLOWED', ?, '0a', '127.0.0.1', ?, 't', 'Launched t'),"
                + " (?, ?, 'CONFIGURE', 'ALLOWED', ?, NULL, '127.0.0.1', NULL, NULL, 'Changed role viewers')",
            uuid(31), at, bob, uuid(1), uuid(32), at, alice))
        .mapEmpty()).join();
    return name;
  }

  /** What the upgrade must keep, read before it, to compare with what there is after it. */
  private record Kept(
      Map<String, Map<String, Set<String>>> launches, Map<String, String> levels, List<String> history, long revision) {}

  private Kept kept(String name) {
    Database database = open(name);
    return new Kept(
        V8Database.launchesBefore(database), V8Database.recordingLevels(database), V8Database.history(database, false),
        count(name, "SELECT revision FROM configuration"));
  }

  /** Everyone may launch what they could, with the same limits, and do with each recording what they could. */
  private void assertKept(String name, Kept kept, boolean changes) {
    Database database = open(name);
    assertEquals(kept.launches(), V8Database.launchesAfter(database));
    assertEquals(kept.levels(), V8Database.recordingLevels(database));
    assertEquals(kept.history(), V8Database.history(database, true));
    assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));
    assertEquals(changes ? 1 : 0, count(name, "SELECT COUNT(*) FROM configuration_revisions WHERE source = 'UPGRADE'"));
    assertEquals(kept.revision() + (changes ? 1 : 0), count(name, "SELECT revision FROM configuration"));
  }

  private static void assertStoppedAt(Throwable error, String point) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (("Stopped at " + point).equals(cause.getMessage())) {
        return;
      }
    }
    throw new AssertionError("Not stopped at " + point, error);
  }

  /** Effective launch permissions, limits included, recording access and history, as before. */
  @Test
  void aPopulatedDatabaseKeepsWhatEveryoneMayDo() throws Exception {
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(POPULATED));
    String name = populated(v8);
    Kept kept = kept(name);
    // Of what's compared, a few by hand, and not by the model the migration uses
    Map<String, Map<String, Set<String>>> launches = kept.launches();
    Set<String> bobsT = launches.get("CN=bob").get("t");
    assertEquals(1, bobsT.size(), launches.toString());
    assertTrue(bobsT.iterator().next().contains("billing") && !bobsT.iterator().next().contains("orders"), bobsT.toString());
    assertEquals(Set.of("{}"), launches.get("CN=dee").get("t"));
    assertEquals(Set.of("{}"), launches.get("CN=bob").get("purge"));
    assertEquals(Set.of("{}"), launches.get("CN=bob").get("report"));
    assertEquals(Map.of(), launches.get("CN=new"));
    assertEquals(Map.of(), launches.get("CN=alice"));
    launches.values().forEach(theirs -> assertFalse(theirs.containsKey("gone") || theirs.containsKey("archived")));
    assertEquals("NONE", kept.levels().get("CN=new " + uuid(12)));
    assertEquals("DOWNLOAD", kept.levels().get("CN=bob " + uuid(11)));
    assertEquals(5, kept.history().stream().filter(row -> row.startsWith("recording")).count());

    upgrade(name).run();
    assertVersion9(name);
    assertKept(name, kept, true);
    assertEquals(List.of("t-support"), V8Database.rows(open(name), "SELECT id FROM tools WHERE variant_of = 't'").stream()
        .map(row -> row.get(0)).toList());
  }

  /** Each place an upgrade can stop: in a transaction, before it commits, and between any two steps. */
  static List<String> stops() {
    List<String> stops = new ArrayList<>(List.of(Upgrade.SET_UP, Upgrade.MARKING, "eligible", Upgrade.CLAIMS.name(), "owned"));
    Upgrade.LOCKOUT.forEach(step -> stops.add(step.name()));
    Upgrade.SCHEMA.forEach(step -> stops.add(step.name()));
    stops.addAll(List.of(Upgrade.WRITING, Upgrade.WRITTEN, Upgrade.VALIDATED));
    Upgrade.CLEANUP.forEach(step -> stops.add(step.name()));
    stops.addAll(List.of(Upgrade.FINISHING, Upgrade.FINISHED));
    return stops;
  }

  static List<Arguments> stopsWithAndWithoutChanges() {
    List<Arguments> cases = new ArrayList<>();
    for (String stop : stops()) {
      cases.add(Arguments.of(stop, true));
      cases.add(Arguments.of(stop, false));
    }
    return cases;
  }

  /**
   * Stopped as a killed process would be, and run again: it ends as one that wasn't, with one audit entry, and one
   * revision only if the configuration changes.
   */
  @ParameterizedTest
  @MethodSource("stopsWithAndWithoutChanges")
  void resumesFromWhereverItStopped(String stop, boolean changes) throws Exception {
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(changes ? POPULATED : QUIET));
    String straight = populated(v8);
    upgrade(straight).run();

    String name = populated(v8);
    Kept kept = kept(name);
    assertStoppedAt(assertThrows(RuntimeException.class, () -> upgrade(name, stopAt(stop)).run()), stop);
    if (stop.equals(Upgrade.FINISHED)) {
      var done = assertThrows(Upgrade.StoppedException.class, () -> upgrade(name).run());
      assertTrue(done.getMessage().contains("already"), done.getMessage());
    } else {
      upgrade(name).preview();
      upgrade(name).run();
    }
    assertVersion9(name);
    assertEquals(read(straight, Snapshot.Layout.V9), read(name, Snapshot.Layout.V9));
    assertKept(name, kept, changes);
  }

  /** Each place a roll-back can stop: run again, it ends with version 8 as it was, and the upgrade can still finish. */
  static List<String> rollBackStops() {
    List<String> stops = new ArrayList<>(List.of("eligible", "owned"));
    for (int i = Upgrade.SCHEMA.size() - 1; i >= 0; i--) {
      stops.add("undo " + Upgrade.SCHEMA.get(i).name());
    }
    for (int i = Upgrade.LOCKOUT.size() - 1; i >= 0; i--) {
      stops.add("undo " + Upgrade.LOCKOUT.get(i).name());
    }
    stops.addAll(List.of("unmarked", Upgrade.DROPPED, "undo " + Upgrade.CLAIMS.name()));
    return stops;
  }

  @ParameterizedTest
  @MethodSource("rollBackStops")
  void aRollBackResumesFromWhereverItStopped(String stop) throws Exception {
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(POPULATED));
    String name = populated(v8);
    String had = read(name, Snapshot.Layout.V8);
    Kept kept = kept(name);
    // With all of the schema of version 9, and none of the data
    assertThrows(IllegalStateException.class, () -> upgrade(name, stopAt(Upgrade.VARIANTS.name())).run());

    assertStoppedAt(assertThrows(RuntimeException.class, () -> upgrade(name, stopAt(stop)).rollBack()), stop);
    if (stop.equals("undo " + Upgrade.CLAIMS.name())) {
      // That was its last step
      var done = assertThrows(Upgrade.StoppedException.class, () -> upgrade(name).rollBack());
      assertTrue(done.getMessage().contains("no upgrade to roll back"), done.getMessage());
    } else {
      upgrade(name).rollBack();
    }
    assertVersion8(name, had);
    Database database = open(name);
    assertEquals(kept.history(), V8Database.history(database, false));
    assertEquals(kept.levels(), V8Database.recordingLevels(database));
    assertEquals(kept.launches(), V8Database.launchesBefore(database));
    assertEquals(0, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"));

    upgrade(name).run();
    assertVersion9(name);
    assertKept(name, kept, true);
  }

  /** What information_schema says of every table, but schema_upgrade: columns in order, indexes, foreign keys. */
  private List<String> schema(String name) {
    List<String> schema = new ArrayList<>();
    String mine = " WHERE table_schema = DATABASE() AND table_name <> 'schema_upgrade'";
    for (String sql :
        List.of(
            "SELECT 'table', table_name, engine, table_collation FROM information_schema.tables" + mine
                + " ORDER BY table_name",
            "SELECT 'column', table_name, ordinal_position, column_name, column_type, character_set_name, collation_name,"
                + " is_nullable, column_default, extra FROM information_schema.columns" + mine
                + " ORDER BY table_name, ordinal_position",
            "SELECT 'index', table_name, index_name, non_unique, seq_in_index, column_name, sub_part"
                + " FROM information_schema.statistics" + mine + " ORDER BY table_name, index_name, seq_in_index",
            "SELECT 'key', k.table_name, k.constraint_name, k.ordinal_position, k.column_name, k.referenced_table_name,"
                + " k.referenced_column_name, r.update_rule, r.delete_rule FROM information_schema.key_column_usage k"
                + " JOIN information_schema.referential_constraints r ON r.constraint_schema = k.table_schema"
                + " AND r.constraint_name = k.constraint_name AND r.table_name = k.table_name"
                + " WHERE k.table_schema = DATABASE() AND k.table_name <> 'schema_upgrade'"
                + " ORDER BY k.table_name, k.constraint_name, k.ordinal_position")) {
      V8Database.rows(open(name), sql).forEach(row -> schema.add(String.join(" | ", row)));
    }
    return schema;
  }

  /** An upgraded database has the tables a new installation has, and only schema_upgrade besides. */
  @Test
  void anUpgradedDatabaseHasTheTablesOfANewOne() throws Exception {
    String upgraded = populated(Snapshot.EMPTY.replacedBy(ImportFile.parse(POPULATED)));
    upgrade(upgraded).run();
    assertVersion9(upgraded);

    // Made as a new installation makes it
    String fresh = empty();
    assertEquals(Set.of(), tables(fresh));
    open(fresh).prepare(true).join();
    assertEquals(9, count(fresh, "SELECT version FROM schema_version"));

    List<String> difference = new ArrayList<>(tables(upgraded));
    difference.removeAll(tables(fresh));
    assertEquals(List.of("schema_upgrade"), difference);
    assertEquals(schema(fresh), schema(upgraded));
  }

  /**
   * Two at once: whether they meet before the mark or after it, one finishes, and the other changes nothing. One audit
   * entry, one revision.
   */
  @Test
  void ofTwoUpgradesOneFinishesAndTheOtherChangesNothing() throws Exception {
    for (String where : List.of(Upgrade.SET_UP, "eligible")) {
      String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
      Map<String, Map<String, Set<String>>> launches = V8Database.launchesBefore(open(name));
      CountDownLatch go = new CountDownLatch(1);
      CompletableFuture<Void> first;
      CompletableFuture<Void> second;
      if (where.equals(Upgrade.SET_UP)) {
        // Both before the mark, which only one can make
        CountDownLatch there = new CountDownLatch(2);
        first = CompletableFuture.runAsync(() -> upgrade(name, holdAt(where, there, go)).run());
        second = CompletableFuture.runAsync(() -> upgrade(name, holdAt(where, there, go)).run());
        await(there);
      } else {
        // One has marked the tables; the other resumes from that
        CountDownLatch marked = new CountDownLatch(1);
        CountDownLatch resumed = new CountDownLatch(1);
        first = CompletableFuture.runAsync(() -> upgrade(name, holdAt(where, marked, go)).run());
        await(marked);
        second = CompletableFuture.runAsync(() -> upgrade(name, holdAt(where, resumed, go)).run());
        await(resumed);
      }
      go.countDown();
      CompletableFuture.allOf(first, second).handle((x, e) -> null).join();
      String log = output.toString(StandardCharsets.UTF_8);
      assertTrue(first.isCompletedExceptionally() != second.isCompletedExceptionally(), where + ": " + log);
      stopped(first.isCompletedExceptionally() ? first : second);
      assertVersion9(name);
      assertEquals(launches, V8Database.launchesAfter(open(name)));
      assertEquals(1, count(name, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'UPGRADE'"), where);
      assertEquals(1, count(name, "SELECT COUNT(*) FROM configuration_revisions WHERE source = 'UPGRADE'"), where);
    }
  }

  /** An import of version 8 between preflight and the mark: the data stage migrates what's there then, and says so. */
  @Test
  void writesWhatIsThereOnceItHasTheTablesNotWhatPreflightSaw() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    open(name).unretried(c -> c.query("UPDATE configuration SET revision = 3").execute()).join();
    CountDownLatch there = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    var upgrade = CompletableFuture.runAsync(() -> upgrade(name, holdAt(Upgrade.SET_UP, there, go)).run());
    await(there);
    // Viewers may launch t now, as an import of version 8 would have written it
    open(name).transaction(db -> run(db,
            "UPDATE role_permissions SET launch = 'ALLOW', limits = NULL WHERE role_id = 'viewers' AND scope_id = 'tool:t'")
        .compose(x -> run(db,
            "INSERT INTO configuration_revisions (revision, revision_id, changed_at, source, user_id)"
                + " VALUES (4, ?, UTC_TIMESTAMP(3), 'IMPORT', NULL)", uuid(41)))
        .compose(x -> run(db, "UPDATE configuration SET revision = 4, revision_id = ?", uuid(41)))
        .mapEmpty()).join();
    Map<String, Map<String, Set<String>>> launches = V8Database.launchesBefore(open(name));
    assertEquals(Set.of("{}"), launches.get("CN=val").get("t"));
    go.countDown();
    upgrade.join();
    String log = output.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("The configuration changed after preflight, at revision 3. From revision 4:"), log);
    assertVersion9(name);
    assertEquals(launches, V8Database.launchesAfter(open(name)));
    assertEquals(5, count(name, "SELECT revision FROM configuration"));
    assertEquals(3, count(name, "SELECT preflight_revision FROM schema_upgrade"));
    assertEquals(5, count(name, "SELECT revision FROM schema_upgrade"));
  }

  /** How a gateway and an import of version 8 use the tables, and fail once the upgrade has renamed what they use. */
  private static final List<String> V8_IMPORT =
      List.of("SELECT launch, limits FROM role_permissions", "UPDATE role_permissions SET launch = launch, limits = limits");

  private void assertVersion8Fails(String name, String when) {
    assertThrows(CompletionException.class, () -> claimAsVersion8(name, "gateway-8"), when);
    for (String sql : V8_IMPORT) {
      assertThrows(CompletionException.class, () -> open(name).unretried(c -> c.query(sql).execute()).join(), when + ": " + sql);
    }
  }

  @Test
  void keepsOutGatewaysAndImportsOfVersion8() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    // On the tables of version 8, they work: a gateway checked the version, and claimed the database, then stopped
    assertEquals(8, count(name, "SELECT version FROM schema_version"));
    assertTrue(claimAsVersion8(name, "gateway-8"));
    for (String sql : V8_IMPORT) {
      open(name).unretried(c -> c.query(sql).execute()).join();
    }
    open(name).unretried(c -> c.query("DELETE FROM gateway_claims").execute()).join();

    // Stopped in the lockout, once both columns are renamed; and finished. One that checked the version before is kept
    // out as well: what it uses next fails
    assertThrows(IllegalStateException.class, () -> upgrade(name, stopAt(Upgrade.LIMITS.name())).run());
    assertVersion8Fails(name, "in the lockout");
    upgrade(name).run();
    assertVersion9(name);
    assertVersion8Fails(name, "upgraded");

    // A gateway of version 9 that checked the version, and then took the lease as the tables were marked again, refuses
    Database database = open(name);
    database.prepare(false).join();
    open(name).unretried(c -> c.query("UPDATE schema_version SET version = " + Database.UPGRADING).execute()).join();
    try {
      GatewayClaim claim = new GatewayClaim(database, "gateway", TIMES, () -> {});
      RuntimeException refused = assertThrows(RuntimeException.class, claim::take);
      String why = String.valueOf(refused.getMessage());
      assertTrue(why.contains("is being upgraded to version 9") && why.contains("Run the upgrade command to finish it"), why);
      assertEquals(0, count(name, "SELECT COUNT(*) FROM gateway_leases"), "It gave the lease back");
    } finally {
      open(name).unretried(c -> c.query("UPDATE schema_version SET version = 9").execute()).join();
    }
  }

  // ---------------------------------------------------------------------------------------------------- accounts

  private final List<String> accounts = new ArrayList<>();

  @AfterEach
  void dropAccounts() {
    if (!accounts.isEmpty()) {
      Database database = open(env("DATABASE", "terminalia"));
      for (String account : accounts) {
        database.unretried(c -> c.query("DROP USER IF EXISTS '" + account + "'@'%'").execute()).join();
      }
      database.close();
      accounts.clear();
    }
  }

  /** An account of its own, with a password. Skips the test if the test's account can't make one. */
  private String account(String prefix) {
    String account = prefix + ProcessHandle.current().pid() + "_" + NEXT.incrementAndGet();
    boolean allowed;
    try {
      open(env("DATABASE", "terminalia"))
          .unretried(c -> c.query("CREATE USER '" + account + "'@'%' IDENTIFIED BY '" + password(account) + "'").execute())
          .join();
      allowed = true;
    } catch (CompletionException e) {
      allowed = false;
    }
    assumeTrue(allowed, "The account may not create others");
    accounts.add(account);
    return account;
  }

  private static String password(String account) {
    return "pw-" + account;
  }

  private Database as(String account, String name) {
    Database database =
        new Database(
            new TerminaliaProperties.Database(
                List.of(env("HOST", "")), name, account, password(account), 4, false, false, Duration.ofSeconds(20)),
            Runnable::run);
    opened.add(database);
    return database;
  }

  private void grant(String sql) {
    open(env("DATABASE", "terminalia")).unretried(c -> c.query(sql).execute()).join();
  }

  /** As README had it for version 8: a gateway that saves people and roles in the Admin pages. */
  private void grantAsVersion8Readme(String name, String account) {
    String to = " TO '" + account + "'@'%'";
    grant("GRANT SELECT ON " + name + ".*" + to);
    for (String table : List.of("gateway_claims", "terminals", "recordings", "users", "user_roles", "roles")) {
      grant("GRANT INSERT, UPDATE, DELETE ON " + name + "." + table + to);
    }
    for (String table : List.of("recording_storage", "audit_events", "configuration_revisions", "configuration_changes")) {
      grant("GRANT INSERT ON " + name + "." + table + to);
    }
    grant("GRANT DELETE ON " + name + ".role_permissions" + to);
    grant("GRANT UPDATE ON " + name + ".configuration" + to);
  }

  /** And what README says to grant after the upgrade. */
  private void grantAfterTheUpgrade(String name, String account) {
    String to = " TO '" + account + "'@'%'";
    grant("GRANT INSERT, UPDATE, DELETE ON " + name + ".gateway_leases" + to);
    grant("GRANT DELETE ON " + name + ".launch_role_rules" + to);
  }

  /**
   * With README's grants of version 8, and those it names after the upgrade, the gateway's account claims the database,
   * reads what it may launch, and removes a role, with its launch rules.
   */
  private void assertTheGatewayWorks(String name, String gateway) throws Exception {
    Database database = as(gateway, name);
    database.prepare(false).join();
    GatewayClaim claim = new GatewayClaim(database, "gateway", TIMES, () -> {});
    claim.take();
    try {
      String bob = String.valueOf(scalar(name, "SELECT id FROM users WHERE cert_identity = 'CN=bob'"));
      assertFalse(new ToolStore(database).permitted(bob).join().isEmpty());
      assertTrue(count(name, "SELECT COUNT(*) FROM launch_role_rules WHERE role_id = 'viewers'") > 0);
      Configuration.State state = database.read(c -> Configuration.read(c)).join();
      new AdminWriter(database, "CN=bob")
          .save(
              new AdminWriter.Caller(bob, new Audit.Actor(bob, null, "127.0.0.1")), state.revision(),
              new RoleRemoval("viewers"), new AdminWriter.Confirmed(false, false, 0, true))
          .join();
      assertEquals(0, count(name, "SELECT COUNT(*) FROM launch_role_rules WHERE role_id = 'viewers'"));
      assertEquals(0, count(name, "SELECT COUNT(*) FROM roles WHERE id = 'viewers'"));
    } finally {
      claim.close();
    }
  }

  /** The test's account can see the gateway's grants on the claims table: preflight names them for the new one. */
  @Test
  void namesTheGrantsToMoveToTheRenamedTable() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    String gateway = account("terminalia_gw_");
    grantAsVersion8Readme(name, gateway);
    assumeTrue(
        count(name, "SELECT COUNT(*) FROM information_schema.table_privileges WHERE table_schema = DATABASE()"
            + " AND table_name = 'gateway_claims' AND grantee LIKE '%" + gateway + "%'") > 0,
        "The test's account can't see others' grants");
    upgrade(name).preview();
    String log = output.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("after the upgrade: GRANT DELETE, INSERT, UPDATE ON gateway_leases TO '" + gateway + "'@'%';"), log);
    upgrade(name).run();
    assertVersion9(name);
    grantAfterTheUpgrade(name, gateway);
    assertTheGatewayWorks(name, gateway);
  }

  /**
   * Run by an account that may change the tables, as README says, but can't see others' grants: preflight says to grant
   * them anyway. That account upgrades the tables.
   */
  @Test
  void saysToMoveTheGrantsItCantSee() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    String gateway = account("terminalia_gw_");
    grantAsVersion8Readme(name, gateway);
    String upgrader = account("terminalia_up_");
    grant("GRANT ALL PRIVILEGES ON " + name + ".* TO '" + upgrader + "'@'%'");
    Upgrade upgrade = new Upgrade(as(upgrader, name), out, TIMES, point -> {});
    upgrade.preview();
    String log = output.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("none that this account can see. If the gateway's account has some on gateway_claims, grant"
        + " the same on gateway_leases after the upgrade"), log);
    assertFalse(log.contains("ON gateway_leases TO"), log);
    new Upgrade(as(upgrader, name), out, TIMES, point -> {}).run();
    assertVersion9(name);
    grantAfterTheUpgrade(name, gateway);
    assertTheGatewayWorks(name, gateway);
  }

  // ---------------------------------------------------------------------------------------------------- revisions

  private String revision(String name) {
    return count(name, "SELECT revision FROM configuration") + "-" + scalar(name, "SELECT revision_id FROM configuration");
  }

  /**
   * After an upgrade that made a revision, the file of version 8 changes nothing: unversioned, or exported before with
   * its revision. One that would change something is refused, as its revision is out of date. After an upgrade that made
   * none, the same applies.
   */
  @Test
  void theSameConfigurationAgainIsCurrentAndAChangedExportIsOutOfDate() throws Exception {
    String name = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)));
    open(name).unretried(c -> c.query("UPDATE configuration SET revision = 3, revision_id = '" + uuid(51) + "'").execute())
        .join();
    String exported = "revision: " + revision(name) + "\n" + OLD;
    upgrade(name).run();
    assertVersion9(name);
    String upgraded = revision(name);
    assertTrue(upgraded.startsWith("4-"), upgraded);
    long versions = count(name, "SELECT COUNT(*) FROM tool_versions");
    ToolStore store = new ToolStore(open(name));
    for (String same : List.of(OLD, exported)) {
      ToolStore.Imported again = store.replaceAll(ImportFile.parse(same)).join();
      // Nothing to say: the import command says it's already current
      assertEquals(null, again.summary(), same);
      assertEquals(null, again.report(), same);
      assertEquals(upgraded, revision(name));
      assertEquals(versions, count(name, "SELECT COUNT(*) FROM tool_versions"));
    }
    String changed = exported.replace("{ certIdentity: CN=val, roles: [viewers, support] }", "{ certIdentity: CN=val, roles: [support] }");
    assertFalse(changed.equals(exported));
    var refused = assertThrows(CompletionException.class, () -> store.replaceAll(ImportFile.parse(changed)).join());
    assertTrue(String.valueOf(refused.getCause()).contains("the configuration has changed since revision 3-"),
        String.valueOf(refused.getCause()));
    assertEquals(upgraded, revision(name));

    // Nothing changed by the upgrade: its revision is still the export's, which applies
    String quiet = v8(Snapshot.EMPTY.replacedBy(ImportFile.parse(UNLAUNCHED)));
    open(quiet).unretried(c -> c.query("UPDATE configuration SET revision = 3, revision_id = '" + uuid(52) + "'").execute())
        .join();
    String quietExport = "revision: " + revision(quiet) + "\n" + UNLAUNCHED;
    upgrade(quiet).run();
    assertVersion9(quiet);
    assertEquals("3-" + uuid(52), revision(quiet));
    String quietChanged = quietExport.replace("{ certIdentity: CN=val, roles: [viewers, support] }", "{ certIdentity: CN=val, roles: [support] }");
    assertFalse(quietChanged.equals(quietExport));
    new ToolStore(open(quiet)).replaceAll(ImportFile.parse(quietChanged)).join();
    assertTrue(revision(quiet).startsWith("4-"), revision(quiet));
  }
}
