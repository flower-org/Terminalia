package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.LaunchRules.Block;
import com.terminalia.tool.LaunchRules.Decision;
import com.terminalia.tool.LaunchRules.Tier;
import com.terminalia.tool.LaunchRules.Verdict;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The examples of docs/PERMISSION-RULES.md, as written there, and the cases the roadmap names for 4.8. */
class LaunchRulesTest {
  private static final String ZONE = "zone:production";
  private static final String SYSTEM = "system:production/database";
  private static final String TOOL = "tool:restore";
  private static final ToolPath IN_SYSTEM = ToolPath.of(SYSTEM, "Production", "Database");
  private static final ToolPath IN_ZONE = ToolPath.of(ZONE, "Production", null);

  private static final Decision ALLOW = Decision.ALLOW;
  private static final Decision DENY = Decision.DENY;

  /** A launch block, written as in the YAML: what isn't given is inherited. */
  private static final class B {
    private @Nullable Decision all;
    private boolean rolesReplace;
    private final Map<String, Decision> roles = new HashMap<>();
    private boolean usersReplace;
    private final Map<String, Decision> users = new HashMap<>();

    B all(Decision decision) {
      all = decision;
      return this;
    }

    B role(String role, Decision decision) {
      roles.put(role, decision);
      return this;
    }

    B user(String user, Decision decision) {
      users.put(user, decision);
      return this;
    }

    B replaceRoles() {
      rolesReplace = true;
      return this;
    }

    B replaceUsers() {
      usersReplace = true;
      return this;
    }

    Block block() {
      return new Block(all, rolesReplace, roles, usersReplace, users);
    }
  }

  private static B launch() {
    return new B();
  }

  private static Verdict at(LaunchRules rules, ToolPath path, String user, String... roles) {
    return rules.decide("restore", path, user, Set.of(roles));
  }

  private static boolean may(LaunchRules rules, String user, String... roles) {
    return at(rules, IN_SYSTEM, user, roles).allowed();
  }

  /** Example with mixed modes: other inherited role entries still apply; Jimmy and Billy are the only user rules. */
  @Test
  void mixedModes() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("Other", ALLOW).user("Zed", ALLOW).block());
    rules.set(
        TOOL,
        launch().all(DENY).role("Master", ALLOW).role("Apprentice", DENY).replaceUsers().user("Jimmy", ALLOW)
            .user("Billy", DENY).block());
    assertTrue(may(rules, "carol", "Other"), "an inherited role entry still applies");
    assertFalse(may(rules, "Zed"), "the users' rules were replaced, so the zone's for Zed doesn't reach the tool");
    assertTrue(may(rules, "bob", "Master", "Apprentice"));
    assertFalse(may(rules, "Billy", "Master", "Apprentice"), "unless a direct user rule denies them");
    assertTrue(may(rules, "Jimmy", "Apprentice"));
  }

  /** Example with the default merge mode, and what the text after Step 2 says of it. */
  @Test
  void defaultMerge() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).role("Support", ALLOW).role("DBA", DENY).user("Jimmy", ALLOW).block());
    rules.set(SYSTEM, launch().all(DENY).role("DBA", ALLOW).block());
    rules.set(TOOL, launch().role("Support", DENY).block());

    LaunchRules.Effective effective = rules.effective(LaunchRules.path("restore", IN_SYSTEM));
    assertEquals(new LaunchRules.Rule(DENY, SYSTEM), effective.all(), "Deny from system");
    assertEquals(new LaunchRules.Rule(DENY, TOOL), effective.roles().get("Support"), "Deny from command");
    assertEquals(new LaunchRules.Rule(ALLOW, SYSTEM), effective.roles().get("DBA"), "Allow from system");
    assertEquals(new LaunchRules.Rule(ALLOW, ZONE), effective.users().get("Jimmy"), "Allow from zone");

    assertTrue(may(rules, "Jimmy", "Support"), "Jimmy may launch through his zone rule");
    Verdict both = at(rules, IN_SYSTEM, "sam", "Support", "DBA");
    assertTrue(both.allowed(), "DBA allows, even though the Support denial comes from a nearer scope");
    assertEquals(Tier.ROLE, both.tier());
    Verdict support = at(rules, IN_SYSTEM, "sue", "Support");
    assertFalse(support.allowed());
    assertEquals(Tier.ROLE, support.tier());
    Verdict nobody = at(rules, IN_SYSTEM, "carol");
    assertFalse(nobody.allowed());
    assertEquals(Tier.ALL, nobody.tier(), "reaches the system's All Deny");
    assertEquals(SYSTEM, nobody.matches().get(0).rule().scope());
  }

  /** Compact view of a command, with its table, and the difference All makes during inheritance. */
  @Test
  void compactView() {
    LaunchRules rules = new LaunchRules();
    rules.set(
        TOOL, launch().role("Master", ALLOW).role("Apprentice", DENY).user("Jimmy", ALLOW).user("Billy", DENY).block());
    Verdict jimmy = at(rules, IN_SYSTEM, "Jimmy", "Apprentice");
    assertTrue(jimmy.allowed());
    assertEquals(Tier.USER, jimmy.tier(), "his direct Allow wins");
    Verdict billy = at(rules, IN_SYSTEM, "Billy", "Master");
    assertFalse(billy.allowed());
    assertEquals(Tier.USER, billy.tier(), "his direct Deny wins");
    assertTrue(may(rules, "Alice", "Master"));
    Verdict bob = at(rules, IN_SYSTEM, "Bob", "Master", "Apprentice");
    assertTrue(bob.allowed(), "Master allows, so Apprentice cannot cancel the grant");
    assertEquals(List.of("Master"), bob.matches().stream().map(LaunchRules.Match::target).toList());
    Verdict carol = at(rules, IN_SYSTEM, "Carol");
    assertFalse(carol.allowed());
    assertNull(carol.tier(), "no user or role rule matches, and default denial decides");

    rules.set(ZONE, launch().all(ALLOW).block());
    assertTrue(may(rules, "Carol"), "a command that omits all allows Carol when the zone allows all");
    rules.set(TOOL, launch().all(DENY).block());
    assertFalse(may(rules, "Carol"), "a command that sets all: deny denies her");
  }

  @Test
  void everyoneInAZoneExceptBilly() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).user("Billy", DENY).block());
    assertTrue(may(rules, "anyone"));
    assertTrue(may(rules, "someone", "Support"));
    assertFalse(may(rules, "Billy", "Support"));
  }

  @Test
  void onlySupportInAZone() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("Support", ALLOW).block());
    assertTrue(may(rules, "sue", "Support"));
    assertFalse(may(rules, "dan", "DBA"), "everyone else reaches default deny");
    // On a system the same block merges with what's inherited
    rules.set(ZONE, launch().role("DBA", ALLOW).block());
    rules.set(SYSTEM, launch().role("Support", ALLOW).block());
    assertTrue(may(rules, "dan", "DBA"));
    assertTrue(may(rules, "sue", "Support"));
  }

  @Test
  void anExceptionForJimmyOnOneCommand() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("Support", ALLOW).user("Billy", DENY).block());
    rules.set(TOOL, launch().user("Jimmy", ALLOW).block());
    assertTrue(may(rules, "Jimmy"));
    assertTrue(may(rules, "sue", "Support"), "all other entries stay as inherited");
    assertFalse(may(rules, "Billy", "Support"));
  }

  @Test
  void blockingAllThreePaths() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).role("Support", ALLOW).user("Jimmy", ALLOW).block());
    rules.set(TOOL, launch().all(DENY).replaceRoles().replaceUsers().block());
    assertFalse(may(rules, "Jimmy", "Support"));
    assertFalse(may(rules, "sue", "Support"));
    assertFalse(may(rules, "carol"));
  }

  /** Allow only Jimmy to run Restore, also when Production grants more later. */
  @Test
  void onlyJimmyRunsRestore() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("Support", ALLOW).block());
    rules.set(SYSTEM, launch().user("Alice", ALLOW).block());
    Block restore = launch().all(DENY).replaceRoles().replaceUsers().user("Jimmy", ALLOW).block();
    rules.set(TOOL, restore);
    assertTrue(may(rules, "Jimmy"));
    assertFalse(may(rules, "Alice"));
    assertFalse(may(rules, "sue", "Support"));
    rules.set(ZONE, launch().role("Support", ALLOW).role("DBA", ALLOW).all(ALLOW).block());
    assertFalse(may(rules, "dan", "DBA"), "new grants added to Production later stay out");
    assertFalse(may(rules, "carol"));

    rules.set(TOOL, launch().all(DENY).replaceRoles().replaceUsers().block());
    assertFalse(may(rules, "Jimmy"), "without Jimmy's rule, nobody has access");
    assertFalse(may(rules, "Alice"));
    rules.set(TOOL, launch().all(DENY).replaceRoles().block());
    assertTrue(may(rules, "Alice"), "removing the whole Users section brings Alice's grant back");
  }

  /** An empty replacement allows nothing through Roles; Users and All still apply. */
  @Test
  void anEmptyReplacement() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).role("Support", DENY).role("DBA", ALLOW).user("Jimmy", ALLOW).block());
    rules.set(TOOL, launch().replaceRoles().block());
    assertTrue(may(rules, "Jimmy"));
    assertTrue(may(rules, "sue", "Support"), "the inherited role Deny is blocked too, so she reaches All");
    assertEquals(Tier.ALL, at(rules, IN_SYSTEM, "dan", "DBA").tier());
    rules.set(TOOL, Block.INHERIT);
    assertEquals(Tier.ROLE, at(rules, IN_SYSTEM, "dan", "DBA").tier(), "deleting the section restores inheritance");
    assertFalse(may(rules, "sue", "Support"));
  }

  /** To remove one inherited entry, replace the tier with a copy of the others: later additions no longer reach it. */
  @Test
  void copyingEntriesToRemoveOne() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("A", ALLOW).role("B", ALLOW).role("C", ALLOW).block());
    rules.set(SYSTEM, launch().replaceRoles().role("A", ALLOW).role("B", ALLOW).block());
    assertTrue(may(rules, "a", "A"));
    assertTrue(may(rules, "b", "B"));
    assertFalse(may(rules, "c", "C"));
    rules.set(ZONE, launch().role("A", ALLOW).role("B", ALLOW).role("C", ALLOW).role("D", ALLOW).block());
    assertFalse(may(rules, "d", "D"), "a replacement at a system cuts off the zone's entries for commands below it");
    assertTrue(at(rules, IN_ZONE, "d", "D").allowed(), "a command directly in the zone skips the system");
  }

  /** The nearer rule for the same target wins, whether it allows or denies. */
  @Test
  void nearerWinsEitherWay() {
    LaunchRules rules = new LaunchRules();
    rules.set(SYSTEM, launch().role("Support", DENY).block());
    rules.set(TOOL, launch().role("Support", ALLOW).block());
    assertTrue(may(rules, "sue", "Support"), "a command can allow a role that its system denies");
    rules.set(SYSTEM, launch().role("Support", ALLOW).block());
    rules.set(TOOL, launch().role("Support", DENY).block());
    assertFalse(may(rules, "sue", "Support"), "a role Deny cancels an inherited Allow for that same role");
  }

  /** A user Deny on the command itself is final. */
  @Test
  void aUserDenyOnTheCommandIsFinal() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).user("Jimmy", ALLOW).role("Support", ALLOW).block());
    rules.set(TOOL, launch().all(ALLOW).role("Support", ALLOW).role("DBA", ALLOW).user("Jimmy", DENY).block());
    assertFalse(may(rules, "Jimmy", "Support", "DBA"));
  }

  /** Even a user rule inherited from the zone outranks a role rule on the command. */
  @Test
  void aUserRuleFromTheZoneOutranksARoleRuleOnTheCommand() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().user("Jimmy", DENY).user("Billy", ALLOW).block());
    rules.set(TOOL, launch().role("Support", ALLOW).role("Apprentice", DENY).block());
    Verdict jimmy = at(rules, IN_SYSTEM, "Jimmy", "Support");
    assertFalse(jimmy.allowed());
    assertEquals(Tier.USER, jimmy.tier());
    assertEquals(ZONE, jimmy.matches().get(0).rule().scope());
    assertTrue(may(rules, "Billy", "Apprentice"));
  }

  /** Roles add up, and a role Deny keeps its members from an All Allow when nothing else decides for them. */
  @Test
  void roleDenyAndAllAllow() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().all(ALLOW).block());
    rules.set(TOOL, launch().role("Apprentice", DENY).block());
    assertFalse(may(rules, "al", "Apprentice"));
    assertTrue(may(rules, "carol"));
    rules.set(TOOL, launch().role("Apprentice", DENY).role("Master", ALLOW).block());
    Verdict both = at(rules, IN_SYSTEM, "bob", "Apprentice", "Master");
    assertTrue(both.allowed(), "joining a role never cancels a grant another role gives");
    assertEquals(List.of("Master"), both.matches().stream().map(LaunchRules.Match::target).toList());
  }

  /** Every role that allows is named, and when roles deny, every one that does. */
  @Test
  void namesEveryMatchingRule() {
    LaunchRules rules = new LaunchRules();
    rules.set(ZONE, launch().role("A", ALLOW).role("C", DENY).block());
    rules.set(TOOL, launch().role("B", ALLOW).role("D", DENY).block());
    Verdict allowed = at(rules, IN_SYSTEM, "x", "A", "B", "C", "D");
    assertEquals(
        List.of(new LaunchRules.Match(Tier.ROLE, "A", new LaunchRules.Rule(ALLOW, ZONE)),
            new LaunchRules.Match(Tier.ROLE, "B", new LaunchRules.Rule(ALLOW, TOOL))),
        allowed.matches());
    Verdict denied = at(rules, IN_SYSTEM, "x", "C", "D");
    assertEquals(List.of("C", "D"), denied.matches().stream().map(LaunchRules.Match::target).toList());
  }

  /** A block that changes nothing isn't kept: it inherits like none at all. */
  @Test
  void aBlockThatChangesNothingInherits() {
    LaunchRules rules = new LaunchRules();
    rules.set(TOOL, Block.INHERIT);
    assertTrue(rules.blocks().isEmpty());
    rules.set(TOOL, launch().replaceUsers().block());
    assertEquals(Set.of(TOOL), rules.blocks().keySet(), "an empty replacement is kept");
  }
}
