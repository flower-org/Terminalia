package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.EffectiveAccess.Kind;
import com.terminalia.db.EffectiveAccess.Launch;
import com.terminalia.db.EffectiveAccess.LaunchSource;
import com.terminalia.db.EffectiveAccess.Scope;
import com.terminalia.db.EffectiveAccess.ShownLimit;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.Limit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** What the People page says of Bob, and why. Without a database. */
class EffectiveAccessTest {
  /**
   * Support sees others' recordings, and launches what's in system b5, but not Restore backup, and Verify backup only for
   * reporting, as a variant; ops launches all of Verify backup. Purge and the Podman sandbox let nobody in.
   */
  static final String FILE =
      """
      format: 3
      roles:
        support: { reviewer: true }
        ops: {}
        admins: { admin: true }
        managers: { manageTerminals: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support, ops] }
        - { certIdentity: alice@example.com, displayName: Alice, roles: [managers] }
        - { certIdentity: carol@example.com, displayName: Carol, roles: [admins], enabled: false }
      zones:
        b:
          name: Production
          systems: { b5: { name: Recovery, launch: { roles: { rules: { support: allow } } } } }
        c: { name: Other }
      tools:
        - id: verify-backup
          name: Verify backup
          zone: b
          system: b5
          runAs: ops
          executable: /opt/verify
          args: ["{database}", "{token}"]
          params:
            database: { type: enum, values: [orders, reporting] }
            token: { type: string, sensitive: true }
          launch: { roles: { rules: { ops: allow, support: deny } } }
        - id: verify-backup-support
          name: Verify backup (support)
          zone: b
          system: b5
          variantOf: verify-backup
          limits: { database: [reporting] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - id: restore-backup
          name: Restore backup
          zone: b
          system: b5
          runAs: ops
          executable: /opt/restore
          launch: { roles: { rules: { support: deny } } }
        - id: purge
          name: Purge
          zone: b
          system: b5
          runAs: ops
          executable: /opt/purge
          launch: { all: deny, roles: { mode: replace }, users: { mode: replace } }
        - id: sandbox
          name: Sandbox
          zone: b
          system: b5
          backend: podman
          runAs: sandbox
          executable: /usr/bin/python3
          container: { image: "localhost/python:3" }
          launch: { all: deny, roles: { mode: replace }, users: { mode: replace } }
        - { id: old-restore, name: Old restore, zone: b, system: b5, runAs: ops, executable: /opt/old, retired: true }
        - { id: elsewhere, name: Elsewhere, zone: c, runAs: ops, executable: /bin/true }
      """;

  /** As an import stores the file. */
  static Snapshot stored(String yaml) {
    return Snapshot.EMPTY.replacedBy(ImportFile.parse(yaml));
  }

  private static EffectiveAccess.Details bob(Snapshot snapshot, String admin) {
    String id = snapshot.users().get("bob@example.com").id();
    return EffectiveAccess.of(snapshot, id, admin).orElseThrow();
  }

  private static Launch launch(EffectiveAccess.Details details, String tool) {
    return details.launches().stream().filter(l -> l.tool().id().equals(tool)).findFirst().orElseThrow();
  }

  private static Launch launch(Snapshot snapshot, String identity, String tool) {
    return EffectiveAccess.of(snapshot, snapshot.users().get(identity).id(), null).orElseThrow().launches().stream()
        .filter(l -> l.tool().id().equals(tool))
        .findFirst()
        .orElseThrow(() -> new AssertionError(identity + " has nothing about " + tool));
  }

  private static boolean listed(Snapshot snapshot, String identity, String tool) {
    return EffectiveAccess.of(snapshot, snapshot.users().get(identity).id(), null).orElseThrow().launches().stream()
        .anyMatch(l -> l.tool().id().equals(tool));
  }

  @Test
  void explainsEachLaunchWithTheRulesThatDecide() {
    Snapshot snapshot = LaunchFixture.snapshot();
    // Support's Allow on zone a, inherited by purge
    Launch purge = launch(snapshot, "CN=bob", "purge");
    assertTrue(purge.allowed());
    assertEquals(LaunchRules.Tier.ROLE, purge.decidedBy());
    assertEquals(
        List.of(new LaunchSource(LaunchRules.Tier.ROLE, "support", LaunchRules.Decision.ALLOW,
            new Scope(Kind.ZONE, "a", "a", null, "A", false), true)),
        purge.sources());
    // Sam's own Allow on the tool, which replaced the roles' rules it inherits
    Launch t = launch(snapshot, "CN=sam", "t");
    assertTrue(t.allowed());
    assertEquals(LaunchRules.Tier.USER, t.decidedBy());
    assertEquals(
        List.of(new LaunchSource(LaunchRules.Tier.USER, null, LaunchRules.Decision.ALLOW,
            new Scope(Kind.TOOL, "t", "a", "s", "t", false), false)),
        t.sources());
    assertNull(t.variant());
    // Eve has no role, only her own rules
    assertTrue(launch(snapshot, "CN=eve", "t").allowed());
    assertTrue(launch(snapshot, "CN=eve", "mine").allowed());
    // The rule for all
    Launch open = launch(snapshot, "CN=bob", "open");
    assertTrue(open.allowed());
    assertEquals(LaunchRules.Tier.ALL, open.decidedBy());
    assertNull(open.sources().get(0).role());
    // A variant, with what it narrows its base to
    Launch billing = launch(snapshot, "CN=bob", "t-billing");
    assertTrue(billing.allowed());
    assertEquals(
        new EffectiveAccess.Variant(new Scope(Kind.TOOL, "t", "a", "s", "t", false),
            List.of(new ShownLimit("service", false, List.of("billing"), null, null))),
        billing.variant());
  }

  /** Denials by their own rule or their roles', which are theirs; not by the rule for all, or by default. */
  @Test
  void explainsOnlyTheirOwnDenials() {
    Snapshot snapshot = LaunchFixture.snapshot();
    // Val's viewers deny on b, though all may launch there: support says nothing there
    Launch open = launch(snapshot, "CN=val", "open");
    assertFalse(open.allowed());
    assertEquals(LaunchRules.Tier.ROLE, open.decidedBy());
    assertEquals("viewers", open.sources().get(0).role());
    assertEquals(LaunchRules.Decision.DENY, open.sources().get(0).decision());
    // Eve's own Deny on b
    assertEquals(LaunchRules.Tier.USER, launch(snapshot, "CN=eve", "open").decidedBy());
    assertFalse(launch(snapshot, "CN=eve", "open").allowed());
    // Zone a denies all: sam's ops allow only on system s
    assertFalse(listed(snapshot, "CN=sam", "purge"));
    assertTrue(launch(snapshot, "CN=sam", "sweep").allowed());
    // t takes away the roles' rules it inherits: bob falls through to zone a's Deny for all
    assertFalse(listed(snapshot, "CN=bob", "t"));
  }

  /**
   * What the gateway does with them, as {@code ToolStore} reads the rules: those allowed are just those it lets each
   * person launch, and what ImportPlan and the previews count.
   */
  @Test
  void agreesWithWhatTheGatewayAllows() {
    for (Snapshot snapshot : List.of(LaunchFixture.snapshot(), stored(FILE))) {
      for (Snapshot.User user : snapshot.users().values()) {
        List<ToolStore.RuleRow> rows = LaunchFixture.ruleRows(snapshot, user);
        LaunchRules rules = ToolStore.rules(rows);
        java.util.Set<String> allowed = new java.util.TreeSet<>();
        for (var tool : LaunchFixture.paths(snapshot).entrySet()) {
          boolean gateway =
              rules.decide(tool.getKey(), tool.getValue(), user.id(), ToolStore.roles(rows)).allowed()
                  && ToolAccess.problems(snapshot.tool(tool.getKey()), true).isEmpty();
          if (gateway) {
            allowed.add(tool.getKey());
          }
        }
        EffectiveAccess.Details details = EffectiveAccess.of(snapshot, user.id(), null).orElseThrow();
        java.util.Set<String> shown = new java.util.TreeSet<>();
        details.launches().stream().filter(Launch::allowed).forEach(l -> shown.add(l.tool().id()));
        assertEquals(allowed, shown, user.certIdentity());
        // Without the settings naming them, who's disabled launches nothing
        assertEquals(user.enabled() == 1 ? allowed : java.util.Set.of(),
            EffectiveAccess.launchable(snapshot, user, null), user.certIdentity());
      }
    }
  }

  /**
   * The kind, and what gives it: support's settings for others' recordings made it a reviewer as the file was read,
   * and the admin role is an admin. Being the admin the settings name gives no kind.
   */
  @Test
  void saysWhatKindSomeoneIsAndWhy() {
    Snapshot snapshot = stored(FILE);
    EffectiveAccess.Person bob = bob(snapshot, null).person();
    assertEquals(RecordingAccess.Kind.REVIEWER, bob.kind());
    assertEquals(List.of("support"), bob.kindRoles());
    EffectiveAccess.Person carol =
        EffectiveAccess.of(snapshot, snapshot.users().get("carol@example.com").id(), null).orElseThrow().person();
    assertEquals(RecordingAccess.Kind.ADMIN, carol.kind());
    assertEquals(List.of("admins"), carol.kindRoles());
    EffectiveAccess.Person alice =
        EffectiveAccess.of(snapshot, snapshot.users().get("alice@example.com").id(), "alice@example.com")
            .orElseThrow()
            .person();
    assertTrue(alice.admin());
    assertEquals(RecordingAccess.Kind.USER, alice.kind());
    assertEquals(List.of(), alice.kindRoles());
  }

  @Test
  void tellsAdminFromManagingTerminals() {
    Snapshot snapshot = stored(FILE);
    List<EffectiveAccess.Person> people = EffectiveAccess.people(snapshot, "carol@example.com");
    assertEquals(List.of("Alice", "Bob", "Carol"), people.stream().map(EffectiveAccess.Person::displayName).toList());
    EffectiveAccess.Person alice = people.get(0);
    assertFalse(alice.admin());
    assertTrue(alice.manageTerminals());
    assertEquals(List.of("managers"), alice.manageRoles());
    // Disabled, but named in the settings: an admin who may sign in, through the role and the settings
    EffectiveAccess.Person carol = people.get(2);
    assertFalse(carol.enabled());
    assertTrue(carol.signsIn() && carol.recoveryAdmin() && carol.admin());
    assertEquals(List.of("admins"), carol.adminRoles());
    assertFalse(carol.manageTerminals());

    carol = EffectiveAccess.people(snapshot, null).get(2);
    assertFalse(carol.signsIn() || carol.recoveryAdmin());
    assertTrue(carol.admin());
    // The settings alone make an admin, without a role
    EffectiveAccess.Person bob = bob(snapshot, "bob@example.com").person();
    assertTrue(bob.admin() && bob.recoveryAdmin());
    assertEquals(List.of(), bob.adminRoles());
  }

  /** Stored, though the import refuses it: a variant that limits a sensitive parameter. */
  @Test
  void neverShowsLimitsOfSensitiveParameters() {
    Snapshot snapshot = stored(FILE);
    assertTrue(snapshot.variants().containsKey("verify-backup-support"), snapshot.variants().toString());
    Snapshot damaged =
        defined(snapshot, "verify-backup-support", d -> {
          for (var param : d.get("params")) {
            if (param.get("name").asString().equals("token")) {
              ((ObjectNode) param).set("limit", Json.MAPPER.valueToTree(new Limit(List.of("dummy-secret"), null, null)));
            }
          }
        });
    EffectiveAccess.Details bob = bob(damaged, null);
    Launch variant = launch(bob, "verify-backup-support");
    assertTrue(variant.variant().limits().contains(new ShownLimit("token", true, null, null, null)),
        variant.toString());
    String all = Json.write(bob);
    assertFalse(all.contains("dummy-secret"), all);
  }

  private static Snapshot with(
      Snapshot snapshot, java.util.function.UnaryOperator<Map<String, Snapshot.StoredTool>> tools,
      java.util.function.UnaryOperator<Map<String, Snapshot.Scope>> scopes) {
    return new Snapshot(
        snapshot.users(), snapshot.roles(), scopes.apply(new java.util.TreeMap<>(snapshot.scopes())),
        tools.apply(new java.util.TreeMap<>(snapshot.tools())), snapshot.latestVersions(), snapshot.launch(),
        snapshot.variants());
  }

  /** Its stored definition, changed. */
  private static Snapshot defined(Snapshot snapshot, String id, java.util.function.Consumer<ObjectNode> change) {
    return with(
        snapshot,
        tools -> {
          Snapshot.StoredTool stored = tools.get(id);
          ObjectNode definition = (ObjectNode) Json.MAPPER.readTree(stored.definition());
          change.accept(definition);
          tools.put(id, new Snapshot.StoredTool(id, stored.scope(), stored.version(), Json.write(definition)));
          return tools;
        },
        scopes -> scopes);
  }

  /** Each tool on its own: one that can't be read, or lacks something, says so, and the others are still explained. */
  @Test
  void aDamagedDefinitionSpoilsOnlyItsOwnExplanation() {
    Snapshot snapshot = stored(FILE);
    for (Snapshot damaged :
        List.of(
            defined(snapshot, "verify-backup", d -> d.remove("id")),
            defined(snapshot, "verify-backup", d -> d.put("id", "restore-backup")),
            defined(snapshot, "verify-backup", d -> ((ObjectNode) d.get("params").get(0)).putNull("name")),
            defined(snapshot, "verify-backup", d -> d.putNull("params")),
            with(snapshot, tools -> {
              Snapshot.StoredTool stored = tools.get("verify-backup");
              tools.put("verify-backup", new Snapshot.StoredTool("verify-backup", stored.scope(), stored.version(), "{\"id\": \"dummy-broken"));
              return tools;
            }, scopes -> scopes))) {
      EffectiveAccess.Details bob = bob(damaged, null);
      Launch verify = launch(bob, "verify-backup");
      assertFalse(verify.allowed(), verify.toString());
      // What the rules say is still shown: only the tool keeps everyone from it
      assertFalse(verify.sources().isEmpty(), verify.toString());
      assertEquals(1, verify.problems().size(), verify.problems().toString());
      assertTrue(launch(bob, "restore-backup").sources().size() == 1, bob.launches().toString());
      String all = Json.write(bob);
      assertFalse(all.contains("dummy-broken") || all.contains("Exception") || all.contains("/opt/verify"), all);
    }
  }

  /** As the gateway reads it: a tool whose row points elsewhere, or that's in what's retired, can't be launched. */
  @Test
  void agreesWithTheGatewayOnWhereAToolIs() {
    Snapshot snapshot = stored(FILE);
    Snapshot elsewhere =
        with(snapshot, tools -> {
          Snapshot.StoredTool stored = tools.get("verify-backup");
          tools.put("verify-backup", new Snapshot.StoredTool("verify-backup", "zone:b", stored.version(), stored.definition()));
          return tools;
        }, scopes -> scopes);
    assertTrue(bob(elsewhere, null).launches().stream().noneMatch(l -> l.tool().id().equals("verify-backup")));
    assertTrue(elsewhere.path("verify-backup") == null);

    for (String retired : List.of("system:b/b5", "zone:b")) {
      Snapshot without =
          with(snapshot, tools -> tools, scopes -> {
            scopes.put(retired, scopes.get(retired).asRetired());
            return scopes;
          });
      EffectiveAccess.Details bob = bob(without, null);
      assertTrue(bob.launches().stream().noneMatch(l -> l.path().zone().equals("b")), retired + ": " + bob.launches());
      // Still a reviewer, but of nothing there: recordings follow launch
      assertEquals(RecordingAccess.Kind.REVIEWER, bob.person().kind());
      Snapshot.User user = without.users().get("bob@example.com");
      assertTrue(
          Launchability.recordings(without, Launchability.usable(without), user).tools().stream()
              .noneMatch(t -> t.equals("verify-backup") || t.equals("restore-backup")),
          retired);
    }
  }

  /** A short way to compare where a tool is. */
  record ToolPathView(String zone, String zoneName, String system, String systemName) {
    static ToolPathView of(Launch launch) {
      return new ToolPathView(
          launch.path().zone(), launch.path().zoneName(), launch.path().system(), launch.path().systemName());
    }
  }
}
