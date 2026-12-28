package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.AdminWriter.Confirmation;
import com.terminalia.db.AdminWriter.Confirmed;
import com.terminalia.db.AdminWriter.Impact;
import com.terminalia.db.EffectiveAccess.ShownLimit;
import com.terminalia.tool.Access;
import com.terminalia.tool.Limit;
import java.math.BigDecimal;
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
    assertEquals(
        List.of(new Configuration.Item("ROLE", "support"), new Configuration.Item("USER", id(BEFORE, "bob@example.com"))),
        changes(BEFORE, after).stream().map(Configuration.Change::item).sorted().toList());
    assertEquals(
        "Removed role support in the browser: 1 membership, 4 permissions (1 for what's retired)",
        removal.summary(BEFORE, after));
  }

  @Test
  void listsWhatGoesAndWhatEachMemberLoses() {
    // Without support, Bob still launches Verify backup through ops, without limits, but sees fewer recordings
    RoleView.Removal support = RoleView.removal(BEFORE, new RoleRemoval("support").apply(BEFORE), "support", null, Set.of());
    assertEquals(List.of("bob@example.com"), support.members().stream().map(RoleView.Member::certIdentity).toList());
    assertEquals(4, support.settings().size());
    RoleView.Setting old =
        support.settings().stream().filter(s -> s.scope().id().equals("old-restore")).findFirst().orElseThrow();
    assertTrue(old.retired());
    assertEquals(Access.Level.NONE, old.others());
    RoleView.Loss bob = loss(support, "bob@example.com");
    assertEquals(List.of("ops"), bob.otherRoles());
    assertEquals(List.of(), bob.launches());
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
    Snapshot before = EffectiveAccessTest.stored(PLACES);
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
        EffectiveAccessTest.stored(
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

  /** Bob keeps Verify backup through support, but only for the reporting database: a partial loss. */
  @Test
  void aCommandKeptWithNarrowerLimitsIsAPartialLoss() {
    RoleView.Removal ops = RoleView.removal(BEFORE, new RoleRemoval("ops").apply(BEFORE), "ops", null, Set.of());
    RoleView.Loss bob = loss(ops, "bob@example.com");
    assertEquals(1, bob.launches().size(), bob.toString());
    RoleView.LostLaunch verify = bob.launches().get(0);
    assertEquals("verify-backup", verify.tool().id());
    assertFalse(verify.all());
    assertEquals(null, verify.limits());
    assertEquals(1, verify.remaining().size());
    assertEquals("support", verify.remaining().get(0).role());
    assertEquals(
        List.of(new ShownLimit("database", false, List.of("reporting"), null, null)), verify.remaining().get(0).limits());
    // Without both, it's lost
    Snapshot onlyOps = new RoleRemoval("support").apply(BEFORE);
    RoleView.LostLaunch gone =
        loss(RoleView.removal(onlyOps, new RoleRemoval("ops").apply(onlyOps), "ops", null, Set.of()), "bob@example.com")
            .launches().get(0);
    assertTrue(gone.all());
    assertEquals(List.of(), gone.remaining());
  }

  @Test
  void limitsCoverOthersOnlyWhereThatCanBeTold() {
    Limit reporting = new Limit(List.of("reporting"), null, null);
    Limit both = new Limit(List.of("orders", "reporting"), null, null);
    Limit small = new Limit(null, BigDecimal.ONE, BigDecimal.TEN);
    Limit wide = new Limit(null, BigDecimal.ZERO, null);
    assertTrue(RoleView.covers(null, Map.of("database", reporting)));
    assertTrue(RoleView.covers(null, null));
    assertFalse(RoleView.covers(Map.of("database", both), null));
    assertTrue(RoleView.covers(Map.of("database", both), Map.of("database", reporting)));
    assertFalse(RoleView.covers(Map.of("database", reporting), Map.of("database", both)));
    // A parameter only the wider one limits narrows it
    assertFalse(RoleView.covers(Map.of("database", both, "days", wide), Map.of("database", reporting)));
    assertTrue(RoleView.covers(Map.of("days", wide), Map.of("database", reporting, "days", small)));
    assertFalse(RoleView.covers(Map.of("days", small), Map.of("days", wide)));
    // Values against a range: not told, so shown as a loss
    assertFalse(RoleView.covers(Map.of("days", wide), Map.of("days", new Limit(List.of("3"), null, null))));
  }

  /** As the People page: also if the database has limits the import would refuse. */
  @Test
  void neverShowsValuesOfSensitiveParameters() {
    List<Snapshot.Permission> permissions = new ArrayList<>(BEFORE.permissions());
    permissions.removeIf(p -> p.role().equals("ops"));
    permissions.add(
        new Snapshot.Permission(
            "ops", "tool:verify-backup", "ALLOW",
            Json.write(Map.of("token", new Limit(List.of("dummy-secret"), null, null))), null, null));
    permissions.add(new Snapshot.Permission("ops", "zone:b", "ALLOW", "{not json dummy-broken", "SOMETIMES", null));
    Snapshot damaged =
        new Snapshot(BEFORE.users(), BEFORE.roles(), BEFORE.scopes(), BEFORE.tools(), BEFORE.latestVersions(), permissions);
    RoleView.Role ops = RoleView.roles(damaged, null).stream().filter(r -> r.id().equals("ops")).findFirst().orElseThrow();
    RoleView.Removal removal = RoleView.removal(damaged, new RoleRemoval("ops").apply(damaged), "ops", null, Set.of());
    for (Object shown : List.of(ops, removal)) {
      String all = Json.write(shown);
      assertFalse(all.contains("dummy"), all);
    }
    RoleView.Setting verify = ops.settings().stream().filter(s -> s.scope().id().equals("verify-backup")).findFirst().orElseThrow();
    assertEquals(List.of(new ShownLimit("token", true, null, null, null)), verify.limits());
    RoleView.Setting zone = ops.settings().stream().filter(s -> s.scope().id().equals("b")).findFirst().orElseThrow();
    assertEquals("its limits can't be read, a recording setting isn't valid", zone.problem());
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
    Snapshot before = EffectiveAccessTest.stored(file);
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
    Impact impact = new Impact(List.of(), List.of(), false, List.of(), 0, 0, List.of(), List.of(), "", removal);
    assertEquals(List.of(Confirmation.REMOVAL), impact.needs());
    assertFalse(impact.isConfirmed(Confirmed.NOTHING));
    assertFalse(impact.isConfirmed(new Confirmed(true, true, 0)));
    assertTrue(impact.isConfirmed(new Confirmed(false, false, 0, true)));
    // Managing all terminals is shown, not asked
    Impact managing =
        new Impact(List.of(), List.of(), false, List.of(), 0, 0, List.of("bob@example.com"), List.of(), "", null);
    assertEquals(List.of(), managing.needs());
    assertTrue(managing.isConfirmed(Confirmed.NOTHING));
  }
}
