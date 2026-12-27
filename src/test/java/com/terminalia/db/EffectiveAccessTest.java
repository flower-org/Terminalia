package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.EffectiveAccess.Kind;
import com.terminalia.db.EffectiveAccess.Launch;
import com.terminalia.db.EffectiveAccess.LaunchSource;
import com.terminalia.db.EffectiveAccess.OwnPermission;
import com.terminalia.db.EffectiveAccess.Recordings;
import com.terminalia.db.EffectiveAccess.Scope;
import com.terminalia.db.EffectiveAccess.ShownLimit;
import com.terminalia.tool.Access.Level;
import com.terminalia.tool.Access.Outcome;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** What the People page says of Bob, and why. Without a database. */
class EffectiveAccessTest {
  static final String FILE =
      """
      roles:
        support:
          access:
            - { zone: b, system: b5, launch: allow, othersRecordings: replay }
            - { tool: verify-backup, launch: allow, limits: { database: [reporting] } }
            - { tool: restore-backup, launch: none, othersRecordings: none }
            - { tool: old-restore, othersRecordings: none }
        ops: { access: [{ tool: verify-backup, launch: allow }] }
        admins: { admin: true }
        managers: { manageTerminals: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support, ops] }
        - { certIdentity: alice@example.com, displayName: Alice, roles: [managers] }
        - { certIdentity: carol@example.com, displayName: Carol, roles: [admins], enabled: false }
      zones:
        b:
          name: Production
          ownReplay: true
          systems: { b5: { name: Recovery } }
        c: { name: Other, ownReplay: false }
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
        - { id: restore-backup, name: Restore backup, zone: b, system: b5, runAs: ops, executable: /opt/restore }
        - { id: purge, name: Purge, zone: b, system: b5, runAs: ops, executable: /opt/purge, explicitLaunch: true }
        - id: sandbox
          name: Sandbox
          zone: b
          system: b5
          backend: podman
          runAs: sandbox
          executable: /usr/bin/python3
          container: { image: "localhost/python:3" }
        - { id: old-restore, name: Old restore, zone: b, system: b5, runAs: ops, executable: /opt/old, retired: true }
        - { id: elsewhere, name: Elsewhere, zone: c, runAs: ops, executable: /bin/true }
      """;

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

  private static LaunchSource source(Launch launch, String role) {
    return launch.sources().stream().filter(s -> s.role().equals(role)).findFirst().orElseThrow();
  }

  private static Recordings recordings(EffectiveAccess.Details details, Kind kind, String id) {
    return details.recordings().stream()
        .filter(r -> r.scope().kind() == kind && r.scope().id().equals(id))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void explainsEachGrantWithItsSourceAndLimits() {
    EffectiveAccess.Details bob = bob(stored(FILE), null);
    Launch verify = launch(bob, "verify-backup");
    assertTrue(verify.allowed());
    assertEquals(new ToolPathView("b", "Production", "b5", "Recovery"), ToolPathView.of(verify));
    LaunchSource support = source(verify, "support");
    assertEquals(Outcome.ALLOWED, support.outcome());
    assertEquals(new Scope(Kind.TOOL, "verify-backup", "b", "b5", "Verify backup", false), support.scope());
    assertEquals(List.of(new ShownLimit("database", false, List.of("reporting"), null, null)), support.limits());
    // Another role allows it without limits, so Support's narrow nothing
    assertNull(source(verify, "ops").limits());
    assertTrue(verify.unlimited());
  }

  @Test
  void explainsMeaningfulDenials() {
    EffectiveAccess.Details bob = bob(stored(FILE), null);
    Launch restore = launch(bob, "restore-backup");
    assertFalse(restore.allowed());
    LaunchSource denied = source(restore, "support");
    assertEquals(Outcome.DENIED, denied.outcome());
    assertEquals(Kind.TOOL, denied.scope().kind());
    assertEquals(new Scope(Kind.SYSTEM, "b5", "b", "b5", "Recovery", false), denied.overrides());

    Launch purge = launch(bob, "purge");
    assertFalse(purge.allowed());
    assertEquals(OwnPermission.EXPLICIT_LAUNCH, purge.ownPermission());
    assertEquals(Outcome.NEEDS_OWN, source(purge, "support").outcome());
    assertEquals(Kind.SYSTEM, source(purge, "support").scope().kind());

    Launch sandbox = launch(bob, "sandbox");
    assertEquals(OwnPermission.PODMAN, sandbox.ownPermission());
    assertEquals(Outcome.NEEDS_OWN, source(sandbox, "support").outcome());

    // Nothing to say: no role has a setting there. Nor of what's retired
    assertTrue(bob.launches().stream().noneMatch(l -> l.tool().id().equals("elsewhere")), bob.launches().toString());
    assertTrue(bob.launches().stream().noneMatch(l -> l.tool().id().equals("old-restore")), bob.launches().toString());
    // An inherited none that only repeats isn't either
    String repeated = FILE.replace("ops: { access: [{ tool: verify-backup, launch: allow }] }",
        "ops: { access: [{ zone: c, launch: none }, { tool: verify-backup, launch: allow }] }");
    assertTrue(bob(stored(repeated), null).launches().stream().noneMatch(l -> l.tool().id().equals("elsewhere")));
  }

  /** What the gateway does with them: those allowed are just those it lets Bob launch. */
  @Test
  void agreesWithWhatTheGatewayAllows() {
    Snapshot snapshot = stored(FILE);
    EffectiveAccess.Details bob = bob(snapshot, null);
    var access = snapshot.access(snapshot.users().get("bob@example.com").roles());
    for (Launch launch : bob.launches()) {
      var tool = snapshot.tool(launch.tool().id());
      var path = snapshot.path(launch.tool().id());
      assertEquals(!access.launches(tool, path).permissions().isEmpty(), launch.allowed(), launch.tool().id());
    }
  }

  @Test
  void explainsRecordingsByWhereTheyWereLaunched() {
    EffectiveAccess.Details bob = bob(stored(FILE), null);
    // Everyone's own, by the zone's default
    Recordings zone = recordings(bob, Kind.ZONE, "b");
    assertEquals(Level.REPLAY, zone.own());
    assertNull(zone.ownSources().get(0).role());
    assertEquals(Level.NONE, zone.others());

    Recordings system = recordings(bob, Kind.SYSTEM, "b5");
    assertEquals(Level.REPLAY, system.others());
    assertEquals("support", system.othersSources().get(0).role());

    // The tool's own setting takes the zone's place, wherever it was launched
    Recordings restore = recordings(bob, Kind.TOOL, "restore-backup");
    assertEquals(Level.NONE, restore.others());
    assertEquals(Level.NONE, restore.othersSources().get(0).level());
    assertEquals(Kind.SYSTEM, restore.othersSources().get(0).overrides().kind());
    assertEquals("b5", restore.path().system());
    assertEquals(List.of(new EffectiveAccess.ToolSetting("support", null, Level.NONE)), restore.settings());

    // Also while it's retired: the exception stays, for what it recorded
    Recordings old = recordings(bob, Kind.TOOL, "old-restore");
    assertTrue(old.scope().retired());
    assertEquals(Level.NONE, old.others());
    assertEquals(List.of(new EffectiveAccess.ToolSetting("support", null, Level.NONE)), old.settings());
    // And nothing of a zone where nothing gives anything
    assertTrue(bob.recordings().stream().noneMatch(r -> r.scope().id().equals("c")), bob.recordings().toString());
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

  /** Stored, though the import refuses them: limits on a sensitive parameter, and of one the tool doesn't have. */
  @Test
  void neverShowsLimitsOfSensitiveParameters() {
    Snapshot snapshot = stored(FILE);
    List<Snapshot.Permission> permissions = new ArrayList<>(snapshot.permissions());
    permissions.removeIf(p -> p.role().equals("support") && p.scope().equals("tool:verify-backup"));
    permissions.add(
        new Snapshot.Permission(
            "support", "tool:verify-backup", "ALLOW",
            Json.write(Map.of("token", new Limit(List.of("dummy-secret"), null, null))), null, null));
    permissions.removeIf(p -> p.role().equals("ops"));
    permissions.add(
        new Snapshot.Permission(
            "ops", "tool:verify-backup", "ALLOW",
            Json.write(Map.of("gone", new Limit(List.of("dummy-gone"), null, null))), null, null));
    Snapshot damaged =
        new Snapshot(
            snapshot.users(), snapshot.roles(), snapshot.scopes(), snapshot.tools(), snapshot.latestVersions(),
            permissions);
    EffectiveAccess.Details bob = bob(damaged, null);
    Launch verify = launch(bob, "verify-backup");
    assertFalse(verify.allowed());
    LaunchSource support = source(verify, "support");
    assertEquals(Outcome.BROKEN_LIMITS, support.outcome());
    assertEquals(List.of(new ShownLimit("token", true, null, null, null)), support.limits());
    assertEquals(List.of(new ShownLimit("gone", true, null, null, null)), source(verify, "ops").limits());
    String all = Json.write(bob);
    assertFalse(all.contains("dummy-secret") || all.contains("dummy-gone"), all);
    assertTrue(all.contains("sensitive"), all);
  }

  private static Snapshot with(
      Snapshot snapshot, java.util.function.UnaryOperator<Map<String, Snapshot.StoredTool>> tools,
      java.util.function.UnaryOperator<Map<String, Snapshot.Scope>> scopes) {
    return new Snapshot(
        snapshot.users(), snapshot.roles(), scopes.apply(new java.util.TreeMap<>(snapshot.scopes())),
        tools.apply(new java.util.TreeMap<>(snapshot.tools())), snapshot.latestVersions(), snapshot.permissions());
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
      assertEquals(List.of(), verify.sources());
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
      // What was recorded there stays as it was
      Recordings system = recordings(bob, Kind.SYSTEM, "b5");
      assertEquals(Level.REPLAY, system.others(), retired);
      assertEquals(retired.equals("system:b/b5"), system.scope().retired());
      assertEquals(Level.NONE, recordings(bob, Kind.TOOL, "restore-backup").others());
    }
  }

  /** Only its own allow counts: its own none takes the place of nothing. */
  @Test
  void aToolThatNeedsItsOwnPermissionSaysSoAlsoWhenItDeniesIt() {
    for (String tool : List.of("purge", "sandbox")) {
      String denied =
          FILE.replace("      - { tool: old-restore, othersRecordings: none }\n",
              "      - { tool: old-restore, othersRecordings: none }\n      - { tool: " + tool + ", launch: none }\n");
      Launch launch = launch(bob(stored(denied), null), tool);
      assertFalse(launch.allowed());
      LaunchSource support = source(launch, "support");
      assertEquals(Outcome.NEEDS_OWN, support.outcome(), tool);
      assertEquals(Kind.SYSTEM, support.scope().kind(), tool);
      assertNull(support.overrides(), tool);
      assertEquals(tool.equals("sandbox") ? OwnPermission.PODMAN : OwnPermission.EXPLICIT_LAUNCH, launch.ownPermission());
    }
    // A none further out takes away what the zone gives: then there's nothing to say
    String nothing = FILE.replace("- { zone: b, system: b5, launch: allow, othersRecordings: replay }",
        "- { zone: b, launch: allow }\n      - { zone: b, system: b5, launch: none, othersRecordings: replay }");
    EffectiveAccess.Details bob = bob(stored(nothing), null);
    assertTrue(bob.launches().stream().noneMatch(l -> l.tool().id().equals("purge")), bob.launches().toString());
    // And a none on the tool overrides only what's next to it: B5's none, not the zone's allow, so nothing
    assertTrue(bob.launches().stream().noneMatch(l -> l.tool().id().equals("restore-backup")), bob.launches().toString());
  }

  /** A short way to compare where a tool is. */
  record ToolPathView(String zone, String zoneName, String system, String systemName) {
    static ToolPathView of(Launch launch) {
      return new ToolPathView(
          launch.path().zone(), launch.path().zoneName(), launch.path().system(), launch.path().systemName());
    }
  }
}
