package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.AdminWriter.Confirmation;
import com.terminalia.db.AdminWriter.Confirmed;
import com.terminalia.db.AdminWriter.Impact;
import com.terminalia.tool.Access;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Roles added, changed and removed in the browser, and what removing one takes away. Without a database. */
class RoleEditTest {
  private static final Snapshot BEFORE = EffectiveAccessTest.migrated(EffectiveAccessTest.FILE);

  private static String id(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  private static List<Configuration.Change> changes(Snapshot before, Snapshot after) {
    return Configuration.changes(before.items(), after.items());
  }

  private static RoleView.Loss loss(RoleView.Removal removal, String identity) {
    return removal.losses().stream().filter(l -> l.member().certIdentity().equals(identity)).findFirst().orElseThrow();
  }

  @Test
  void addsARoleWithNothingOn() {
    RoleEdit edit = RoleEdit.add("auditors", "Read others' casts", null, null);
    Snapshot after = edit.apply(BEFORE);
    assertEquals(new Snapshot.Role("auditors", "Read others' casts", 0, 0), after.roles().get("auditors"));
    assertEquals(List.of(new Configuration.Item("ROLE", "auditors")), changes(BEFORE, after).stream().map(Configuration.Change::item).toList());
    assertEquals("Added role auditors in the browser", edit.summary(BEFORE, after));
    assertEquals("auditors", edit.subject(after));
    // With the flags, and an empty description, which is none
    Snapshot admins = RoleEdit.add("owners", "", true, true).apply(BEFORE);
    assertEquals(new Snapshot.Role("owners", null, 1, 1), admins.roles().get("owners"));
    assertEquals(
        "Added role owners in the browser: admin, manageTerminals",
        RoleEdit.add("owners", "", true, true).summary(BEFORE, admins));
  }

  @Test
  void refusesWhatTheImportWould() {
    var invalid =
        assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("Auditors", "x".repeat(256), null, null).apply(BEFORE));
    assertEquals(2, invalid.problems().size(), invalid.problems().toString());
    assertTrue(invalid.problems().get(0).startsWith("the role id isn't valid"), invalid.problems().toString());
    assertEquals("the description has more than 255 characters", invalid.problems().get(1));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("", null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("-x", null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("x".repeat(65), null, null, null).apply(BEFORE));
    RoleEdit.add("x".repeat(64), "é".repeat(255), null, null).apply(BEFORE);
    assertThrows(AdminWriter.TakenRole.class, () -> RoleEdit.add("support", null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> RoleEdit.change("nobody", "X", null, null).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> new RoleRemoval("nobody").apply(BEFORE));
  }

  @Test
  void changesOnlyWhatsGiven() {
    RoleEdit edit = RoleEdit.change("support", "First line", null, true);
    Snapshot after = edit.apply(BEFORE);
    assertEquals(new Snapshot.Role("support", "First line", 0, 1), after.roles().get("support"));
    assertEquals(BEFORE.permissions(), after.permissions());
    assertEquals(BEFORE.users(), after.users());
    assertEquals(List.of(new Configuration.Item("ROLE", "support")), changes(BEFORE, after).stream().map(Configuration.Change::item).toList());
    assertEquals("Changed role support in the browser: description, admin on", edit.summary(BEFORE, after));
    // An empty description takes it away
    Snapshot without = RoleEdit.change("support", "", null, null).apply(after);
    assertEquals(null, without.roles().get("support").description());
    RoleEdit flags = RoleEdit.change("support", null, true, false);
    assertEquals("Changed role support in the browser: admin off, manageTerminals on", flags.summary(after, flags.apply(after)));
  }

  /** So that the writer saves nothing, and the revision stays. */
  @Test
  void whatsSoAlreadyIsNoChange() {
    for (RoleEdit edit :
        List.of(
            RoleEdit.change("admins", null, false, true), RoleEdit.change("support", "", null, null),
            RoleEdit.change("managers", null, null, null))) {
      assertEquals(List.of(), changes(BEFORE, edit.apply(BEFORE)), edit.toString());
    }
  }

  /** Numbers that are neither 1 nor 0 aren't changed unless that's asked for. */
  @Test
  void leavesWhatsStoredAsItIs() {
    Map<String, Snapshot.Role> roles = new java.util.TreeMap<>(BEFORE.roles());
    roles.put("managers", new Snapshot.Role("managers", null, 2, 0));
    Snapshot odd = new Snapshot(BEFORE.users(), roles, BEFORE.scopes(), BEFORE.tools(), BEFORE.latestVersions(), BEFORE.permissions());
    assertEquals(2, RoleEdit.change("managers", "Leads", null, null).apply(odd).roles().get("managers").manageTerminals());
    assertEquals(1, RoleEdit.change("managers", null, true, null).apply(odd).roles().get("managers").manageTerminals());
  }

  @Test
  void removesTheRoleItsMembershipsAndAllItsSettings() {
    RoleRemoval removal = new RoleRemoval("support");
    Snapshot after = removal.apply(BEFORE);
    assertFalse(after.roles().containsKey("support"));
    assertEquals(Set.of("ops"), after.users().get("bob@example.com").roles());
    assertTrue(after.permissions().stream().noneMatch(p -> p.role().equals("support")));
    // Also the one kept for a retired tool
    assertTrue(BEFORE.permissions().stream().anyMatch(p -> p.role().equals("support") && p.scope().equals("tool:old-restore")));
    // And its launch rules, which change those of where they were
    assertTrue(after.launch().values().stream().noneMatch(l -> l.roles().containsKey("support")));
    assertEquals(
        List.of(
            new Configuration.Item("ROLE", "support"), new Configuration.Item("SYSTEM", "system:b/b5"),
            new Configuration.Item("TOOL", "tool:restore-backup"), new Configuration.Item("TOOL", "tool:verify-backup"),
            new Configuration.Item("TOOL", "tool:verify-backup-support"),
            new Configuration.Item("USER", id(BEFORE, "bob@example.com"))),
        changes(BEFORE, after).stream().map(Configuration.Change::item).sorted().toList());
    assertEquals(
        "Removed role support in the browser: 1 membership, 5 settings (1 for what's retired)",
        removal.summary(BEFORE, after));
  }

  @Test
  void listsWhatGoesAndWhatEachMemberLoses() {
    // Without support, Bob still launches Verify backup through ops, but not the variant made for support, and sees
    // fewer recordings
    RoleView.Removal support = RoleView.removal(BEFORE, new RoleRemoval("support").apply(BEFORE), "support", null, Set.of());
    assertEquals(List.of("bob@example.com"), support.members().stream().map(RoleView.Member::certIdentity).toList());
    assertEquals(
        List.of("b5", "old-restore", "restore-backup", "verify-backup", "verify-backup-support"),
        support.settings().stream().map(x -> x.scope().id()).sorted().toList());
    RoleView.Setting old =
        support.settings().stream().filter(s -> s.scope().id().equals("old-restore")).findFirst().orElseThrow();
    assertTrue(old.retired());
    assertEquals(Access.Level.NONE, old.others());
    RoleView.Loss bob = loss(support, "bob@example.com");
    assertEquals(List.of("ops"), bob.otherRoles());
    assertEquals(List.of("verify-backup-support"), bob.launches().stream().map(c -> c.tool().id()).toList());
    assertFalse(bob.launches().get(0).allowed());
    assertFalse(bob.admin() || bob.manageTerminals());
    RoleView.LostRecordings recovery =
        bob.recordings().stream().filter(r -> r.scope().id().equals("b5")).findFirst().orElseThrow();
    assertEquals(Access.Level.REPLAY, recovery.othersBefore());
    assertEquals(Access.Level.NONE, recovery.othersAfter());
    // His own stay, by the zone's default
    assertEquals(recovery.ownBefore(), recovery.ownAfter());
  }

  /** The zone lets everyone replay their own, whatever their roles: losing a tool's exception doesn't change that. */
  @Test
  void aZoneDefaultIsntLost() {
    RoleView.Removal support = RoleView.removal(BEFORE, new RoleRemoval("support").apply(BEFORE), "support", null, Set.of());
    RoleView.Loss bob = loss(support, "bob@example.com");
    assertTrue(
        bob.recordings().stream().noneMatch(r -> r.scope().id().equals("restore-backup") || r.scope().id().equals("old-restore")),
        bob.recordings().toString());
    // What's lost is only what a zone or system gave through support
    assertEquals(List.of("b5"), bob.recordings().stream().map(r -> r.scope().id()).toList());
  }

  private static final String PLACES =
      """
      roles:
        auditors:
          access:
            - { zone: z, system: s1, othersRecordings: replay }
            - { tool: t, ownRecordings: download, othersRecordings: download }
        readers: { access: [{ zone: z, othersRecordings: replay }] }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [auditors, readers] }
      zones:
        z: { name: Zone, systems: { s1: { name: First }, s2: { name: Second } } }
      tools:
        - { id: t, name: Tool, zone: z, system: s2, runAs: ops, executable: /bin/true }
      """;

  /** What another role gives through inheritance stays: only the difference is lost. */
  @Test
  void anInheritedGrantOfAnotherRoleStays() {
    Snapshot before = EffectiveAccessTest.migrated(PLACES);
    RoleView.Loss bob =
        loss(RoleView.removal(before, new RoleRemoval("auditors").apply(before), "auditors", null, Set.of()), "bob@example.com");
    RoleView.LostRecordings tool =
        bob.recordings().stream().filter(r -> r.scope().id().equals("t")).findFirst().orElseThrow();
    assertEquals("system:z/s2", tool.path().parentId());
    assertEquals(Access.Level.DOWNLOAD, tool.othersBefore());
    // Readers still give replay, from the zone
    assertEquals(Access.Level.REPLAY, tool.othersAfter());
    // Their own: the zone's default, by which everyone may replay theirs
    assertEquals(Access.Level.DOWNLOAD, tool.ownBefore());
    assertEquals(Access.Level.REPLAY, tool.ownAfter());
    // Readers give the zone and its systems what auditors gave the first one
    assertTrue(bob.recordings().stream().noneMatch(r -> r.scope().id().equals("s1") || r.scope().id().equals("z")), bob.toString());
  }

  /** Recordings stay where they were launched: those of a tool from before it moved are compared there. */
  @Test
  void recordingsOfAMovedToolCountWhereTheyWereLaunched() {
    // Others' recordings of the tool go by where each was launched: the first system gave replay of them, the second none
    Snapshot before =
        EffectiveAccessTest.migrated(
            PLACES.replace("readers: { access: [{ zone: z, othersRecordings: replay }] }", "readers: {}")
                .replace("{ tool: t, ownRecordings: download, othersRecordings: download }", "{ tool: t, ownRecordings: download }"));
    Snapshot after = new RoleRemoval("auditors").apply(before);
    RoleView.Loss moved =
        loss(RoleView.removal(before, after, "auditors", null, Set.of(List.of("t", "system:z/s1"))), "bob@example.com");
    List<String> paths =
        moved.recordings().stream().filter(r -> r.scope().id().equals("t")).map(r -> r.path().parentId()).sorted().toList();
    assertEquals(List.of("system:z/s1", "system:z/s2"), paths);
    RoleView.LostRecordings first =
        moved.recordings().stream()
            .filter(r -> r.scope().id().equals("t") && r.path().parentId().equals("system:z/s1"))
            .findFirst()
            .orElseThrow();
    assertEquals("First", first.path().systemName());
    assertEquals(Access.Level.REPLAY, first.othersBefore());
    assertEquals(Access.Level.NONE, first.othersAfter());
    RoleView.LostRecordings now =
        moved.recordings().stream()
            .filter(r -> r.scope().id().equals("t") && r.path().parentId().equals("system:z/s2"))
            .findFirst()
            .orElseThrow();
    assertEquals(Access.Level.NONE, now.othersBefore());
    assertEquals(Access.Level.DOWNLOAD, now.ownBefore());
    // Without recordings launched elsewhere, only where it is now
    RoleView.Loss here = loss(RoleView.removal(before, after, "auditors", null, Set.of()), "bob@example.com");
    assertEquals(
        List.of("system:z/s2"),
        here.recordings().stream().filter(r -> r.scope().id().equals("t")).map(r -> r.path().parentId()).toList());
  }

  private static Map<String, Boolean> launches(List<EffectiveAccess.LaunchChange> changes) {
    Map<String, Boolean> byTool = new java.util.TreeMap<>();
    changes.forEach(c -> byTool.put(c.tool().id(), c.allowed()));
    return byTool;
  }

  /** Without a role that denies, someone falls through to what all may launch: a gain, shown with the rule. */
  @Test
  void removingARoleThatDeniesIsAGain() {
    Snapshot before = LaunchFixture.snapshot();
    Snapshot after = new RoleRemoval("viewers").apply(before);
    RoleView.Loss val = loss(RoleView.removal(before, after, "viewers", null, Set.of()), "CN=val");
    assertEquals(Map.of("mine", true, "open", true), launches(val.launches()));
    EffectiveAccess.LaunchChange open =
        val.launches().stream().filter(c -> c.tool().id().equals("open")).findFirst().orElseThrow();
    assertEquals(
        List.of(new EffectiveAccess.LaunchSource(LaunchRules.Tier.ALL, null, LaunchRules.Decision.ALLOW,
            new EffectiveAccess.Scope(EffectiveAccess.Kind.ZONE, "b", "b", null, "B", false), true)),
        open.sources());
    assertFalse(val.isEmpty());
  }

  /** What only the role allowed is lost; what their own rule allows isn't, whatever their roles say. */
  @Test
  void removingARoleThatAllowsIsALossUnlessTheirOwnRuleAllows() {
    Snapshot before = LaunchFixture.snapshot();
    Snapshot after = new RoleRemoval("support").apply(before);
    RoleView.Removal removal = RoleView.removal(before, after, "support", null, Set.of());
    // Inherited from zone a, and the variant's own rule
    assertEquals(Map.of("purge", false, "sweep", false, "t-billing", false),
        launches(loss(removal, "CN=bob").launches()));
    // Denied then by zone a's rule for all
    assertEquals(LaunchRules.Tier.ALL, loss(removal, "CN=bob").launches().get(0).sources().get(0).tier());
    // Who can't sign in loses nothing they could use
    assertTrue(loss(removal, "CN=off").launches().isEmpty());
    // Sam keeps t, by his own rule, and loses only what ops allowed on system s
    Snapshot withoutOps = new RoleRemoval("ops").apply(before);
    RoleView.Loss sam = loss(RoleView.removal(before, withoutOps, "ops", null, Set.of()), "CN=sam");
    assertEquals(Map.of("sweep", false), launches(sam.launches()));
  }

  /** A People save: joining a role that denies keeps someone out of what all may launch; leaving one lets them in. */
  @Test
  void aChangeOfRolesShowsGainsAndLosses() {
    Snapshot before = LaunchFixture.snapshot();
    String bob = id(before, "CN=bob");
    Snapshot joined = PersonEdit.change(bob, null, null, List.of("support", "viewers")).apply(before);
    assertEquals(
        List.of(new EffectiveAccess.PersonLaunches("CN=bob",
            EffectiveAccess.changes(before, joined, "CN=bob", null))),
        EffectiveAccess.changes(before, joined, null));
    assertEquals(Map.of("mine", false, "open", false), launches(EffectiveAccess.changes(before, joined, "CN=bob", null)));
    String val = id(before, "CN=val");
    Snapshot left = PersonEdit.change(val, null, null, List.of("support")).apply(before);
    assertEquals(Map.of("mine", true, "open", true), launches(EffectiveAccess.changes(before, left, "CN=val", null)));
    // Eve's own rules decide before any role's
    String eve = id(before, "CN=eve");
    Snapshot eveJoined = PersonEdit.change(eve, null, null, List.of("viewers", "support")).apply(before);
    assertEquals(Map.of("purge", true, "sweep", true, "t-billing", true),
        launches(EffectiveAccess.changes(before, eveJoined, "CN=eve", null)));
    // Disabling someone takes away all they could launch: for that, not for a rule, which may still allow it
    Snapshot disabled = PersonEdit.change(bob, null, false, null).apply(before);
    List<EffectiveAccess.LaunchChange> lost = EffectiveAccess.changes(before, disabled, "CN=bob", null);
    assertFalse(lost.isEmpty());
    for (EffectiveAccess.LaunchChange change : lost) {
      assertFalse(change.allowed(), change.toString());
      assertEquals(EffectiveAccess.Because.DISABLED, change.because(), change.toString());
      assertEquals(List.of(), change.sources(), change.toString());
    }
    // Enabled again, it all comes back, with the rules that allow it
    List<EffectiveAccess.LaunchChange> back = EffectiveAccess.changes(disabled, before, "CN=bob", null);
    assertEquals(lost.stream().map(c -> c.tool().id()).toList(), back.stream().map(c -> c.tool().id()).toList());
    for (EffectiveAccess.LaunchChange change : back) {
      assertTrue(change.allowed(), change.toString());
      assertEquals(EffectiveAccess.Because.ENABLED, change.because(), change.toString());
      assertTrue(change.sources().stream().anyMatch(source -> source.decision() == LaunchRules.Decision.ALLOW), change.toString());
    }
    // A change of roles is for the rules
    assertTrue(EffectiveAccess.changes(before, joined, "CN=bob", null).stream()
        .allMatch(c -> c.because() == EffectiveAccess.Because.RULES && !c.sources().isEmpty()));
    // And the same as the import's report
    ImportPlan plan = ImportPlan.of(new Configuration.State(new Configuration.Revision(5, "x"), false), before,
        ImportFile.parse(LaunchFixture.RULES.replace("{ certIdentity: CN=bob, roles: [support] }",
            "{ certIdentity: CN=bob, roles: [support, viewers] }")), null);
    assertTrue(plan.report(-1).contains("CN=bob may no longer launch: mine, open"), plan.report(-1));
  }

  /** As the People page: also if the database has a rule or a recording setting the import would refuse. */
  @Test
  void showsWhatCantBeReadWithoutItsValue() {
    Snapshot before = LaunchFixture.snapshot();
    Map<String, Snapshot.Launch> launch = new java.util.TreeMap<>(before.launch());
    Snapshot.Launch zone = launch.get("zone:b");
    Map<String, String> roles = new java.util.TreeMap<>(zone.roles());
    roles.put("ops", "dummy-maybe");
    launch.put("zone:b", new Snapshot.Launch(zone.all(), zone.rolesReplace(), roles, zone.usersReplace(), zone.users()));
    List<Snapshot.Permission> permissions = new ArrayList<>(before.permissions());
    permissions.add(new Snapshot.Permission("ops", "zone:b", null, null, "dummy-sometimes", null));
    Snapshot damaged =
        new Snapshot(before.users(), before.roles(), before.scopes(), before.tools(), before.latestVersions(),
            permissions, launch, before.variants());
    RoleView.Role ops = RoleView.roles(damaged, null).stream().filter(r -> r.id().equals("ops")).findFirst().orElseThrow();
    RoleView.Setting b = ops.settings().stream().filter(x -> x.scope().id().equals("b")).findFirst().orElseThrow();
    assertEquals(LaunchRules.Decision.DENY, b.launch());
    assertEquals("its launch rule isn't valid, so it denies, a recording setting isn't valid", b.problem());
    RoleView.Setting s = ops.settings().stream().filter(x -> x.scope().id().equals("s")).findFirst().orElseThrow();
    assertEquals(LaunchRules.Decision.ALLOW, s.launch());
    RoleView.Removal removal = RoleView.removal(damaged, new RoleRemoval("ops").apply(damaged), "ops", null, Set.of());
    for (Object shown : List.of(ops, removal)) {
      String all = Json.write(shown);
      assertFalse(all.contains("dummy"), all);
    }
    // The gateway reads it as a Deny too: sam, of ops, can't launch what all may on b
    assertFalse(LaunchFixture.allowed(damaged, damaged.users().get("CN=sam"), "open"));
  }

  /** Who stays an admin through another role, or keeps managing terminals so, loses nothing of that. */
  @Test
  void anotherRoleKeepsWhatItGives() {
    String file =
        """
        roles:
          admins: { admin: true }
          owners: { admin: true, manageTerminals: true }
          staff: { manageTerminals: true }
        users:
          - { certIdentity: alice@example.com, displayName: Alice, roles: [admins, owners] }
          - { certIdentity: bob@example.com, displayName: Bob, roles: [owners] }
          - { certIdentity: carol@example.com, displayName: Carol, roles: [owners, staff] }
        """;
    Snapshot before = EffectiveAccessTest.migrated(file);
    Snapshot after = new RoleRemoval("owners").apply(before);
    RoleView.Removal removal = RoleView.removal(before, after, "owners", null, Set.of());
    RoleView.Loss alice = loss(removal, "alice@example.com");
    assertFalse(alice.admin());
    assertTrue(alice.manageTerminals());
    RoleView.Loss bob = loss(removal, "bob@example.com");
    assertTrue(bob.admin() && bob.manageTerminals());
    RoleView.Loss carol = loss(removal, "carol@example.com");
    assertTrue(carol.admin());
    assertFalse(carol.manageTerminals());
    assertEquals(
        Set.of("alice@example.com"), AdminWriter.admins(EffectiveAccess.people(after, null)));
    // Taking away the last admin role is refused, as for people
    Snapshot none = new RoleRemoval("admins").apply(after);
    assertTrue(AdminWriter.problems(after, none, null).get(0).contains("nobody could administer"));
    assertTrue(AdminWriter.problems(after, RoleEdit.change("admins", null, null, false).apply(after), null).get(0).contains("nobody could administer"));
    assertEquals(List.of(), AdminWriter.problems(after, none, "alice@example.com"));
  }

  @Test
  void aRemovalHasToBeConfirmed() {
    RoleView.Removal removal = new RoleView.Removal("support", List.of(), List.of(), List.of());
    Impact impact =
        new Impact(List.of(), List.of(), false, List.of(), 0, 0, List.of(), List.of(), "", removal, List.of());
    assertEquals(List.of(Confirmation.REMOVAL), impact.needs());
    assertFalse(impact.isConfirmed(Confirmed.NOTHING));
    assertFalse(impact.isConfirmed(new Confirmed(true, true, 0)));
    assertTrue(impact.isConfirmed(new Confirmed(false, false, 0, true)));
    // Managing all terminals is shown, not asked
    Impact managing =
        new Impact(
            List.of(), List.of(), false, List.of(), 0, 0, List.of("bob@example.com"), List.of(), "", null, List.of());
    assertEquals(List.of(), managing.needs());
    assertTrue(managing.isConfirmed(Confirmed.NOTHING));
  }
}
