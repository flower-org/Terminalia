package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.AdminWriter.Confirmation;
import com.terminalia.db.AdminWriter.Confirmed;
import com.terminalia.db.AdminWriter.Impact;
import com.terminalia.db.RuleEdit.Entry;
import com.terminalia.db.RuleEdit.Tier;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** A scope's launch rules saved in the browser: what's refused, what's stored, and what a preview says. No database. */
class RuleEditTest {
  private static final String FILE =
      """
      format: 3
      roles:
        support: {}
        viewers: {}
        ops: {}
        reviewers: { reviewer: true }
        admins: { admin: true }
      users:
        - { certIdentity: CN=sue, displayName: Sue, roles: [support] }
        - { certIdentity: CN=vic, displayName: Vic, roles: [viewers] }
        - { certIdentity: CN=otto, displayName: Otto, roles: [ops] }
        - { certIdentity: CN=rita, displayName: Rita, roles: [reviewers] }
        - { certIdentity: CN=ann, displayName: Ann, roles: [admins] }
        - { certIdentity: CN=dave, displayName: Dave, roles: [support], enabled: false }
      zones:
        z:
          name: Z
          launch: { roles: { rules: { support: allow, viewers: deny } } }
          systems:
            s: { name: S }
        q: { name: Q }
        old: { name: Old, retired: true }
      tools:
        - { id: t1, name: T1, zone: z, system: s, runAs: me, executable: /bin/true }
        - { id: t2, name: T2, zone: z, system: s, runAs: me, executable: /bin/true, launch: { users: { rules: { CN=otto: deny } } } }
        - { id: closed, name: Closed, zone: z, system: s, runAs: me, executable: /bin/true, launch: { all: deny } }
        - id: own
          name: Own
          zone: z
          system: s
          runAs: me
          executable: /bin/true
          launch: { roles: { mode: replace, rules: { ops: allow } } }
        - { id: lone, name: Lone, zone: q, runAs: me, executable: /bin/true }
        - { id: gone, name: Gone, zone: old, runAs: me, executable: /bin/true, retired: true }
      """;

  private static final Snapshot BEFORE = EffectiveAccessTest.stored(FILE);
  private static final String Z = ToolPath.zoneId("z");
  private static final String S = ToolPath.systemId("z", "s");

  private static String id(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  private static Tier merge(Entry... rules) {
    return new Tier("MERGE", List.of(rules));
  }

  private static Tier replace(Entry... rules) {
    return new Tier("REPLACE", List.of(rules));
  }

  private static Entry allow(String target) {
    return new Entry(target, "ALLOW");
  }

  private static Entry deny(String target) {
    return new Entry(target, "DENY");
  }

  private static RuleEdit roles(String scopeId, Tier roles) {
    return new RuleEdit(scopeId, null, roles, Tier.inherit());
  }

  private static List<Configuration.Change> changes(Snapshot before, Snapshot after) {
    return Configuration.changes(before.items(), after.items());
  }

  /** What changes for them: by tool, whether they may launch it now. */
  private static Map<String, Boolean> gains(Snapshot before, Snapshot after, String identity) {
    Map<String, Boolean> byTool = new TreeMap<>();
    EffectiveAccess.changes(before, after, identity, null).forEach(c -> byTool.put(c.tool().id(), c.allowed()));
    return byTool;
  }

  private static List<String> names(List<RuleView.Person> people) {
    return people.stream().map(RuleView.Person::displayName).toList();
  }

  private static Snapshot withLaunch(Snapshot snapshot, String scopeId, Snapshot.Launch stored) {
    Map<String, Snapshot.Launch> launch = new TreeMap<>(snapshot.launch());
    launch.put(scopeId, stored);
    return new Snapshot(
        snapshot.users(), snapshot.roles(), snapshot.scopes(), snapshot.tools(), snapshot.latestVersions(), launch,
        snapshot.variants());
  }

  @Test
  void refusesDuplicateAndUnknownTargetsInvalidModesAndMalformedDecisions() {
    String sue = id(BEFORE, "CN=sue");
    RuleEdit edit =
        new RuleEdit(
            Z, "allow",
            new Tier("SOMETIMES", List.of(allow("viewers"), deny("viewers"), allow("nobody"), new Entry("support", "MAYBE"),
                new Entry("ops", ""), new Entry("", "ALLOW"))),
            replace(allow(sue), deny("no-such-id"), allow(sue), new Entry("x".repeat(100), "DENY")));
    var invalid = assertThrows(AdminWriter.Invalid.class, () -> edit.apply(BEFORE));
    assertEquals(
        List.of(
            "the rule for all has to be ALLOW or DENY, or left out to inherit it",
            "the mode of roles has to be MERGE or REPLACE",
            "roles: there's no role \"nobody\"",
            "roles: the decision for support has to be ALLOW or DENY",
            "roles: the decision for ops has to be ALLOW or DENY",
            "roles: there's no role \"\"",
            "roles: viewers has more than one rule",
            "users: there's no user with the ID \"no-such-id\"",
            "users: there's no user with the ID \"" + "x".repeat(64) + "…\"",
            "users: " + sue + " has more than one rule"),
        invalid.problems());
    // Decisions and modes as the API has them, not as the import also takes them
    assertThrows(AdminWriter.Invalid.class, () -> roles(Z, merge(new Entry("support", "allow"))).apply(BEFORE));
    assertThrows(AdminWriter.Invalid.class, () -> roles(Z, new Tier("merge", List.of())).apply(BEFORE));
    // What's left out is refused, not read as none, and nothing else is checked as if it were
    var missing =
        assertThrows(
            AdminWriter.Invalid.class,
            () -> new RuleEdit(Z, null, new Tier("MERGE", null), Tier.missing()).apply(BEFORE));
    assertEquals(
        List.of(
            "roles: the rules have to be given, as an empty list for none",
            "the mode of users has to be MERGE or REPLACE",
            "users: the rules have to be given, as an empty list for none"),
        missing.problems());
    var nullEntry =
        assertThrows(
            AdminWriter.Invalid.class,
            () -> roles(Z, new Tier("MERGE", java.util.Arrays.asList(allow("support"), null, null))).apply(BEFORE));
    assertEquals(List.of("roles: a rule can't be null"), nullEntry.problems());
    // A user's rule is by their ID, not their identity
    assertThrows(
        AdminWriter.Invalid.class,
        () -> new RuleEdit(Z, null, Tier.inherit(), merge(allow("CN=sue"))).apply(BEFORE));
    // Nothing of what's retired, nor of what isn't there
    var retired = assertThrows(AdminWriter.Invalid.class, () -> roles(ToolPath.toolId("gone"), merge()).apply(BEFORE));
    assertEquals(List.of("its rules can't be changed in the browser while it, or what it's in, is retired"), retired.problems());
    assertThrows(AdminWriter.Invalid.class, () -> roles(ToolPath.zoneId("old"), merge(allow("ops"))).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> roles(ToolPath.zoneId("nowhere"), merge()).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> roles(ToolPath.toolId("nothing"), merge()).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> roles(ToolPath.systemId("q", "s"), merge()).apply(BEFORE));
  }

  @Test
  void anUnchangedBlockChangesNothing() {
    Snapshot same = roles(Z, merge(allow("support"), deny("viewers"))).apply(BEFORE);
    assertEquals(BEFORE.launch(), same.launch());
    assertEquals(List.of(), changes(BEFORE, same));
    // Nor does a scope without rules that's given none
    Snapshot none = roles(ToolPath.toolId("t1"), merge()).apply(BEFORE);
    assertEquals(BEFORE.launch(), none.launch());
    assertFalse(none.launch().containsKey(ToolPath.toolId("t1")));
  }

  @Test
  void aBlockThatInheritsEverythingRemovesTheRules() {
    String t2 = ToolPath.toolId("t2");
    RuleEdit edit = new RuleEdit(t2, null, Tier.inherit(), Tier.inherit());
    Snapshot after = edit.apply(BEFORE);
    assertFalse(after.launch().containsKey(t2));
    assertEquals(List.of(new Configuration.Item("TOOL", t2)), changes(BEFORE, after).stream().map(Configuration.Change::item).toList());
    assertEquals("Changed launch rules of tool t2 in the browser: users CN=otto deny → none", edit.summary(BEFORE, after));
    assertEquals(t2, edit.subject(after));
    // Otto's own Deny goes, but nothing allows him T2: nothing changes for him
    assertEquals(Map.of(), gains(BEFORE, after, "CN=otto"));
  }

  @Test
  void keepsAnEmptyReplacement() {
    String own = ToolPath.toolId("own");
    RuleEdit edit = roles(own, replace());
    Snapshot after = edit.apply(BEFORE);
    assertEquals(new Snapshot.Launch(null, 1, Map.of(), 0, Map.of()), after.launch().get(own));
    assertEquals("Changed launch rules of tool own in the browser: roles ops allow → none", edit.summary(BEFORE, after));
    // Otto loses it, and what's inherited doesn't come back: Sue's support Allow is still cut off
    assertEquals(Map.of("own", false), gains(BEFORE, after, "CN=otto"));
    assertEquals(Map.of(), gains(BEFORE, after, "CN=sue"));
  }

  @Test
  void anAllowAtAParentReachesEveryToolBelowButOneThatReplaces() {
    // Viewers allowed on S: nearer than Z's Deny, on every tool in S, but not on Own, whose roles' rules replace
    Snapshot after = roles(S, merge(allow("viewers"))).apply(BEFORE);
    assertEquals(Map.of("closed", true, "t1", true, "t2", true), gains(BEFORE, after, "CN=vic"));
    assertEquals(Map.of(), gains(BEFORE, after, "CN=sue"));
    // Ops allowed on Z: Otto gains what nothing nearer denies him
    Snapshot ops = roles(Z, merge(allow("support"), deny("viewers"), allow("ops"))).apply(BEFORE);
    assertEquals(Map.of("closed", true, "t1", true), gains(BEFORE, ops, "CN=otto"));
  }

  @Test
  void anAddedAllAllowSaysWhoItLetsInWhoCouldAndWhoStaysOut() {
    RuleEdit edit = new RuleEdit(S, "ALLOW", Tier.inherit(), Tier.inherit());
    Snapshot after = edit.apply(BEFORE);
    List<RuleEdit.AllAllow> allAllow = edit.rules(BEFORE, after, null).allAllow();
    // Not Closed, whose own rule for all decides there
    assertEquals(List.of("Own", "T1", "T2"), allAllow.stream().map(a -> a.tool().name()).toList());
    RuleEdit.AllAllow t1 = allAllow.get(1);
    assertEquals(List.of("Ann", "Otto", "Rita"), names(t1.newly()));
    assertEquals(List.of("Sue"), names(t1.already()));
    assertEquals(List.of(new RuleEdit.Kept(RuleView.person(BEFORE.users().get("CN=vic"), null), LaunchRules.Tier.ROLE,
        List.of("viewers"))), t1.denied());
    // Otto's own Deny keeps him out of T2, and viewers' keeps Vic out
    RuleEdit.AllAllow t2 = allAllow.get(2);
    assertEquals(List.of("Ann", "Rita"), names(t2.newly()));
    assertEquals(List.of("Sue"), names(t2.already()));
    assertEquals(
        List.of("Otto USER []", "Vic ROLE [viewers]"),
        t2.denied().stream().map(k -> k.person().displayName() + " " + k.tier() + " " + k.roles()).toList());
    // On Own, whose roles' rules replace, Sue and Vic are let in: their roles' rules don't reach it
    RuleEdit.AllAllow own = allAllow.get(0);
    assertEquals(List.of("Ann", "Rita", "Sue", "Vic"), names(own.newly()));
    assertEquals(List.of("Otto"), names(own.already()));
    assertEquals(List.of(), own.denied());
    // Dave is disabled: not listed
    assertTrue(allAllow.stream().noneMatch(a -> names(a.newly()).contains("Dave") || names(a.already()).contains("Dave")));
    // Nothing to say for all: deny, or for an all: allow that's there already
    assertEquals(List.of(), new RuleEdit(S, "DENY", Tier.inherit(), Tier.inherit()).rules(BEFORE, BEFORE, null).allAllow());
    Snapshot again = new RuleEdit(S, "ALLOW", merge(allow("ops")), Tier.inherit()).apply(after);
    assertEquals(List.of(), new RuleEdit(S, "ALLOW", merge(allow("ops")), Tier.inherit()).rules(after, again, null).allAllow());
  }

  @Test
  void removingADenyIsAGain() {
    // Otto's own Deny
    Snapshot withoutOttos = new RuleEdit(ToolPath.toolId("t2"), "ALLOW", Tier.inherit(), Tier.inherit()).apply(BEFORE);
    Snapshot ottoDenied = new RuleEdit(ToolPath.toolId("t2"), "ALLOW", Tier.inherit(), merge(deny(id(BEFORE, "CN=otto")))).apply(BEFORE);
    assertEquals(Map.of("t2", true), gains(ottoDenied, withoutOttos, "CN=otto"));
    // Viewers' Deny, under an Allow for all
    Snapshot open = new RuleEdit(Z, "ALLOW", merge(allow("support"), deny("viewers")), Tier.inherit()).apply(BEFORE);
    Snapshot undenied = new RuleEdit(Z, "ALLOW", merge(allow("support")), Tier.inherit()).apply(open);
    assertEquals(Map.of("t1", true, "t2", true), gains(open, undenied, "CN=vic"));
  }

  @Test
  void replaceToMergeLetsWhatsInheritedBackIn() {
    String own = ToolPath.toolId("own");
    Snapshot merged = roles(own, merge(allow("ops"))).apply(BEFORE);
    assertEquals(Map.of("own", true), gains(BEFORE, merged, "CN=sue"));
    // Viewers' inherited Deny comes back too: nothing for Vic
    assertEquals(Map.of(), gains(BEFORE, merged, "CN=vic"));
    assertEquals(
        "Changed launch rules of tool own in the browser: roles replace → merge",
        roles(own, merge(allow("ops"))).summary(BEFORE, merged));
  }

  @Test
  void mergeToReplaceNarrowsAndCanWiden() {
    String t1 = ToolPath.toolId("t1");
    // Without an Allow for all, Sue loses what support's inherited Allow gave
    Snapshot narrowed = roles(t1, replace()).apply(BEFORE);
    assertEquals(Map.of("t1", false), gains(BEFORE, narrowed, "CN=sue"));
    // With one, Vic gains, as viewers' inherited Deny no longer keeps him out; Sue keeps it, by the rule for all
    Snapshot open = new RuleEdit(Z, "ALLOW", merge(allow("support"), deny("viewers")), Tier.inherit()).apply(BEFORE);
    Snapshot replaced = roles(t1, replace()).apply(open);
    assertEquals(Map.of("t1", true), gains(open, replaced, "CN=vic"));
    assertEquals(Map.of(), gains(open, replaced, "CN=sue"));
  }

  @Test
  void aReviewerWhoGainsAToolSeesOthersRecordingsToBeConfirmed() {
    Snapshot after = roles(ToolPath.zoneId("q"), merge(allow("reviewers"))).apply(BEFORE);
    List<Exposure.Group> groups = Exposure.groups(BEFORE, after, null);
    assertEquals(1, groups.size());
    assertEquals(Set.of(id(BEFORE, "CN=rita")), groups.get(0).people());
    assertTrue(groups.get(0).condition().contains("lone"), groups.get(0).condition());
    // Counted through 1,001, and asked again for more than was confirmed
    Impact many =
        new Impact(List.of(), List.of(), false, List.of(), 0, TerminalStore.COUNTED, List.of(), List.of(), "", null,
            List.of(), List.of("CN=rita"), new RuleEdit.Notice(List.of(), List.of()));
    assertEquals(List.of(Confirmation.RECORDINGS), many.needs());
    assertTrue(many.exposureCapped());
    assertFalse(many.isConfirmed(new Confirmed(false, false, TerminalStore.COUNTED - 1)));
    assertTrue(many.isConfirmed(new Confirmed(false, false, TerminalStore.COUNTED)));
    // Ops on Q: nobody sees more
    assertEquals(List.of(), Exposure.groups(BEFORE, roles(ToolPath.zoneId("q"), merge(allow("ops"))).apply(BEFORE), null));
  }

  @Test
  void replacingDamagedRulesHasToBeConfirmedAndNothingElseOfThemChanges() {
    String q = ToolPath.zoneId("q");
    Snapshot damaged =
        withLaunch(
            withLaunch(
                BEFORE, Z,
                new Snapshot.Launch("MAYBE", 2, Map.of("support", "allow", "gone", "ALLOW", "viewers", "DENY"), 0,
                    Map.of("no-such-user", "DENY"))),
            q, new Snapshot.Launch(null, 0, Map.of("ops", "Maybe"), 0, Map.of()));
    // Adding a rule for Sue on Z: the whole block is replaced, so each damaged rule is replaced or removed
    String sue = id(BEFORE, "CN=sue");
    RuleEdit edit = new RuleEdit(Z, null, merge(allow("support"), deny("viewers")), merge(allow(sue)));
    Snapshot after = edit.apply(damaged);
    RuleEdit.Notice notice = edit.rules(damaged, after, null);
    String unreadable = "it isn't valid, so it denies";
    String nobody = "it's for a role or person that isn't there, so it's for nobody";
    assertEquals(
        List.of(
            new RuleEdit.Damaged(LaunchRules.Tier.ALL, null, null, false, unreadable, null),
            new RuleEdit.Damaged(LaunchRules.Tier.ROLE, null, null, true,
                "it's stored as neither merge nor replace, so it replaces", "MERGE"),
            new RuleEdit.Damaged(LaunchRules.Tier.ROLE, "gone", null, false, nobody, null),
            new RuleEdit.Damaged(LaunchRules.Tier.ROLE, "support", null, false, unreadable, "ALLOW"),
            new RuleEdit.Damaged(LaunchRules.Tier.USER, "no-such-user", null, false, nobody, null)),
        notice.damaged());
    // So it's asked
    Impact impact =
        new Impact(List.of(), List.of(), false, List.of(), 0, 0, List.of(), List.of(), "", null, List.of(), List.of(), notice);
    assertEquals(List.of(Confirmation.DAMAGED), impact.needs());
    assertFalse(impact.isConfirmed(Confirmed.NOTHING));
    assertFalse(impact.isConfirmed(new Confirmed(true, true, Integer.MAX_VALUE, true)));
    assertTrue(impact.isConfirmed(new Confirmed(false, false, 0, false, true)));
    // Q's damaged rule is as it was, and so is everything but Z's rules
    assertEquals(damaged.launch().get(q), after.launch().get(q));
    assertEquals(
        List.of(new Configuration.Item("ZONE", Z)), changes(damaged, after).stream().map(Configuration.Change::item).toList());
    // The audit summary says what was damaged, never a value that isn't valid. A valid one, for a target that isn't
    // there, is said as it is
    String summary = edit.summary(damaged, after);
    assertEquals(
        "Changed launch rules of zone z in the browser: all damaged → none, roles damaged → merge, roles gone allow → none,"
            + " roles support damaged → allow, users CN=sue none → allow, users someone who isn't there deny → none",
        summary);
    assertFalse(summary.contains("MAYBE") || summary.contains("Maybe") || summary.contains("no-such-user"), summary);
    // Writing what the gateway reads anyway is still the admin's decision: Q's ops as DENY
    RuleEdit normalized = roles(q, merge(deny("ops")));
    RuleEdit.Notice asRead = normalized.rules(damaged, normalized.apply(damaged), null);
    assertEquals(List.of(new RuleEdit.Damaged(LaunchRules.Tier.ROLE, "ops", null, false, unreadable, "DENY")), asRead.damaged());
    // Without damage, nothing is asked
    RuleEdit clean = roles(q, merge(allow("ops")));
    assertEquals(List.of(), clean.rules(BEFORE, clean.apply(BEFORE), null).damaged());
  }

  /** The history says that a damaged decision or mode changed, never what's stored, and still sees every change. */
  @Test
  void theHistoryNeverHasADamagedValue() {
    Snapshot damaged =
        withLaunch(BEFORE, Z, new Snapshot.Launch("MAYBE", 2, Map.of("support", "allow", "viewers", "DENY"), 7, Map.of()));
    String sue = id(BEFORE, "CN=sue");
    Snapshot after = new RuleEdit(Z, "DENY", merge(allow("support"), deny("viewers")), merge(allow(sue))).apply(damaged);
    List<Configuration.Change> saved = changes(damaged, after);
    assertEquals(1, saved.size());
    assertEquals(
        "{\"launch\":{\"all\":{\"hidden\":\"changed\"},"
            + "\"roles\":{\"replace\":{\"hidden\":\"changed\"},\"rules\":{\"support\":{\"hidden\":\"changed\"}}},"
            + "\"users\":{\"replace\":{\"hidden\":\"changed\"},\"rules\":{\"" + sue + "\":{\"after\":\"ALLOW\"}}}}}",
        saved.get(0).details());
    // From one damaged value to another, as an import can write it: changed, and still not said
    Snapshot otherwise =
        withLaunch(BEFORE, Z, new Snapshot.Launch("maybe", 3, Map.of("support", "Allow", "viewers", "DENY"), 7, Map.of()));
    List<Configuration.Change> imported = changes(damaged, otherwise);
    assertEquals(1, imported.size());
    String details = imported.get(0).details();
    assertEquals(
        "{\"launch\":{\"all\":{\"hidden\":\"changed\"},"
            + "\"roles\":{\"replace\":{\"hidden\":\"changed\"},\"rules\":{\"support\":{\"hidden\":\"changed\"}}}}}",
        details);
    // A damaged rule that's added or removed says only that
    Snapshot added = withLaunch(BEFORE, ToolPath.toolId("t1"), new Snapshot.Launch(null, 0, Map.of("ops", "yes"), 0, Map.of()));
    assertEquals(
        "{\"launch\":{\"roles\":{\"replace\":{\"after\":false},\"rules\":{\"ops\":{\"hidden\":\"added\"}}}}}",
        changes(BEFORE, added).get(0).details());
    // Valid values are as they were
    assertEquals(
        List.of(),
        changes(damaged, withLaunch(BEFORE, Z, new Snapshot.Launch("MAYBE", 2, Map.of("support", "allow", "viewers", "DENY"), 7, Map.of()))));
  }

  /** A disabled recovery admin signs in, also in what's asked of damaged rules. */
  @Test
  void aDamagedRuleForTheRecoveryAdminSaysTheySignIn() {
    String dave = id(BEFORE, "CN=dave");
    Snapshot damaged = withLaunch(BEFORE, Z, new Snapshot.Launch(null, 0, Map.of(), 0, Map.of(dave, "deny")));
    RuleEdit edit = new RuleEdit(Z, null, Tier.inherit(), merge(allow(dave)));
    Snapshot after = edit.apply(damaged);
    RuleView.Person asAdmin = edit.rules(damaged, after, "CN=dave").damaged().get(0).person();
    assertNotNull(asAdmin);
    assertTrue(asAdmin.signsIn());
    RuleView.Person disabled = edit.rules(damaged, after, "CN=someone-else").damaged().get(0).person();
    assertNotNull(disabled);
    assertFalse(disabled.signsIn());
  }

  @Test
  void namesUsersByIdentityAndScopesByKind() {
    String t1 = ToolPath.toolId("t1");
    RuleEdit edit = new RuleEdit(t1, null, Tier.inherit(), replace(allow(id(BEFORE, "CN=sue"))));
    Snapshot after = edit.apply(BEFORE);
    assertEquals(
        new Snapshot.Launch(null, 0, Map.of(), 1, Map.of(id(BEFORE, "CN=sue"), "ALLOW")), after.launch().get(t1));
    assertEquals(
        "Changed launch rules of tool t1 in the browser: users merge → replace, users CN=sue none → allow",
        edit.summary(BEFORE, after));
    assertEquals("system z/s", RuleEdit.label(S));
    assertEquals("zone z", RuleEdit.label(Z));
    assertEquals(
        "Changed launch rules of system z/s in the browser: all none → deny",
        new RuleEdit(S, "DENY", Tier.inherit(), Tier.inherit()).summary(BEFORE, new RuleEdit(S, "DENY", Tier.inherit(), Tier.inherit()).apply(BEFORE)));
    assertNull(BEFORE.launch().get(S));
  }
}
