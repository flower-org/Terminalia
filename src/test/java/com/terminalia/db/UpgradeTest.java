package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.SchemaFacts.Fact;
import com.terminalia.db.SchemaFacts.State;
import com.terminalia.db.SchemaFacts.Step;
import com.terminalia.tool.ImportFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** What the upgrade decides without a database: GatewayIT runs it against one. */
class UpgradeTest {
  private static Map<String, Fact> facts(List<Fact> facts) {
    Map<String, Fact> map = new TreeMap<>();
    facts.forEach(fact -> map.put(fact.key(), fact));
    return map;
  }

  private static List<Fact> with(List<Fact> facts, Fact... more) {
    List<Fact> all = new ArrayList<>(facts);
    all.addAll(List.of(more));
    return all;
  }

  @Test
  void runsAStepOnlyIfTheTablesAreAsBeforeIt() {
    Fact other = SchemaFacts.column("role_permissions", "own_recordings", "varchar(8)", "ascii", "ascii_bin", true, null);
    // The collation of a text column is the server's
    Fact limits = SchemaFacts.column("role_permissions", "limits", "text", "utf8mb4", "utf8mb4_uca1400_ai_ci", true, null);
    Fact renamed =
        SchemaFacts.column("role_permissions", "limits_v8", "text", "utf8mb4", "utf8mb4_0900_ai_ci", true, null);
    assertEquals(State.BEFORE, Upgrade.LIMITS.state(facts(List.of(other, limits))));
    assertEquals(State.AFTER, Upgrade.LIMITS.state(facts(List.of(other, renamed))));
    // Both, neither, or another type: it doesn't guess
    assertEquals(State.NEITHER, Upgrade.LIMITS.state(facts(List.of(limits, renamed))));
    assertEquals(State.NEITHER, Upgrade.LIMITS.state(facts(List.of(other))));
    Fact wrong = SchemaFacts.column("role_permissions", "limits", "mediumtext", "utf8mb4", "x", true, null);
    assertEquals(State.NEITHER, Upgrade.LIMITS.state(facts(List.of(wrong))));
    String difference = Upgrade.LIMITS.difference(facts(List.of(wrong)));
    assertTrue(difference.contains("expected COLUMN role_permissions.limits") && difference.contains("mediumtext"),
        difference);
  }

  @Test
  void aStepThatAddsIsBeforeOnlyIfNoneOfItIsThere() {
    List<Fact> after = Upgrade.SCOPES.after();
    assertEquals(State.BEFORE, Upgrade.SCOPES.state(facts(List.of())));
    assertEquals(State.AFTER, Upgrade.SCOPES.state(facts(after)));
    // Half of it, which an atomic statement never leaves, or a column of another definition
    assertEquals(State.NEITHER, Upgrade.SCOPES.state(facts(after.subList(0, 1))));
    List<Fact> nullable = new ArrayList<>(after);
    nullable.set(1, SchemaFacts.column("scopes", "roles_replace", "tinyint(1)", null, null, true, "0"));
    assertEquals(State.NEITHER, Upgrade.SCOPES.state(facts(nullable)));
    // A table, with its indexes and foreign keys
    assertEquals(State.AFTER, Upgrade.ROLE_RULES.state(facts(Upgrade.ROLE_RULES.after())));
    List<Fact> withoutKey = new ArrayList<>(Upgrade.ROLE_RULES.after());
    withoutKey.removeIf(fact -> fact.kind().equals("FOREIGN_KEY") && fact.name().equals("role_id"));
    assertEquals(State.NEITHER, Upgrade.ROLE_RULES.state(facts(withoutKey)));
    // Undone, it's the other way round
    Step undo = Upgrade.SCOPES.undone("ALTER TABLE scopes DROP COLUMN launch_all");
    assertEquals(State.BEFORE, undo.state(facts(after)));
    assertEquals(State.AFTER, undo.state(facts(List.of())));
    // Dropping what was renamed
    assertEquals(State.BEFORE, Upgrade.DROP_LAUNCH.state(facts(Upgrade.LAUNCH.after())));
    assertEquals(State.AFTER, Upgrade.DROP_LAUNCH.state(facts(List.of())));
    // Without launch_v8, it's done: cleanup checks that the column of version 8 isn't there either
  }

  @Test
  void readsDefaultsAsBothServersWriteThem() {
    assertNull(SchemaFacts.defaultValue(null));
    assertNull(SchemaFacts.defaultValue("NULL"));
    assertEquals("0", SchemaFacts.defaultValue("0"));
    assertEquals("x", SchemaFacts.defaultValue("'x'"));
    assertEquals(State.AFTER,
        Upgrade.SCOPES.state(facts(with(List.of(),
            SchemaFacts.column("scopes", "launch_all", "varchar(8)", "ascii", "ascii_bin", true,
                SchemaFacts.defaultValue("NULL")),
            SchemaFacts.column("scopes", "roles_replace", "tinyint(1)", null, null, false, SchemaFacts.defaultValue("0")),
            SchemaFacts.column("scopes", "users_replace", "tinyint(1)", null, null, false, SchemaFacts.defaultValue("0"))))));
  }

  @Test
  void needsAServerThatChangesTablesAtomically() {
    assertNull(Upgrade.unsupported("11.4.5-MariaDB-ubu2404"));
    assertNull(Upgrade.unsupported("10.6.1-MariaDB"));
    assertNull(Upgrade.unsupported("10.11.9-MariaDB-log"));
    assertNull(Upgrade.unsupported("8.4.13"));
    assertNull(Upgrade.unsupported("8.0.36-28"));
    assertNotNull(Upgrade.unsupported("10.6.0-MariaDB"));
    assertNotNull(Upgrade.unsupported("10.5.27-MariaDB"));
    assertTrue(Upgrade.unsupported("10.5.27-MariaDB").contains("10.6.1"));
    assertNotNull(Upgrade.unsupported("5.7.44"));
    assertNotNull(Upgrade.unsupported("something"));
  }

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

  /** As the validation stage reads it: rows without a recording setting left out, variants by base and role. */
  private static Snapshot asRead(Snapshot written) {
    return new Snapshot(
        written.users(), written.roles(), written.scopes(), written.tools(), written.latestVersions(),
        written.permissions().stream().filter(p -> p.own() != null || p.others() != null).toList(), written.launch(),
        written.variants());
  }

  @Test
  void validatesWhatWasWrittenAgainstTheSettingsOfVersion8() {
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD));
    LaunchMigration.Result migration = LaunchMigration.migrate(v8, Set.of());
    Snapshot after = asRead(migration.migrated());
    assertEquals(Set.of("t-support"), after.variants().keySet());
    // The rows of role_permissions, as they are with their launch settings still in them, and copies for variants
    List<Snapshot.Permission> v8Rows = new ArrayList<>(v8.permissions());
    after.permissions().stream().filter(p -> p.scope().equals("tool:t-support")).forEach(v8Rows::add);
    assertEquals(List.of(), Upgrade.validation(v8Rows, after));

    // A rule that lets someone else in
    Map<String, Snapshot.Launch> launch = new TreeMap<>(after.launch());
    launch.put("tool:t-support", new Snapshot.Launch("ALLOW", 1, Map.of("support", "ALLOW"), 1, Map.of()));
    Snapshot wider =
        new Snapshot(after.users(), after.roles(), after.scopes(), after.tools(), after.latestVersions(),
            after.permissions(), launch, after.variants());
    assertTrue(!Upgrade.validation(v8Rows, wider).isEmpty());
    // A grant that's lost
    launch = new TreeMap<>(after.launch());
    launch.put("tool:purge", new Snapshot.Launch("DENY", 1, Map.of(), 1, Map.of()));
    Snapshot narrower =
        new Snapshot(after.users(), after.roles(), after.scopes(), after.tools(), after.latestVersions(),
            after.permissions(), launch, after.variants());
    assertTrue(Upgrade.validation(v8Rows, narrower).toString().contains("Tool purge: user CN=bob may launch it"),
        Upgrade.validation(v8Rows, narrower).toString());
    // A variant the upgrade doesn't make
    Map<String, Snapshot.Variant> variants = new TreeMap<>(after.variants());
    variants.put("t-support", new Snapshot.Variant("t", null));
    Snapshot unmade =
        new Snapshot(after.users(), after.roles(), after.scopes(), after.tools(), after.latestVersions(),
            after.permissions(), after.launch(), variants);
    assertTrue(Upgrade.validation(v8Rows, unmade).toString().contains("wasn't made by the upgrade"));
    // The settings of version 8 changed since: what was written no longer matches them
    List<Snapshot.Permission> changed = new ArrayList<>();
    for (Snapshot.Permission p : v8Rows) {
      changed.add(p.scope().equals("tool:purge")
          ? new Snapshot.Permission(p.role(), p.scope(), null, null, p.own(), p.others()) : p);
    }
    assertTrue(!Upgrade.validation(changed, after).isEmpty());
  }

  /**
   * Without launch settings, the migration changes nothing, and the data stage makes no revision: an export of before the
   * upgrade still applies. See docs/PLAN-4.8a.md#writer-protections.
   */
  @Test
  void changesNoConfigurationWithoutLaunchSettings() {
    assertEquals(List.of(), Configuration.changes(Snapshot.EMPTY.items(),
        LaunchMigration.migrate(Snapshot.EMPTY, Set.of()).migrated().items()));
    String unlaunched =
        OLD.replace("launch: allow, ", "").replace("launch: none, ", "")
            .replace("{ tool: t, limits: { service: [billing] } }", "{ tool: t, ownRecordings: replay }")
            .replace("{ tool: purge, launch: allow }", "{ tool: purge, othersRecordings: download }");
    // Its explicitLaunch is a launch setting too: it keeps the zone's grants from purge, which a rule of its own does now
    assertTrue(!Configuration.changes(Snapshot.EMPTY.replacedBy(ImportFile.parse(unlaunched)).items(),
        LaunchMigration.migrate(Snapshot.EMPTY.replacedBy(ImportFile.parse(unlaunched)), Set.of()).migrated().items())
            .isEmpty());
    unlaunched = unlaunched.replace(", explicitLaunch: true", "");
    assertTrue(!unlaunched.contains("aunch") && !unlaunched.contains("limits"), unlaunched);
    Snapshot v8 = Snapshot.EMPTY.replacedBy(ImportFile.parse(unlaunched));
    assertTrue(v8.permissions().size() >= 3, v8.permissions().toString());
    LaunchMigration.Result migration = LaunchMigration.migrate(v8, Set.of());
    assertEquals(List.of(), migration.variants());
    assertEquals(List.of(), LaunchMigration.differences(v8, migration));
    assertEquals(List.of(), Configuration.changes(v8.items(), migration.migrated().items()));
    // With one, it changes: the data stage makes its one revision
    assertTrue(!Configuration.changes(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)).items(),
        LaunchMigration.migrate(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)), Set.of()).migrated().items()).isEmpty());
  }

  /** An upgrade, or a roll-back, may be interrupted between the two renamings of the lockout. */
  @Test
  void readsEachLaunchColumnByTheNameItHasNow() {
    for (boolean launch : List.of(false, true)) {
      for (boolean limits : List.of(false, true)) {
        Snapshot.Layout layout = Snapshot.Layout.v8(launch, limits);
        assertEquals(launch ? "launch_v8" : "launch", layout.launch(), layout.name());
        assertEquals(limits ? "limits_v8" : "limits", layout.limits(), layout.name());
      }
    }
  }

  /** What upgrade --preview prints is what README says, step by step. */
  @Test
  void printsTheProcedureReadmeHas() throws Exception {
    String readme = java.nio.file.Files.readString(java.nio.file.Path.of("README.md")).replace("`", "");
    List<String> steps = Upgrade.PROCEDURE.lines().map(String::strip).filter(line -> line.matches("\\d\\. .*")).toList();
    assertEquals(6, steps.size(), Upgrade.PROCEDURE);
    for (String step : steps) {
      assertTrue(readme.contains("\n" + step + "\n"), step);
    }
  }
}
