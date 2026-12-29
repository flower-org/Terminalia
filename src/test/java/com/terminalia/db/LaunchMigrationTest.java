package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.LaunchRules.Decision;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The migration of launch settings to rules and variants. What each case must come to is written out here, by hand, so
 * that a defect in the migration can't make the check of it agree.
 */
class LaunchMigrationTest {
  /** Support has the zone and a reporting-only grant of Verify backup; DBAs have the tool; viewers the zone. */
  private static final String SUPPORT =
      """
      roles:
        support:
          access:
            - { zone: general, launch: allow, othersRecordings: replay }
            - { tool: verify-backup, launch: allow, limits: { database: [reporting] }, ownRecordings: download }
        dbas: { access: [{ tool: verify-backup, launch: allow }] }
        viewers: { access: [{ zone: general, launch: allow }, { tool: purge, launch: none }] }
        ops: { access: [{ tool: sandbox, launch: allow }, { tool: purge, launch: allow, limits: { scope: [cache] } }] }
      users:
        - { certIdentity: sue@example.com, displayName: Sue, roles: [support] }
        - { certIdentity: dan@example.com, displayName: Dan, roles: [support, dbas] }
        - { certIdentity: val@example.com, displayName: Val, roles: [viewers] }
        - { certIdentity: oz@example.com, displayName: Oz, roles: [ops, viewers] }
      zones:
        general:
          name: General
          systems: { db: { name: Database } }
      tools:
        - id: verify-backup
          name: Verify backup
          zone: general
          system: db
          runAs: ops
          executable: /opt/verify
          args: ["{database}"]
          params:
            database: { type: enum, values: [orders, reporting] }
        - id: purge
          name: Purge
          zone: general
          runAs: ops
          executable: /opt/purge
          explicitLaunch: true
          args: ["{scope}"]
          params:
            scope: { type: enum, values: [cache, all] }
        - { id: sandbox, name: Sandbox, zone: general, backend: podman, runAs: sandbox, executable: /usr/bin/python3, container: { image: "localhost/python:3" } }
        - { id: restore, name: Restore, zone: general, system: db, runAs: ops, executable: /opt/restore }
      """;

  private static final Snapshot BEFORE = EffectiveAccessTest.stored(SUPPORT);
  private static final LaunchMigration.Result RESULT = LaunchMigration.migrate(BEFORE, Set.of());

  private static String user(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  private static boolean may(LaunchMigration.Result result, String tool, String identity) {
    Snapshot after = result.migrated();
    Snapshot.User user = after.users().get(identity);
    return after.rules()
        .decide(tool, LaunchMigration.place(after, tool), user.id(), user.roles())
        .allowed();
  }

  @Test
  void writesTheSettingsAsRules() {
    Map<String, Snapshot.Launch> launch = RESULT.migrated().launch();
    assertEquals(
        new Snapshot.Launch(null, 0, Map.of("support", "ALLOW", "viewers", "ALLOW"), 0, Map.of()),
        launch.get("zone:general"));
    // Support may launch Verify backup only within its limits: never otherwise, also not by the zone's
    assertEquals(
        new Snapshot.Launch(null, 0, Map.of("support", "DENY", "dbas", "ALLOW"), 0, Map.of()),
        launch.get("tool:verify-backup"));
    // Only its own grants count for Purge and the Podman tool, as before
    assertEquals(
        new Snapshot.Launch("DENY", 1, Map.of("viewers", "DENY", "ops", "DENY"), 1, Map.of()), launch.get("tool:purge"));
    assertEquals(new Snapshot.Launch("DENY", 1, Map.of("ops", "ALLOW"), 1, Map.of()), launch.get("tool:sandbox"));
    assertFalse(launch.containsKey("tool:restore"), "what only inherits has no rules");
    assertFalse(launch.containsKey("system:general/db"));
    assertEquals(List.of(), LaunchMigration.differences(BEFORE, RESULT));
  }

  @Test
  void makesAVariantForEachLimitedGrant() {
    assertEquals(
        List.of(
            new LaunchMigration.Made("purge-ops", "purge", "ops", Map.of("scope", new Limit(List.of("cache"), null, null)), false),
            new LaunchMigration.Made(
                "verify-backup-support", "verify-backup", "support",
                Map.of("database", new Limit(List.of("reporting"), null, null)), false)),
        RESULT.variants());
    Snapshot after = RESULT.migrated();
    assertEquals(new Snapshot.Variant("verify-backup", "support"), after.variants().get("verify-backup-support"));
    Tool variant = after.tool("verify-backup-support");
    assertEquals("Verify backup (support)", variant.name());
    assertEquals(Map.of("database", new Limit(List.of("reporting"), null, null)), CommandResolver.limits(variant));
    assertEquals(1, after.tools().get("verify-backup-support").version());
    assertEquals(
        new Snapshot.Scope("tool:verify-backup-support", "TOOL", "system:general/db", "Verify backup (support)", 0, null, null),
        after.scopes().get("tool:verify-backup-support"));
    // Only for support: nothing inherited reaches it
    assertEquals(
        new Snapshot.Launch("DENY", 1, Map.of("support", "ALLOW"), 1, Map.of()),
        after.launch().get("tool:verify-backup-support"));
  }

  /** Each person, as the text of Permission rules has it. */
  @Test
  void everyoneMayLaunchWhatTheyCould() {
    // Sue may launch Verify backup only for reporting: the variant, not the tool
    assertFalse(may(RESULT, "verify-backup", "sue@example.com"));
    assertTrue(may(RESULT, "verify-backup-support", "sue@example.com"));
    // Dan keeps full access through DBAs, and the variant too
    assertTrue(may(RESULT, "verify-backup", "dan@example.com"));
    assertTrue(may(RESULT, "verify-backup-support", "dan@example.com"));
    // Viewers have the zone, so the whole tool, but not the variant made for support
    assertTrue(may(RESULT, "verify-backup", "val@example.com"));
    assertFalse(may(RESULT, "verify-backup-support", "val@example.com"));
    assertTrue(may(RESULT, "restore", "val@example.com"));
    // The zone allows viewers, but Purge and the sandbox need their own grant
    assertFalse(may(RESULT, "purge", "val@example.com"));
    assertFalse(may(RESULT, "sandbox", "val@example.com"));
    assertTrue(may(RESULT, "sandbox", "oz@example.com"));
    assertFalse(may(RESULT, "purge", "oz@example.com"));
    assertTrue(may(RESULT, "purge-ops", "oz@example.com"));
  }

  @Test
  void keepsRecordingSettingsAndCopiesThemToVariants() {
    List<Snapshot.Permission> permissions = RESULT.migrated().permissions();
    assertTrue(permissions.stream().allMatch(p -> p.launch() == null && p.limits() == null));
    assertTrue(
        permissions.contains(new Snapshot.Permission("support", "zone:general", null, null, null, "REPLAY")));
    assertTrue(
        permissions.contains(new Snapshot.Permission("support", "tool:verify-backup", null, null, "DOWNLOAD", null)));
    assertTrue(
        permissions.contains(
            new Snapshot.Permission("support", "tool:verify-backup-support", null, null, "DOWNLOAD", null)));
    // What only launched is gone
    assertFalse(permissions.stream().anyMatch(p -> p.role().equals("dbas")));
  }

  /** Limits that allowed nothing, as the database may have them, deny now: no variant is made of them. */
  @Test
  void limitsThatAllowedNothingDeny() {
    List<Snapshot.Permission> damaged = new ArrayList<>(BEFORE.permissions());
    damaged.replaceAll(
        p -> p.scope().equals("tool:verify-backup") && p.role().equals("support")
            ? new Snapshot.Permission("support", p.scope(), "ALLOW", "{\"size\":{\"values\":[\"1\"]}}", p.own(), p.others())
            : p);
    damaged.add(new Snapshot.Permission("dbas", "zone:general", "ALLOW", "{\"database\":{\"values\":[\"orders\"]}}", null, null));
    Snapshot before = BEFORE.withAccess(damaged, Map.of());
    LaunchMigration.Result result = LaunchMigration.migrate(before, Set.of());
    assertEquals(List.of("purge"), result.variants().stream().map(LaunchMigration.Made::base).toList());
    assertEquals("DENY", result.migrated().launch().get("tool:verify-backup").roles().get("support"));
    assertEquals("DENY", result.migrated().launch().get("zone:general").roles().get("dbas"));
    assertTrue(result.notes().stream().anyMatch(n -> n.startsWith("Role support on tool:verify-backup had limits that allowed nothing")));
    assertTrue(result.notes().stream().noneMatch(n -> n.contains("\"1\"")), "no values");
    assertEquals(List.of(), LaunchMigration.differences(before, result));
    assertFalse(may(result, "verify-backup", "sue@example.com"));
  }

  /** The same grant migrated again keeps its variant, unchanged; one that's gone retires it. */
  @Test
  void findsItsVariantsAgain() {
    Snapshot after = RESULT.migrated();
    // As a file of version 1 would bring the old settings back
    Snapshot again = after.withAccess(BEFORE.permissions(), after.launch());
    LaunchMigration.Result second = LaunchMigration.migrate(again, Set.of());
    assertTrue(second.variants().stream().allMatch(LaunchMigration.Made::reused));
    assertEquals(after, second.migrated());

    List<Snapshot.Permission> withoutGrant = new ArrayList<>(BEFORE.permissions());
    withoutGrant.removeIf(p -> p.role().equals("support") && p.scope().equals("tool:verify-backup"));
    LaunchMigration.Result gone = LaunchMigration.migrate(after.withAccess(withoutGrant, after.launch()), Set.of());
    assertTrue(gone.migrated().scopes().get("tool:verify-backup-support").isRetired());
    assertTrue(gone.notes().contains("Variant verify-backup-support is retired: the grant it was made for has gone"));
    // Its rules stay with it, but a retired variant is history: what was taken away isn't found as allowed. Here
    // support is denied the tool instead, so nothing else gives Sue what the variant did
    List<Snapshot.Permission> denied = new ArrayList<>(BEFORE.permissions());
    denied.replaceAll(
        p -> p.role().equals("support") && p.scope().equals("tool:verify-backup")
            ? new Snapshot.Permission(p.role(), p.scope(), "NONE", null, p.own(), p.others())
            : p);
    Snapshot without = after.withAccess(denied, after.launch());
    LaunchMigration.Result retired = LaunchMigration.migrate(without, Set.of());
    assertEquals(
        "ALLOW", retired.migrated().launch().get("tool:verify-backup-support").roles().get("support"));
    assertTrue(retired.migrated().scopes().get("tool:verify-backup-support").isRetired());
    assertEquals(List.of(), LaunchMigration.differences(without, retired));
    // And when it comes back, it's the same one again
    LaunchMigration.Result back =
        LaunchMigration.migrate(gone.migrated().withAccess(BEFORE.permissions(), gone.migrated().launch()), Set.of());
    assertFalse(back.migrated().scopes().get("tool:verify-backup-support").isRetired());
    assertEquals(1, back.migrated().tools().get("verify-backup-support").version());
  }

  /** A variant made again has its base's recording settings, also when the base has none any more. */
  @Test
  void replacesTheRecordingSettingsOfAVariantMadeAgain() {
    Snapshot after = RESULT.migrated();
    List<Snapshot.Permission> withoutRecordings = new ArrayList<>(BEFORE.permissions());
    withoutRecordings.replaceAll(
        p -> p.role().equals("support") && p.scope().equals("tool:verify-backup")
            ? new Snapshot.Permission(p.role(), p.scope(), p.launch(), p.limits(), null, null)
            : p);
    // As an import of version 1 has it: the variant isn't in the file, so its permissions are still there
    after.permissions().stream().filter(p -> p.scope().equals("tool:verify-backup-support")).forEach(withoutRecordings::add);
    assertTrue(withoutRecordings.stream().anyMatch(p -> p.scope().equals("tool:verify-backup-support")));
    LaunchMigration.Result again = LaunchMigration.migrate(after.withAccess(withoutRecordings, after.launch()), Set.of());
    assertTrue(
        again.migrated().permissions().stream().noneMatch(p -> p.scope().equals("tool:verify-backup-support")),
        again.migrated().permissions().toString());
  }

  @Test
  void givesEachVariantAnIdOfItsOwn() {
    assertEquals("tool-role", LaunchMigration.variantId("tool", "role", Set.of()));
    assertEquals("tool-role-2", LaunchMigration.variantId("tool", "role", Set.of("tool-role")));
    assertEquals("tool-role-3", LaunchMigration.variantId("tool", "role", Set.of("tool-role", "tool-role-2")));
    String base = "b".repeat(64);
    String role = "r".repeat(64);
    String id = LaunchMigration.variantId(base, role, Set.of());
    assertEquals(64, id.length());
    assertTrue(id.matches("[a-z0-9][a-z0-9-]{0,63}"), id);
    assertEquals(id, LaunchMigration.variantId(base, role, Set.of()), "the same each time");
    assertNotEquals(id, LaunchMigration.variantId(base, "r".repeat(63) + "s", Set.of()));
    String next = LaunchMigration.variantId(base, role, Set.of(id));
    assertEquals(64, next.length());
    assertTrue(next.endsWith("-2"));
    // Of tools that were there once, even if retired: their ids are never given again
    Snapshot taken = RESULT.migrated();
    LaunchMigration.Result result = LaunchMigration.migrate(BEFORE, Set.of("verify-backup-support"));
    assertTrue(result.migrated().variants().containsKey("verify-backup-support-2"));
    assertTrue(taken.variants().containsKey("verify-backup-support"));
    assertEquals(255, LaunchMigration.name("n".repeat(250), "role").length());
  }

  // Migrations that are wrong in one way each, which the check must find

  private static Snapshot changed(Snapshot after, String scope, Snapshot.Launch launch) {
    Map<String, Snapshot.Launch> rules = new TreeMap<>(after.launch());
    rules.put(scope, launch);
    return after.withAccess(after.permissions(), rules);
  }

  private static List<String> differences(Snapshot wrong) {
    return LaunchMigration.differences(BEFORE, new LaunchMigration.Result(wrong, RESULT.variants(), RESULT.notes()));
  }

  @Test
  void findsAMissingDenyOnTheBase() {
    Snapshot wrong =
        changed(RESULT.migrated(), "tool:verify-backup", new Snapshot.Launch(null, 0, Map.of("dbas", "ALLOW"), 0, Map.of()));
    List<String> found = differences(wrong);
    assertTrue(
        found.contains("Tool verify-backup: user sue@example.com may launch it with any arguments now, but only with limits on database before"),
        found.toString());
  }

  @Test
  void findsAWrongLimit() {
    Snapshot after = RESULT.migrated();
    Tool base = BEFORE.tool("verify-backup");
    Tool wrong =
        com.terminalia.tool.Variants.derive(
            base, "verify-backup-support", "Verify backup (support)", null,
            Map.of("database", new Limit(List.of("orders"), null, null)));
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(after.tools());
    tools.put("verify-backup-support", new Snapshot.StoredTool("verify-backup-support", "tool:verify-backup-support", 1, Json.write(wrong)));
    List<String> found =
        differences(new Snapshot(after.users(), after.roles(), after.scopes(), tools, after.latestVersions(), after.permissions(), after.launch(), after.variants()));
    assertTrue(found.contains("Variant verify-backup-support doesn't narrow what role support's grant of verify-backup did"), found.toString());
  }

  /** A variant that would let a limited parameter be left out runs otherwise than its base. */
  @Test
  void findsADroppedOmissionRule() {
    Snapshot after = RESULT.migrated();
    Tool variant = after.tool("verify-backup-support");
    Tool.Param p = variant.params().get(0);
    Tool.Param optional =
        new Tool.Param(p.name(), p.label(), p.description(), p.type(), false, p.sensitive(), p.defaultValue(), p.min(), p.max(),
            p.maxLength(), p.pattern(), p.values(), p.allowLeadingDash(), true, true, p.suggestions(), null);
    Tool wrong = new Tool(variant.id(), variant.name(), variant.description(), variant.backend(), variant.host(),
        variant.runAs(), variant.executable(), variant.args(), variant.env(), variant.container(), List.of(optional),
        variant.recording(), variant.showCommand(), variant.explicitLaunch());
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(after.tools());
    tools.put(variant.id(), new Snapshot.StoredTool(variant.id(), "tool:" + variant.id(), 1, Json.write(wrong)));
    List<String> found =
        differences(new Snapshot(after.users(), after.roles(), after.scopes(), tools, after.latestVersions(), after.permissions(), after.launch(), after.variants()));
    assertTrue(found.contains("Variant verify-backup-support doesn't run what its base verify-backup runs"), found.toString());
    assertTrue(found.contains("Variant verify-backup-support doesn't narrow what role support's grant of verify-backup did"), found.toString());
  }

  @Test
  void findsAnotherRoleReachingAVariant() {
    // Without its replacement, the zone's grant for viewers reaches the variant
    Snapshot wrong =
        changed(RESULT.migrated(), "tool:verify-backup-support", new Snapshot.Launch("DENY", 0, Map.of("support", "ALLOW"), 1, Map.of()));
    List<String> found = differences(wrong);
    assertTrue(
        found.contains("Variant verify-backup-support: user val@example.com may launch it, but it's for exactly the members of role support"),
        found.toString());
  }

  @Test
  void findsAnExplicitLaunchWithoutItsReplacements() {
    Snapshot wrong =
        changed(RESULT.migrated(), "tool:sandbox", new Snapshot.Launch("DENY", 0, Map.of("ops", "ALLOW"), 1, Map.of()));
    List<String> found = differences(wrong);
    assertTrue(found.contains("Tool sandbox: user val@example.com may launch it with any arguments now, but never before"), found.toString());
    assertTrue(found.contains("Tool sandbox: someone with only role support may launch it with any arguments now, but never before"), found.toString());
  }

  /** Missing replacements are found also where nothing that's there now would get through them. */
  @Test
  void findsMissingReplacementsThatChangeNoDecisionYet() {
    // No user has a rule anywhere, so without the users' replacement every decision stays the same
    Snapshot variant =
        changed(RESULT.migrated(), "tool:verify-backup-support", new Snapshot.Launch("DENY", 1, Map.of("support", "ALLOW"), 0, Map.of()));
    List<String> found = differences(variant);
    assertEquals(
        List.of(
            "Variant verify-backup-support: its rules don't deny all, and replace those of roles with an Allow for support"
                + " only and those of users with none"),
        found);
    Snapshot sandbox =
        changed(RESULT.migrated(), "tool:sandbox", new Snapshot.Launch("DENY", 1, Map.of("ops", "ALLOW"), 0, Map.of()));
    assertEquals(
        List.of(
            "Tool sandbox needed its own grants, but its rules don't deny all, and replace those of roles with its own and"
                + " those of users with none"),
        differences(sandbox));
    // Nor would anything reach it without all: deny, as nothing allows all
    Snapshot purge =
        changed(RESULT.migrated(), "tool:purge", new Snapshot.Launch(null, 1, Map.of("viewers", "DENY", "ops", "DENY"), 1, Map.of()));
    assertEquals(1, differences(purge).size(), differences(purge).toString());
  }

  /**
   * Over configurations made up at random: each person may launch with rules and variants just what they could with
   * the settings of version 8.
   */
  @Test
  void keepsWhatEachMayLaunchWhateverTheSettings() {
    String yaml =
        """
        roles: { r1: {}, r2: {}, r3: {}, r4: {} }
        users:
          - { certIdentity: a@x, displayName: A, roles: [r1] }
          - { certIdentity: b@x, displayName: B, roles: [r1, r2] }
          - { certIdentity: c@x, displayName: C, roles: [r2, r3, r4] }
          - { certIdentity: d@x, displayName: D, roles: [], enabled: false }
          - { certIdentity: e@x, displayName: E, roles: [r3] }
        zones:
          z: { name: Z, systems: { s1: { name: S1 }, s2: { name: S2, retired: true } } }
        tools:
          - { id: t1, name: T1, zone: z, system: s1, runAs: ops, executable: /bin/t, args: ["{p}", "{n}"], params: { p: { type: enum, values: [a, b, c] }, n: { type: integer, min: 0, max: 9, default: 1 } } }
          - { id: t2, name: T2, zone: z, system: s1, runAs: ops, executable: /bin/t, explicitLaunch: true, args: ["{p}"], params: { p: { type: enum, values: [a, b, c] } } }
          - { id: t3, name: T3, zone: z, runAs: ops, executable: /bin/t, args: ["{p}"], params: { p: { type: enum, values: [a, b, c] } } }
          - { id: t4, name: T4, zone: z, system: s2, runAs: ops, executable: /bin/t, retired: true, args: ["{p}"], params: { p: { type: enum, values: [a, b, c] } } }
        """;
    Snapshot base = EffectiveAccessTest.stored(yaml);
    List<String> roles = List.of("r1", "r2", "r3", "r4");
    List<String> scopes =
        List.of("zone:z", "system:z/s1", "system:z/s2", "tool:t1", "tool:t2", "tool:t3", "tool:t4");
    Random random = new Random(7);
    int variants = 0;
    for (int run = 0; run < 400; run++) {
      List<Snapshot.Permission> permissions = new ArrayList<>();
      for (String role : roles) {
        for (String scope : scopes) {
          int pick = random.nextInt(6);
          String limits = null;
          String launch =
              switch (pick) {
                case 0, 1 -> null;
                case 2 -> "NONE";
                case 3, 4 -> "ALLOW";
                default -> {
                  // Also on a zone or system, where limits allowed nothing
                  limits = limits(random);
                  yield "ALLOW";
                }
              };
          if (launch != null) {
            permissions.add(new Snapshot.Permission(role, scope, launch, limits, null, null));
          }
        }
      }
      Snapshot before = base.withAccess(permissions, Map.of());
      LaunchMigration.Result result = LaunchMigration.migrate(before, Set.of());
      variants += result.variants().size();
      assertEquals(List.of(), LaunchMigration.differences(before, result), permissions.toString());
    }
    assertTrue(variants > 100, variants + " variants");
  }

  private static String limits(Random random) {
    Map<String, Object> limits = new HashMap<>();
    List<String> values = new ArrayList<>();
    for (String value : List.of("a", "b", "c")) {
      if (random.nextBoolean()) {
        values.add(value);
      }
    }
    if (values.isEmpty()) {
      values.add("b");
    }
    limits.put("p", Map.of("values", values));
    if (random.nextInt(3) == 0) {
      limits.put("n", Map.of("min", 2, "max", 5));
    }
    return Json.write(limits);
  }

  @Test
  void decidesWithTheNewRulesAsTheGatewayWillReadThem() {
    LaunchRules rules = RESULT.migrated().rules();
    assertEquals(Decision.DENY, rules.block("tool:purge").all());
    assertTrue(rules.block("tool:purge").rolesReplace());
    ToolPath at = LaunchMigration.place(RESULT.migrated(), "restore");
    assertTrue(rules.decide("restore", at, user(BEFORE, "val@example.com"), Set.of("viewers")).allowed());
  }
}
