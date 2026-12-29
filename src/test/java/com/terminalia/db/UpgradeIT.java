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
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
    String schema;
    try (InputStream in = UpgradeIT.class.getResourceAsStream("terminalia-schema-v8.sql")) {
      schema = new String(java.util.Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
    }
    Database database = open(name);
    for (String statement : schema.replaceAll("(?m)^\\s*--.*$", "").split(";", -1)) {
      if (!statement.isBlank()) {
        database.unretried(c -> c.query(statement).execute()).join();
      }
    }
    return name;
  }

  /** A database of version 8 with what {@code v8} has, written as version 8 wrote it. */
  private String v8(Snapshot v8) throws IOException {
    String name = v8();
    open(name).transaction(db -> write(db, v8)).join();
    return name;
  }

  private static Future<Void> write(SqlClient db, Snapshot v8) {
    var now = Database.utc(Instant.now());
    Future<?> done = Future.succeededFuture();
    for (Snapshot.Role role : v8.roles().values()) {
      done = done.compose(x -> run(db, "INSERT INTO roles (id, description, manage_terminals, admin) VALUES (?, ?, ?, ?)",
          role.id(), role.description(), role.manageTerminals(), role.admin()));
    }
    for (Snapshot.User user : v8.users().values()) {
      done = done.compose(x -> run(db,
          "INSERT INTO users (id, cert_identity, display_name, enabled, created_at) VALUES (?, ?, ?, ?, ?)",
          user.id(), user.certIdentity(), user.displayName(), user.enabled(), now));
      for (String role : user.roles()) {
        done = done.compose(x -> run(db, "INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user.id(), role));
      }
    }
    // Parents first
    List<Snapshot.Scope> scopes = new ArrayList<>(v8.scopes().values());
    scopes.sort(Comparator.comparingInt(scope -> depth(v8, scope)));
    for (Snapshot.Scope s : scopes) {
      done = done.compose(x -> run(db,
          "INSERT INTO scopes (id, kind, parent_id, name, retired, recording_optional, own_replay)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?)",
          s.id(), s.kind(), s.parent(), s.name(), s.retired(), s.recordingOptional(), s.ownReplay()));
    }
    for (Snapshot.StoredTool tool : v8.tools().values()) {
      done = done.compose(x -> run(db,
              "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES (?, ?, ?, ?)",
              tool.id(), tool.version(), tool.definition(), now))
          .compose(x -> run(db, "INSERT INTO tools (id, scope_id, version, updated_at) VALUES (?, ?, ?, ?)",
              tool.id(), tool.scope(), tool.version(), now));
    }
    for (Snapshot.Permission p : v8.permissions()) {
      done = done.compose(x -> run(db,
          "INSERT INTO role_permissions (role_id, scope_id, launch, limits, own_recordings, others_recordings)"
              + " VALUES (?, ?, ?, ?, ?, ?)",
          p.role(), p.scope(), p.launch(), p.limits(), p.own(), p.others()));
    }
    return done.mapEmpty();
  }

  private static int depth(Snapshot snapshot, Snapshot.Scope scope) {
    int depth = 0;
    for (String parent = scope.parent(); parent != null; parent = snapshot.scopes().get(parent).parent()) {
      depth++;
    }
    return depth;
  }

  private static Future<?> run(SqlClient db, String sql, @Nullable Object... values) {
    return db.preparedQuery(sql).execute(Tuple.from(values));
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
}
