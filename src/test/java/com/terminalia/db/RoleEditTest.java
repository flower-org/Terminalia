package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.AdminWriter.Confirmation;
import com.terminalia.db.AdminWriter.Confirmed;
import com.terminalia.db.AdminWriter.Impact;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.RecordingAccess;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Roles added, changed and removed in the browser, and what removing one takes away. Without a database. */
class RoleEditTest {
  private static final Snapshot BEFORE = EffectiveAccessTest.stored(EffectiveAccessTest.FILE);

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
    RoleEdit edit = RoleEdit.add("auditors", "Read others' casts", null, null, null);
    Snapshot after = edit.apply(BEFORE);
    assertEquals(new Snapshot.Role("auditors", "Read others' casts", 0, 0, 0), after.roles().get("auditors"));
    assertEquals(List.of(new Configuration.Item("ROLE", "auditors")), changes(BEFORE, after).stream().map(Configuration.Change::item).toList());
    assertEquals("Added role auditors in the browser", edit.summary(BEFORE, after));
    assertEquals("auditors", edit.subject(after));
    // With the flags, and an empty description, which is none
    Snapshot admins = RoleEdit.add("owners", "", true, true, null).apply(BEFORE);
    assertEquals(new Snapshot.Role("owners", null, 1, 1, 0), admins.roles().get("owners"));
    assertEquals(
        "Added role owners in the browser: admin, manageTerminals",
        RoleEdit.add("owners", "", true, true, null).summary(BEFORE, admins));
  }

  @Test
  void refusesWhatTheImportWould() {
    var invalid =
        assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("Auditors", "x".repeat(256), null, null, null).apply(BEFORE));
    assertEquals(2, invalid.problems().size(), invalid.problems().toString());
    assertTrue(invalid.problems().get(0).startsWith("the role id isn't valid"), invalid.problems().toString());
    assertEquals("the description has more than 255 characters", invalid.problems().get(1));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("", null, null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("-x", null, null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.Invalid.class, () -> RoleEdit.add("x".repeat(65), null, null, null, null).apply(BEFORE));
    RoleEdit.add("x".repeat(64), "é".repeat(255), null, null, null).apply(BEFORE);
    assertThrows(AdminWriter.TakenRole.class, () -> RoleEdit.add("support", null, null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> RoleEdit.change("nobody", "X", null, null, null).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> new RoleRemoval("nobody").apply(BEFORE));
  }

  @Test
  void changesOnlyWhatsGiven() {
    RoleEdit edit = RoleEdit.change("support", "First line", null, true, null);
    Snapshot after = edit.apply(BEFORE);
    // Its reviewer flag stays
    assertEquals(new Snapshot.Role("support", "First line", 0, 1, 1), after.roles().get("support"));
    assertEquals(BEFORE.launch(), after.launch());
    assertEquals(BEFORE.users(), after.users());
    assertEquals(List.of(new Configuration.Item("ROLE", "support")), changes(BEFORE, after).stream().map(Configuration.Change::item).toList());
    assertEquals("Changed role support in the browser: description, admin on", edit.summary(BEFORE, after));
    // An empty description takes it away
    Snapshot without = RoleEdit.change("support", "", null, null, null).apply(after);
    assertEquals(null, without.roles().get("support").description());
    RoleEdit flags = RoleEdit.change("support", null, true, false, null);
    assertEquals("Changed role support in the browser: admin off, manageTerminals on", flags.summary(after, flags.apply(after)));
  }

  /** So that the writer saves nothing, and the revision stays. */
  @Test
  void whatsSoAlreadyIsNoChange() {
    for (RoleEdit edit :
        List.of(
            RoleEdit.change("admins", null, false, true, null), RoleEdit.change("support", "", null, null, null),
            RoleEdit.change("managers", null, null, null, null))) {
      assertEquals(List.of(), changes(BEFORE, edit.apply(BEFORE)), edit.toString());
    }
  }

  /** Numbers that are neither 1 nor 0 aren't changed unless that's asked for. */
  @Test
  void leavesWhatsStoredAsItIs() {
    Map<String, Snapshot.Role> roles = new java.util.TreeMap<>(BEFORE.roles());
    roles.put("managers", new Snapshot.Role("managers", null, 2, 0, 0));
    Snapshot odd = new Snapshot(BEFORE.users(), roles, BEFORE.scopes(), BEFORE.tools(), BEFORE.latestVersions(), BEFORE.launch(),
        BEFORE.variants());
    assertEquals(2, RoleEdit.change("managers", "Leads", null, null, null).apply(odd).roles().get("managers").manageTerminals());
    assertEquals(1, RoleEdit.change("managers", null, true, null, null).apply(odd).roles().get("managers").manageTerminals());
  }

  @Test
  void removesTheRoleItsMembershipsAndAllItsSettings() {
    RoleRemoval removal = new RoleRemoval("support");
    Snapshot after = removal.apply(BEFORE);
    assertFalse(after.roles().containsKey("support"));
    assertEquals(Set.of("ops"), after.users().get("bob@example.com").roles());
    assertEquals(RecordingAccess.Kind.REVIEWER, BEFORE.roles().get("support").kind());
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
        "Removed role support in the browser: 1 membership, 4 settings",
        removal.summary(BEFORE, after));
  }

  @Test
  void listsWhatGoesAndWhatEachMemberLoses() {
    // Without support, Bob still launches Verify backup through ops, but not the variant made for support, and is no
    // longer a reviewer
    RoleView.Removal support = RoleView.removal(BEFORE, new RoleRemoval("support").apply(BEFORE), "support", null);
    assertEquals(List.of("bob@example.com"), support.members().stream().map(RoleView.Member::certIdentity).toList());
    assertEquals(
        // Its launch rules
        List.of("b5", "restore-backup", "verify-backup", "verify-backup-support"),
        support.settings().stream().map(x -> x.scope().id()).sorted().toList());
    RoleView.Loss bob = loss(support, "bob@example.com");
    assertEquals(List.of("ops"), bob.otherRoles());
    assertEquals(List.of("verify-backup-support"), bob.launches().stream().map(c -> c.tool().id()).toList());
    assertFalse(bob.launches().get(0).allowed());
    assertFalse(bob.admin() || bob.manageTerminals());
    assertEquals(RecordingAccess.Kind.REVIEWER, bob.kindBefore());
    assertEquals(RecordingAccess.Kind.USER, bob.kindAfter());
    assertFalse(bob.isEmpty());
  }

  private static final String PLACES =
      """
      format: 3
      roles:
        auditors: { reviewer: true }
        readers: { reviewer: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [auditors, readers] }
      zones:
        z: { name: Zone, systems: { s1: { name: First }, s2: { name: Second } } }
      tools:
        - { id: t, name: Tool, zone: z, system: s2, runAs: ops, executable: /bin/true }
      """;

  /** A kind another role gives as well stays: only the difference is lost. */
  @Test
  void aKindAnotherRoleGivesStays() {
    Snapshot before = EffectiveAccessTest.stored(PLACES);
    RoleView.Loss bob =
        loss(RoleView.removal(before, new RoleRemoval("auditors").apply(before), "auditors", null), "bob@example.com");
    assertEquals(RecordingAccess.Kind.REVIEWER, bob.kindBefore());
    assertEquals(RecordingAccess.Kind.REVIEWER, bob.kindAfter());
    assertTrue(bob.isEmpty(), bob.toString());
    // Without readers as well, he's a user
    Snapshot onlyAuditors = EffectiveAccessTest.stored(PLACES.replace("roles: [auditors, readers]", "roles: [auditors]"));
    RoleView.Loss alone =
        loss(RoleView.removal(onlyAuditors, new RoleRemoval("auditors").apply(onlyAuditors), "auditors", null),
            "bob@example.com");
    assertEquals(RecordingAccess.Kind.USER, alone.kindAfter());
    assertFalse(alone.isEmpty());
  }

  /** An admin role demoted leaves a reviewer only if its reviewer flag is on. */
  @Test
  void aDemotedAdminRoleIsAReviewerOnlyByItsFlag() {
    Snapshot flagged = RoleEdit.change("admins", null, null, null, true).apply(BEFORE);
    assertEquals(RecordingAccess.Kind.ADMIN, flagged.roles().get("admins").kind());
    assertEquals(
        RecordingAccess.Kind.REVIEWER, RoleEdit.change("admins", null, null, false, null).apply(flagged).roles().get("admins").kind());
    assertEquals(
        RecordingAccess.Kind.USER, RoleEdit.change("admins", null, null, false, null).apply(BEFORE).roles().get("admins").kind());
    assertEquals(
        "Changed role admins in the browser: reviewer on",
        RoleEdit.change("admins", null, null, null, true).summary(BEFORE, flagged));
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
    RoleView.Loss val = loss(RoleView.removal(before, after, "viewers", null), "CN=val");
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
    RoleView.Removal removal = RoleView.removal(before, after, "support", null);
    // Inherited from zone a, and the variant's own rule
    assertEquals(Map.of("purge", false, "sweep", false, "t-billing", false),
        launches(loss(removal, "CN=bob").launches()));
    // Denied then by zone a's rule for all
    assertEquals(LaunchRules.Tier.ALL, loss(removal, "CN=bob").launches().get(0).sources().get(0).tier());
    // Who can't sign in loses nothing they could use
    assertTrue(loss(removal, "CN=off").launches().isEmpty());
    // Sam keeps t, by his own rule, and loses only what ops allowed on system s
    Snapshot withoutOps = new RoleRemoval("ops").apply(before);
    RoleView.Loss sam = loss(RoleView.removal(before, withoutOps, "ops", null), "CN=sam");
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
    Snapshot damaged =
        new Snapshot(before.users(), before.roles(), before.scopes(), before.tools(), before.latestVersions(), launch,
            before.variants());
    RoleView.Role ops = RoleView.roles(damaged, null).stream().filter(r -> r.id().equals("ops")).findFirst().orElseThrow();
    RoleView.Setting b = ops.settings().stream().filter(x -> x.scope().id().equals("b")).findFirst().orElseThrow();
    assertEquals(LaunchRules.Decision.DENY, b.launch());
    assertEquals("its launch rule isn't valid, so it denies", b.problem());
    RoleView.Setting s = ops.settings().stream().filter(x -> x.scope().id().equals("s")).findFirst().orElseThrow();
    assertEquals(LaunchRules.Decision.ALLOW, s.launch());
    RoleView.Removal removal = RoleView.removal(damaged, new RoleRemoval("ops").apply(damaged), "ops", null);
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
        format: 3
        roles:
          admins: { admin: true }
          owners: { admin: true, manageTerminals: true }
          staff: { manageTerminals: true }
        users:
          - { certIdentity: alice@example.com, displayName: Alice, roles: [admins, owners] }
          - { certIdentity: bob@example.com, displayName: Bob, roles: [owners] }
          - { certIdentity: carol@example.com, displayName: Carol, roles: [owners, staff] }
        """;
    Snapshot before = EffectiveAccessTest.stored(file);
    Snapshot after = new RoleRemoval("owners").apply(before);
    RoleView.Removal removal = RoleView.removal(before, after, "owners", null);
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
    assertTrue(AdminWriter.problems(after, RoleEdit.change("admins", null, null, false, null).apply(after), null).get(0).contains("nobody could administer"));
    assertEquals(List.of(), AdminWriter.problems(after, none, "alice@example.com"));
  }

  @Test
  void aRemovalHasToBeConfirmed() {
    RoleView.Removal removal = new RoleView.Removal("support", List.of(), List.of(), List.of());
    Impact impact =
        new Impact(List.of(), List.of(), false, List.of(), 0, 0, List.of(), List.of(), "", removal, List.of(), List.of());
    assertEquals(List.of(Confirmation.REMOVAL), impact.needs());
    assertFalse(impact.isConfirmed(Confirmed.NOTHING));
    assertFalse(impact.isConfirmed(new Confirmed(true, true, 0)));
    assertTrue(impact.isConfirmed(new Confirmed(false, false, 0, true)));
    // Managing all terminals is shown, not asked
    Impact managing =
        new Impact(
            List.of(), List.of(), false, List.of(), 0, 0, List.of("bob@example.com"), List.of(), "", null, List.of(),
            List.of());
    assertEquals(List.of(), managing.needs());
    assertTrue(managing.isConfirmed(Confirmed.NOTHING));
  }
}
