package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.RuleView.Details;
import com.terminalia.db.RuleView.Own;
import com.terminalia.db.RuleView.Reaching;
import com.terminalia.tool.LaunchRules.Decision;
import com.terminalia.tool.LaunchRules.Tier;
import com.terminalia.tool.Limit;
import com.terminalia.tool.ToolPath;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** What the rules editor shows of a zone, system or tool. Without a database. */
class RuleViewTest {
  /** Permission rules' mixed-mode example, on a command, with the people of its compact view. */
  private static final String COMPACT =
      """
      format: 3
      roles:
        master: {}
        apprentice: {}
      users:
        - { certIdentity: CN=jimmy, displayName: Jimmy, roles: [apprentice] }
        - { certIdentity: CN=billy, displayName: Billy, roles: [master] }
        - { certIdentity: CN=alice, displayName: Alice, roles: [master] }
        - { certIdentity: CN=bob, displayName: Bob, roles: [master, apprentice] }
        - { certIdentity: CN=carol, displayName: Carol }
      zones:
        z: { name: Z }
      tools:
        - id: cmd
          name: Command
          zone: z
          runAs: me
          executable: /bin/true
          launch:
            all: deny
            roles: { rules: { master: allow, apprentice: deny } }
            users: { mode: replace, rules: { CN=jimmy: allow, CN=billy: deny } }
      """;

  /** Zone, system and tools whose rules matter, or don't, in each way Permission rules names. */
  private static final String EFFECTS =
      """
      format: 3
      roles:
        support: {}
        viewers: {}
        a: {}
        b: {}
        ops: {}
      users:
        - { certIdentity: CN=sue, displayName: Sue, roles: [support, viewers] }
        - { certIdentity: CN=xena, displayName: Xena, roles: [a, b] }
        - { certIdentity: CN=otto, displayName: Otto, roles: [ops] }
        - { certIdentity: CN=dave, displayName: Dave, enabled: false }
        - { certIdentity: CN=root, displayName: Root, enabled: false }
      zones:
        z:
          name: Z
          launch: { all: allow, roles: { rules: { support: allow } } }
          systems:
            s: { name: S, launch: { roles: { rules: { support: deny } } } }
        quiet:
          name: Quiet
          systems:
            shadowed: { name: Shadowed, launch: { roles: { rules: { ops: allow } } } }
        many:
          name: Many
          launch: { roles: { rules: { ops: allow } } }
        old: { name: Old, retired: true, systems: { gone: { name: Gone, retired: true } } }
      tools:
        - { id: in-s, name: In S, zone: z, system: s, runAs: me, executable: /bin/true }
        # A role Deny with nothing to cancel, an all: deny with no Allow for all to cancel, a replacement with nothing
        # to cut off
        - id: nothing
          name: Nothing
          zone: quiet
          runAs: me
          executable: /bin/true
          launch: { all: deny, roles: { mode: replace, rules: { viewers: deny } } }
        # Two Allows for Xena: either one alone still lets her
        - id: both
          name: Both
          zone: quiet
          runAs: me
          executable: /bin/true
          launch: { roles: { rules: { a: allow, b: allow } } }
        # The system's Allow for ops is shadowed by the tool's Deny, the only tool there
        - id: under
          name: Under
          zone: quiet
          system: shadowed
          runAs: me
          executable: /bin/true
          launch: { roles: { rules: { ops: deny } } }
        # The zone's Allow for ops matters for one tool of the two
        - { id: one, name: One, zone: many, runAs: me, executable: /bin/true, launch: { roles: { rules: { ops: deny } } } }
        - { id: two, name: Two, zone: many, runAs: me, executable: /bin/true }
        # Dave is disabled: his rule lets nobody launch anything
        - id: daves
          name: Dave's
          zone: quiet
          runAs: me
          executable: /bin/true
          launch: { all: allow, users: { rules: { CN=dave: deny, CN=root: deny } } }
        - { id: retired, name: Retired, zone: quiet, runAs: me, executable: /bin/true, retired: true, launch: { roles: { rules: { ops: allow } } } }
        - { id: old-tool, name: Old tool, zone: old, system: gone, runAs: me, executable: /bin/true, retired: true }
      """;

  private static Snapshot stored(String yaml) {
    return EffectiveAccessTest.stored(yaml);
  }

  private static Details view(Snapshot snapshot, String scopeId, String admin) {
    return RuleView.of(snapshot, scopeId, admin).orElseThrow(() -> new AssertionError(scopeId));
  }

  private static Details view(Snapshot snapshot, String scopeId) {
    return view(snapshot, scopeId, null);
  }

  private static EffectiveAccess.Launch launchOf(Details details, String name) {
    return details.people().stream()
        .filter(p -> p.person().displayName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " isn't in " + details.people()))
        .launch();
  }

  private static Own own(List<Own> rules, String target) {
    return rules.stream().filter(r -> target.equals(r.target())).findFirst().orElseThrow(() -> new AssertionError(target));
  }

  private static String id(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  /** The rules that reach it, compactly, as "TIER target DECISION from-scope-id". */
  private static List<String> compact(List<Reaching> rules) {
    return rules.stream()
        .map(r -> r.tier() + " " + (r.person() != null ? r.person().certIdentity() : String.valueOf(r.target())) + " "
            + r.decision() + " " + r.scope().id())
        .toList();
  }

  @Test
  void explainsEachPersonAsTheCompactViewDoes() {
    Snapshot snapshot = stored(COMPACT);
    Details cmd = view(snapshot, ToolPath.toolId("cmd"));
    assertEquals(
        List.of("ALL null DENY cmd", "ROLE apprentice DENY cmd", "ROLE master ALLOW cmd", "USER CN=billy DENY cmd",
            "USER CN=jimmy ALLOW cmd"),
        compact(cmd.effective()));
    // A zone has nothing to inherit, and this tool inherits nothing from it
    assertEquals(List.of(), cmd.inherited());
    assertEquals(5, cmd.signingIn());
    assertEquals(List.of("Alice", "Billy", "Bob", "Carol", "Jimmy"),
        cmd.people().stream().map(p -> p.person().displayName()).toList());

    // Jimmy and Billy: their direct rule decides
    assertTrue(launchOf(cmd, "Jimmy").allowed());
    assertEquals(Tier.USER, launchOf(cmd, "Jimmy").decidedBy());
    assertFalse(launchOf(cmd, "Billy").allowed());
    assertEquals(Tier.USER, launchOf(cmd, "Billy").decidedBy());
    // Alice: Master allows
    assertTrue(launchOf(cmd, "Alice").allowed());
    assertEquals(Tier.ROLE, launchOf(cmd, "Alice").decidedBy());
    // Bob: Master allows, so Apprentice can't cancel it; the Deny is overridden, not a source
    EffectiveAccess.Launch bob = launchOf(cmd, "Bob");
    assertTrue(bob.allowed());
    assertEquals(List.of("master"), bob.sources().stream().map(EffectiveAccess.LaunchSource::role).toList());
    assertTrue(bob.overridden().stream().anyMatch(o -> "apprentice".equals(o.role()) && o.decision() == Decision.DENY),
        bob.toString());
    // Carol: the explicit Deny for all decides, which the view names, though default deny would say the same
    EffectiveAccess.Launch carol = launchOf(cmd, "Carol");
    assertFalse(carol.allowed());
    assertEquals(Tier.ALL, carol.decidedBy());
    assertEquals(EffectiveAccess.Denial.ALL, carol.denial());
  }

  @Test
  void showsWhatIsInheritedApartFromWhatReaches() {
    Snapshot snapshot = stored(EFFECTS);
    // S's Deny for support hides the zone's Allow: it's in what S inherits, and not in what reaches S
    Details s = view(snapshot, ToolPath.systemId("z", "s"));
    assertEquals(List.of("ALL null ALLOW z", "ROLE support ALLOW z"), compact(s.inherited()));
    assertEquals(List.of("ALL null ALLOW z", "ROLE support DENY s"), compact(s.effective()));
    assertEquals(Decision.DENY, own(s.own().roles().rules(), "support").decision());
    // A tool in S inherits what reaches S
    Details inS = view(snapshot, ToolPath.toolId("in-s"));
    assertEquals(compact(s.effective()), compact(inS.inherited()));
    // The zone inherits nothing
    assertEquals(List.of(), view(snapshot, ToolPath.zoneId("z")).inherited());
    // Sue is in support and viewers: support's Deny on S decides for In S
    assertFalse(launchOf(inS, "Sue").allowed());
    assertEquals(EffectiveAccess.Denial.INHERITED, launchOf(inS, "Sue").denial());
  }

  @Test
  void marksRulesThatChangeNoOnesLaunchToday() {
    Snapshot snapshot = stored(EFFECTS);
    // A role Deny with no Allow to cancel and no Allow for all, an all: deny with no Allow for all, and a replacement
    // with nothing inherited to cut off
    Details nothing = view(snapshot, ToolPath.toolId("nothing"));
    assertTrue(own(nothing.own().roles().rules(), "viewers").ineffective(), nothing.own().toString());
    assertTrue(nothing.own().all().ineffective(), nothing.own().toString());
    assertTrue(nothing.own().roles().ineffective(), nothing.own().toString());
    assertFalse(nothing.own().users().ineffective());

    // Either of two Allows alone still lets Xena: each is ineffective, though removing one changes the explanation
    Details both = view(snapshot, ToolPath.toolId("both"));
    assertTrue(own(both.own().roles().rules(), "a").ineffective());
    assertTrue(own(both.own().roles().rules(), "b").ineffective());
    assertEquals(2, launchOf(both, "Xena").sources().size());

    // Shadowed by the Deny on the only tool below
    Details shadowed = view(snapshot, ToolPath.systemId("quiet", "shadowed"));
    assertTrue(own(shadowed.own().roles().rules(), "ops").ineffective());
    // While the tool's Deny matters: without it, the system's Allow lets Otto
    assertFalse(own(view(snapshot, ToolPath.toolId("under")).own().roles().rules(), "ops").ineffective());

    // The zone's Allow matters for one tool of two
    Details many = view(snapshot, ToolPath.zoneId("many"));
    assertFalse(own(many.own().roles().rules(), "ops").ineffective());
    assertEquals(List.of("One 0", "Two 1"), many.tools().stream().map(t -> t.tool().name() + " " + t.allowed()).toList());

    // S's Deny for support matters: without it, the zone's Allow lets Sue
    assertFalse(own(view(snapshot, ToolPath.systemId("z", "s")).own().roles().rules(), "support").ineffective());
  }

  @Test
  void aRuleOfAToolThatCantBeUsedHasNoEffect() {
    Snapshot snapshot = stored(EFFECTS);
    assertFalse(own(view(snapshot, ToolPath.zoneId("many")).own().roles().rules(), "ops").ineffective());
    // Two can't be used now: the zone's Allow lets nobody launch anything any more, whatever the rules say
    Snapshot broken = defined(snapshot, "two", d -> d.put("recording", "OFF"));
    Details many = view(broken, ToolPath.zoneId("many"));
    assertTrue(own(many.own().roles().rules(), "ops").ineffective(), many.own().toString());
    assertEquals(List.of("One true 0", "Two false 0"),
        many.tools().stream().map(t -> t.tool().name() + " " + t.usable() + " " + t.allowed()).toList());
    // Who can't launch it is told why, with the rules that allow it and no denial made up
    EffectiveAccess.Launch otto = launchOf(view(broken, ToolPath.toolId("two")), "Otto");
    assertFalse(otto.allowed());
    assertNull(otto.denial());
    assertFalse(otto.problems().isEmpty());
  }

  @Test
  void countsEveryoneWhoMaySignInAndMarksRulesForOthers() {
    Snapshot snapshot = stored(EFFECTS);
    // Root is disabled, but the settings name them as the admin: they count. Dave doesn't
    Details daves = view(snapshot, ToolPath.toolId("daves"), "CN=root");
    assertEquals(List.of("Otto", "Root", "Sue", "Xena"),
        daves.people().stream().map(p -> p.person().displayName()).toList());
    // Dave's rule is for someone disabled: that's said by their person, not by marking it as having no effect
    Own dave = own(daves.own().users().rules(), id(snapshot, "CN=dave"));
    assertFalse(dave.person().signsIn());
    assertFalse(dave.ineffective());
    Own root = own(daves.own().users().rules(), id(snapshot, "CN=root"));
    assertTrue(root.person().signsIn());
    assertFalse(root.ineffective());
    assertFalse(launchOf(daves, "Root").allowed());
    // Without that setting, nobody signs in as Root
    Details without = view(snapshot, ToolPath.toolId("daves"));
    assertEquals(3, without.signingIn());
    Own disabledRoot = own(without.own().users().rules(), id(snapshot, "CN=root"));
    assertFalse(disabledRoot.person().signsIn());
    assertFalse(disabledRoot.ineffective());
  }

  @Test
  void showsDamagedRulesAsTheGatewayReadsThem() {
    Snapshot snapshot = stored(EFFECTS);
    Map<String, Snapshot.Launch> launch = new TreeMap<>(snapshot.launch());
    launch.put(
        ToolPath.toolId("two"),
        new Snapshot.Launch("MAYBE", 2, Map.of("ops", "allow", "gone", "ALLOW"), 0, Map.of("no-such-user", "DENY")));
    Snapshot damaged = new Snapshot(
        snapshot.users(), snapshot.roles(), snapshot.scopes(), snapshot.tools(), snapshot.latestVersions(), launch,
        snapshot.variants());
    RuleView.OwnRules own = view(damaged, ToolPath.toolId("two")).own();
    assertTrue(own.damaged());
    // What the gateway can't read denies, and any number but 0 replaces
    assertEquals(Decision.DENY, own.all().decision());
    assertEquals("it isn't valid, so it denies", own.all().problem());
    assertEquals(RuleView.Mode.REPLACE, own.roles().mode());
    assertEquals("it's stored as neither merge nor replace, so it replaces", own.roles().problem());
    assertEquals(Decision.DENY, own(own.roles().rules(), "ops").decision());
    assertEquals("it isn't valid, so it denies", own(own.roles().rules(), "ops").problem());
    assertEquals("it's for a role or person that isn't there, so it's for nobody", own(own.roles().rules(), "gone").problem());
    Own nobody = own(own.users().rules(), "no-such-user");
    assertNull(nobody.person());
    assertEquals("it's for a role or person that isn't there, so it's for nobody", nobody.problem());
    // Otto may not launch Two: the unreadable Allow for ops denies, as the gateway has it
    assertFalse(launchOf(view(damaged, ToolPath.toolId("two")), "Otto").allowed());
    // The tree marks it
    RuleView.Node many = RuleView.tree(damaged).stream().filter(n -> n.scope().id().equals("many")).findFirst().orElseThrow();
    RuleView.Node two = many.children().stream().filter(n -> n.scope().id().equals("two")).findFirst().orElseThrow();
    assertTrue(two.ownRules() && two.damaged(), two.toString());
    assertFalse(view(snapshot, ToolPath.toolId("two")).own().damaged());
  }

  @Test
  void keepsDamagedRulesMarkedWhereTheyReach() {
    Snapshot snapshot = stored(EFFECTS);
    String z = ToolPath.zoneId("z");
    String s = ToolPath.systemId("z", "s");
    Snapshot damaged = withLaunch(
        snapshot, z, new Snapshot.Launch("MAYBE", 0, Map.of("support", "allow", "gone", "ALLOW"), 0, Map.of("no-such-user", "DENY")));
    // What S inherits from Z: each damaged rule marked, as the gateway reads it
    Details system = view(damaged, s);
    Reaching all = reaching(system.inherited(), "ALL", null);
    assertEquals(Decision.DENY, all.decision());
    assertEquals("it isn't valid, so it denies", all.problem());
    assertEquals("it isn't valid, so it denies", reaching(system.inherited(), "ROLE", "support").problem());
    assertEquals(Decision.DENY, reaching(system.inherited(), "ROLE", "support").decision());
    assertEquals("it's for a role or person that isn't there, so it's for nobody",
        reaching(system.inherited(), "ROLE", "gone").problem());
    Reaching nobody = reaching(system.inherited(), "USER", "no-such-user");
    assertNull(nobody.person());
    assertEquals("it's for a role or person that isn't there, so it's for nobody", nobody.problem());
    // What reaches S: S's own valid Deny for support has no problem; what's still Z's stays marked
    assertNull(reaching(system.effective(), "ROLE", "support").problem());
    assertEquals("s", reaching(system.effective(), "ROLE", "support").scope().id());
    assertEquals("it isn't valid, so it denies", reaching(system.effective(), "ALL", null).problem());
    assertEquals("it's for a role or person that isn't there, so it's for nobody",
        reaching(system.effective(), "ROLE", "gone").problem());
    assertFalse(system.own().damaged());
    assertEquals(List.of("z"), system.damagedAbove().stream().map(EffectiveAccess.Scope::id).toList());
    // A tool in S: still marked, two levels down, and nothing stored is sent
    Details tool = view(damaged, ToolPath.toolId("in-s"));
    assertEquals("it isn't valid, so it denies", reaching(tool.inherited(), "ALL", null).problem());
    assertEquals("it isn't valid, so it denies", reaching(tool.effective(), "ALL", null).problem());
    assertFalse(Json.write(tool).contains("MAYBE") || Json.write(tool).contains("\"allow\""), Json.write(tool));
    // A damaged mode is no rule that reaches, so the scope that has it is named
    Snapshot.Launch sStored = damaged.launch().get(s);
    Snapshot both = withLaunch(damaged, s, new Snapshot.Launch(sStored.all(), 2, sStored.roles(), 0, sStored.users()));
    assertEquals(List.of("z", "s"), view(both, ToolPath.toolId("in-s")).damagedAbove().stream().map(EffectiveAccess.Scope::id).toList());
    // Undamaged, nothing is marked
    Details clean = view(snapshot, ToolPath.toolId("in-s"));
    assertEquals(List.of(), clean.damagedAbove());
    assertTrue(clean.inherited().stream().allMatch(r -> r.problem() == null), clean.inherited().toString());
    assertTrue(clean.effective().stream().allMatch(r -> r.problem() == null), clean.effective().toString());
  }

  private static Reaching reaching(List<Reaching> rules, String tier, String target) {
    return rules.stream()
        .filter(r -> r.tier().name().equals(tier) && java.util.Objects.equals(target, r.target()))
        .findFirst()
        .orElseThrow(() -> new AssertionError(tier + " " + target + " in " + rules));
  }

  private static Snapshot withLaunch(Snapshot snapshot, String scopeId, Snapshot.Launch stored) {
    Map<String, Snapshot.Launch> launch = new TreeMap<>(snapshot.launch());
    launch.put(scopeId, stored);
    return new Snapshot(
        snapshot.users(), snapshot.roles(), snapshot.scopes(), snapshot.tools(), snapshot.latestVersions(), launch,
        snapshot.variants());
  }

  @Test
  void showsRetiredScopesWithoutLettingThemBeChanged() {
    Snapshot snapshot = stored(EFFECTS);
    Details retired = view(snapshot, ToolPath.toolId("retired"));
    assertFalse(retired.editable());
    assertTrue(retired.scope().retired());
    // Its kept rule is there, and nobody is listed, as nobody can launch it
    assertEquals(Decision.ALLOW, own(retired.own().roles().rules(), "ops").decision());
    assertEquals(List.of(), retired.people());
    // In a retired zone, also what isn't marked retired itself
    assertFalse(view(snapshot, ToolPath.systemId("old", "gone")).editable());
    assertTrue(view(snapshot, ToolPath.zoneId("z")).editable());
    // In the tree, with the rest
    List<String> zones = RuleView.tree(snapshot).stream().map(n -> n.scope().name() + (n.scope().retired() ? " (retired)" : "")).toList();
    assertEquals(List.of("General", "Many", "Old (retired)", "Quiet", "Z"), zones);
  }

  @Test
  void knowsOnlyScopesOfTheirKind() {
    Snapshot snapshot = stored(EFFECTS);
    assertTrue(RuleView.of(snapshot, ToolPath.zoneId("nowhere"), null).isEmpty());
    assertTrue(RuleView.of(snapshot, ToolPath.systemId("quiet", "s"), null).isEmpty());
    assertTrue(RuleView.of(snapshot, ToolPath.toolId("nothing-like-it"), null).isEmpty());
    // A zone's systems first, then its tools, each by name
    RuleView.Node quiet = RuleView.tree(snapshot).stream().filter(n -> n.scope().id().equals("quiet")).findFirst().orElseThrow();
    assertEquals(List.of("Shadowed", "Both", "Dave's", "Nothing", "Retired"),
        quiet.children().stream().map(n -> n.scope().name()).toList());
  }

  @Test
  void explainsAVariantByItsOwnRulesAndHidesSensitiveLimits() {
    Snapshot snapshot = stored(EffectiveAccessTest.FILE);
    Snapshot damaged = defined(snapshot, "verify-backup-support", d -> {
      for (var param : d.get("params")) {
        if (param.get("name").asString().equals("token")) {
          ((ObjectNode) param).set("limit", Json.MAPPER.valueToTree(new Limit(List.of("dummy-secret"), null, null)));
        }
      }
    });
    Details variant = view(damaged, ToolPath.toolId("verify-backup-support"));
    EffectiveAccess.Launch bob = launchOf(variant, "Bob");
    assertEquals("verify-backup", bob.variant().base().id());
    assertTrue(bob.variant().limits().stream().anyMatch(l -> l.parameter().equals("token") && l.hidden()), bob.toString());
    String all = Json.write(variant);
    assertFalse(all.contains("dummy-secret"), all);
    String base = Json.write(view(damaged, ToolPath.toolId("verify-backup")));
    assertFalse(base.contains("dummy-secret"), base);
  }

  /** Its stored definition, changed. */
  private static Snapshot defined(Snapshot snapshot, String id, Consumer<ObjectNode> change) {
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(snapshot.tools());
    Snapshot.StoredTool stored = tools.get(id);
    ObjectNode definition = (ObjectNode) Json.MAPPER.readTree(stored.definition());
    change.accept(definition);
    tools.put(id, new Snapshot.StoredTool(id, stored.scope(), stored.version(), Json.write(definition)));
    return new Snapshot(
        snapshot.users(), snapshot.roles(), snapshot.scopes(), tools, snapshot.latestVersions(), snapshot.launch(),
        snapshot.variants());
  }
}
