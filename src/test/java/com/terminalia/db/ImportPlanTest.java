package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import com.terminalia.db.ImportPlan.Verdict;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.RecordingAccess;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Preview and import decide the same way: what they compare, and when they refuse. Without a database. */
class ImportPlanTest {
  private static final String UUID_A = "87ec6580-4a48-4430-a8dc-7b697df2f592";
  private static final String UUID_B = "0c2b1b4e-7d0a-4a3f-9e57-1f6f3c6c9a11";

  private static final String FILE =
      """
      format: 3
      roles:
        support: { reviewer: true }
        ops: {}
        admins: { admin: true }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=sam, roles: [ops] }
      zones:
        a:
          name: A
          launch: { roles: { rules: { support: allow } } }
          systems: { s: { name: S, launch: { roles: { rules: { ops: allow } } } } }
      tools:
        - { id: t, zone: a, runAs: me, executable: /bin/echo, args: ["dummy-value"], launch: { roles: { rules: { support: deny } } } }
        - { id: x, zone: a, system: s, runAs: me, executable: /bin/true }
        - { id: p, zone: a, runAs: me, executable: /bin/true, launch: { all: deny, roles: { mode: replace }, users: { mode: replace } } }
      """;

  /** Support's own Deny on t. */
  private static final String T_DENIES = ", launch: { roles: { rules: { support: deny } } } }";

  private static final String ZONE_ALLOWS = "    launch: { roles: { rules: { support: allow } } }\n";

  private static Snapshot stored(String yaml) {
    return Snapshot.EMPTY.replacedBy(ImportFile.parse(yaml));
  }

  private static State at(long number, String id, boolean adminEdited) {
    return new State(new Revision(number, id), adminEdited);
  }

  private static ImportPlan plan(State current, Snapshot before, String yaml) {
    return ImportPlan.of(current, before, ImportFile.parse(yaml), null);
  }

  private static String withRevision(@Nullable String revision, String yaml) {
    return revision == null ? yaml : "revision: " + revision + "\n" + yaml;
  }

  private static final String CHANGED = FILE.replace("{ certIdentity: CN=sam, roles: [ops] }", "{ certIdentity: CN=sam }");

  @Test
  void aFreshInstallationTakesAFileFromAnywhere() {
    for (String revision : new String[] {null, "13-" + UUID_A, "0-" + UUID_B}) {
      ImportPlan plan = plan(at(0, UUID_A, false), Snapshot.EMPTY, withRevision(revision, FILE));
      assertEquals(Verdict.APPLY, plan.verdict(), revision);
    }
    // Also once something was changed in the browser: there's nothing it could undo
    assertEquals(Verdict.APPLY, plan(at(0, UUID_A, true), Snapshot.EMPTY, FILE).verdict());
    // And an empty database, whose revision isn't known yet
    assertEquals(Verdict.APPLY, ImportPlan.ofEmpty(ImportFile.parse(withRevision("13-" + UUID_A, FILE))).verdict());
  }

  @Test
  void whatChangesNothingIsAlreadyCurrentWhateverItsRevision() {
    Snapshot stored = stored(FILE);
    for (String revision : new String[] {null, "4-" + UUID_A, "5-" + UUID_B, "5-" + UUID_A}) {
      for (boolean edited : new boolean[] {false, true}) {
        ImportPlan plan = plan(at(5, UUID_A, edited), stored, withRevision(revision, FILE));
        assertEquals(Verdict.CURRENT, plan.verdict(), revision + " " + edited);
        assertEquals(List.of(), plan.problems());
        assertEquals(List.of(), plan.exposure());
      }
    }
  }

  @Test
  void aChangeNeedsTheRevisionItWasMadeFor() {
    Snapshot stored = stored(FILE);
    State current = at(5, UUID_A, true);
    assertEquals(Verdict.APPLY, plan(current, stored, withRevision("5-" + UUID_A, CHANGED)).verdict());
    for (String stale : new String[] {"4-" + UUID_A, "5-" + UUID_B, "6-" + UUID_A}) {
      ImportPlan plan = plan(current, stored, withRevision(stale, CHANGED));
      assertEquals(Verdict.REFUSED, plan.verdict(), stale);
      String why = String.join("\n", plan.problems());
      assertTrue(why.startsWith("the configuration has changed since revision " + stale + ". It's now 5-" + UUID_A), why);
      assertTrue(why.contains("import FILE --preview"), why);
    }
    // What the caller says it was made for counts, not what the file says
    ImportPlan plan = ImportPlan.of(current, stored, ImportFile.parse(withRevision("5-" + UUID_A, CHANGED)),
        new Revision(4, UUID_A));
    assertEquals(Verdict.REFUSED, plan.verdict());
  }

  @Test
  void aFileWithoutARevisionOnlyUntilTheFirstEditInTheBrowser() {
    Snapshot stored = stored(FILE);
    assertEquals(Verdict.APPLY, plan(at(5, UUID_A, false), stored, CHANGED).verdict());
    ImportPlan refused = plan(at(5, UUID_A, true), stored, CHANGED);
    assertEquals(Verdict.REFUSED, refused.verdict());
    assertTrue(refused.problems().get(0).contains("the file has no revision"), refused.problems().toString());
  }

  @Test
  void refusesWhatCantBeImportedBeforeAnythingElse() {
    Snapshot stored = stored(FILE);
    String moved = FILE.replace("zones:\n", "zones:\n  b: { name: B }\n").replace("{ id: t, zone: a", "{ id: t, zone: b");
    ImportPlan plan = plan(at(5, UUID_A, false), stored, withRevision("5-" + UUID_A, moved));
    assertEquals(Verdict.REFUSED, plan.verdict());
    assertTrue(plan.problems().get(0).contains("tool t belongs to zone a"), plan.problems().toString());
  }

  @Test
  void reportsChangesByKindWithoutValuesOfDefinitions() {
    Snapshot stored = stored(FILE);
    String changed =
        CHANGED.replace("args: [\"dummy-value\"]", "args: [\"dummy-value-2\"]")
            .replace("  admins: { admin: true }\n", "")
            .replace(
                "{ certIdentity: CN=bob, roles: [support] }",
                "{ certIdentity: CN=bob, roles: [support], enabled: false }\n  - { certIdentity: CN=new }");
    String report = plan(at(5, UUID_A, false), stored, changed).report(-1);
    for (String expected :
        List.of(
            "People added: CN=new", "People disabled: CN=bob", "People changed: CN=sam (roles)",
            "Roles deleted, with all their permissions: admins", "Tools changed: tool:t (args)")) {
      assertTrue(report.contains(expected), expected + " in\n" + report);
    }
    assertFalse(report.contains("dummy-value"), report);
    assertFalse(report.contains("Recordings of others"), report);
  }

  @Test
  void reportsWhoBecomesAnAdmin() {
    Snapshot stored = stored(FILE);
    String report =
        plan(at(5, UUID_A, false), stored, FILE.replace("roles: [ops]", "roles: [ops, admins]")).report(-1);
    assertTrue(report.contains("People who are now admins: CN=sam"), report);
    report = plan(at(5, UUID_A, false), stored, FILE.replace("ops: {}", "ops: { admin: true }")).report(-1);
    assertTrue(report.contains("Roles whose users are now admins: ops"), report);
    assertTrue(report.contains("People who are now admins: CN=sam"), report);
  }

  /** The exception goes, and what the role has for the zone takes its place. */
  @Test
  void reportsWhatsInheritedOnceAnExceptionIsRemoved() {
    Snapshot stored = stored(FILE);
    String report =
        plan(at(5, UUID_A, false), stored, FILE.replace(T_DENIES, " }")).report(-1);
    assertTrue(report.contains("Exceptions removed, so it's inherited now: support on tool:t: launch deny, now allow from zone:a"),
        report);
    assertTrue(report.contains("Role support may now launch: t (inherited from zone:a)"), report);
  }

  @Test
  void reportsWhatAChangeOfWhatsInheritedDoesToTools() {
    Snapshot stored = stored(FILE);
    // Of the zone: t keeps its own Deny, and p lets nobody in anyway
    String report =
        plan(at(5, UUID_A, false), stored, FILE.replace(ZONE_ALLOWS, "")).report(-1);
    assertTrue(report.contains("Role support may no longer launch: x"), report);
    assertFalse(report.contains("may no longer launch: p") || report.contains("x, p") || report.contains("t, x"), report);
    assertTrue(report.contains("support on zone:a: launch allow, now not allowed: nothing is inherited"), report);
    // p's rules deny all and replace those inherited, so nothing changes for it
    assertFalse(report.contains("support on tool:p"), report);

    // Without its own rules, what's inherited counts
    report = plan(at(5, UUID_A, false), stored,
        FILE.replace(", launch: { all: deny, roles: { mode: replace }, users: { mode: replace } }", "")).report(-1);
    assertTrue(report.contains("Role support may now launch: p (inherited from zone:a)"), report);

    // Its own rule instead of the one it inherited
    report = plan(at(5, UUID_A, false), stored, FILE.replace("system: s, runAs: me, executable: /bin/true }",
        "system: s, runAs: me, executable: /bin/true, launch: { roles: { rules: { support: allow } } } }")).report(-1);
    assertTrue(report.contains("Role support may still launch, but now: x (its own rule)"), report);
  }

  @Test
  void reportsHowManyRecordingsOfOthersBecomeVisible() {
    ImportPlan plan = plan(at(5, UUID_A, false), stored(FILE), CHANGED);
    assertTrue(plan.report(0).contains("couldn't before: none"), plan.report(0));
    assertTrue(plan.report(7).contains("couldn't before: 7. Some may"), plan.report(7));
    assertTrue(plan.report(1_000).contains("couldn't before: 1000."), plan.report(1_000));
    assertTrue(plan.report(1_001).contains("couldn't before: more than 1000."), plan.report(1_001));
  }

  /**
   * Others' recordings of the tools a reviewer or admin may launch now and couldn't, or couldn't see as a user. Support
   * is a reviewer: Bob launches x, but not t, which denies, nor p, which lets nobody in.
   */
  @Test
  void looksForRecordingsOnlyIfSomeoneMaySeeMore() {
    Snapshot stored = stored(FILE);
    assertEquals(RecordingAccess.Kind.REVIEWER, stored.roles().get("support").kind());
    // A reviewer who may launch t now sees others' recordings of it: not their own
    List<String> conditions =
        plan(at(5, UUID_A, false), stored, FILE.replace("{ support: deny }", "{ support: allow }")).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id IN ('t')"), conditions.get(0));
    assertTrue(conditions.get(0).contains("r.user_id NOT IN ('" + stored.users().get("CN=bob").id() + "')"), conditions.get(0));
    // Not less, nor anyone disabled
    assertEquals(List.of(), plan(at(5, UUID_A, false), stored, FILE.replace("support: { reviewer: true }", "support: {}")).exposure());
    assertEquals(
        List.of(),
        plan(at(5, UUID_A, false), stored, FILE.replace("roles: [ops]", "roles: [ops, support], enabled: false"))
            .exposure());
    // Sam, a user of x, becomes a reviewer: others' recordings of x
    conditions = plan(at(5, UUID_A, false), stored, FILE.replace("roles: [ops]", "roles: [ops, support]")).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id IN ('x')"), conditions.get(0));
    assertTrue(conditions.get(0).contains("r.user_id NOT IN ('" + stored.users().get("CN=sam").id() + "')"), conditions.get(0));

    // Two who newly see the same: of each other too, so of anyone
    String two = FILE.replace("roles: [ops]", "roles: [support]");
    Snapshot users = stored(two.replace("support: { reviewer: true }", "support: {}"));
    conditions = plan(at(5, UUID_A, false), users, two).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertFalse(conditions.get(0).contains("r.user_id NOT IN"), conditions.get(0));
  }

  /**
   * Ten users of x who all become reviewers: one condition, as they newly see the same, and all ten are named. The report
   * names everyone it's given, however many.
   */
  @Test
  void namesEveryoneWhoNewlySeesTheSameRecordings() {
    StringBuilder users = new StringBuilder();
    for (int i = 0; i < 10; i++) {
      users.append("  - { certIdentity: CN=reviewer-").append(i).append(", roles: [ops] }\n");
    }
    String ten = FILE.replace("users:\n", "users:\n" + users);
    Snapshot stored = stored(ten);
    List<Exposure.Group> groups =
        plan(at(5, UUID_A, false), stored, ten.replaceAll("roles: \\[ops] }\n", "roles: [ops, support] }\n"))
            .exposedGroups();
    // Sam as well
    assertEquals(1, groups.size(), groups.toString());
    assertEquals(11, groups.get(0).people().size(), groups.toString());
    assertTrue(groups.get(0).condition().contains("r.tool_id IN ('x')"), groups.get(0).condition());
    assertFalse(groups.get(0).condition().contains("r.user_id NOT IN"), groups.get(0).condition());
    TerminalStore.Exposed exposed = new TerminalStore.Exposed(1, groups.get(0).people());
    List<String> named = exposed.identities(stored);
    assertEquals(11, named.size(), named.toString());
    assertTrue(named.contains("CN=reviewer-9") && named.contains("CN=sam"), named.toString());
    String report = plan(at(5, UUID_A, false), stored, ten).report(1, named);
    assertTrue(report.contains("couldn't before: 1. "), report);
    assertTrue(report.contains("People who may now see them: " + String.join(", ", named)), report);
  }

  /** Who's named sees a recording of someone else: the owner of the only one doesn't. The count is another matter. */
  @Test
  void namesOnlyThoseWhoSeeSomeoneElsesRecording() {
    List<Exposure.Group> pair = List.of(new Exposure.Group("(1 = 1)", Set.of("alice", "bob")));
    // One recording, Alice's: Bob alone
    assertEquals(Set.of("bob"), TerminalStore.exposedPeople(pair, Map.of(0, Set.of("alice"))));
    // Recordings of both: each sees the other's
    assertEquals(Set.of("alice", "bob"), TerminalStore.exposedPeople(pair, Map.of(0, Set.of("alice", "bob"))));
    // None
    assertEquals(Set.of(), TerminalStore.exposedPeople(pair, Map.of()));
    // Ten, and one recording of someone else's: all ten
    Set<String> ten = new TreeSet<>();
    for (int i = 0; i < 10; i++) {
      ten.add("reviewer-" + i);
    }
    List<Exposure.Group> group = List.of(new Exposure.Group("(1 = 1)", ten));
    assertEquals(ten, TerminalStore.exposedPeople(group, Map.of(0, Set.of("carol"))));
    // One of theirs: the nine others
    Set<String> nine = new TreeSet<>(ten);
    nine.remove("reviewer-0");
    assertEquals(nine, TerminalStore.exposedPeople(group, Map.of(0, Set.of("reviewer-0"))));
    // Each group on its own
    List<Exposure.Group> two = List.of(group.get(0), new Exposure.Group("(2 = 2)", Set.of("dave")));
    assertEquals(nine, TerminalStore.exposedPeople(two, Map.of(0, Set.of("reviewer-0"))));
    Set<String> all = new TreeSet<>(nine);
    all.add("dave");
    assertEquals(all, TerminalStore.exposedPeople(two, Map.of(0, Set.of("reviewer-0"), 1, Set.of("carol"))));
  }

  /**
   * A reviewer flag that's neither 0 nor 1 makes nobody a reviewer, as the gateway reads it; repairing it shows them
   * everyone's recordings again, which the preview counts.
   */
  @Test
  void aDamagedReviewerFlagIsOff() {
    Snapshot stored = stored(FILE);
    Map<String, Snapshot.Role> roles = new TreeMap<>(stored.roles());
    Snapshot.Role support = roles.get("support");
    assertEquals(1, support.reviewer());
    roles.put("support", new Snapshot.Role("support", support.description(), support.manageTerminals(), support.admin(), 2));
    Snapshot damaged = new Snapshot(
        stored.users(), roles, stored.scopes(), stored.tools(), stored.latestVersions(), stored.launch(),
        stored.variants());
    assertEquals(RecordingAccess.Kind.USER, damaged.roles().get("support").kind());
    assertFalse(ToolStore.reviewer(2));
    assertFalse(ToolStore.reviewer(null));
    assertTrue(ToolStore.reviewer(1));
    // The file repairs it: Bob, who launches x, sees others' recordings of it again
    ImportPlan repair = plan(at(5, UUID_A, false), damaged, FILE);
    assertEquals(ImportPlan.Verdict.APPLY, repair.verdict());
    assertEquals(1, repair.after().roles().get("support").reviewer());
    assertEquals(1, repair.exposure().size(), repair.exposure().toString());
    assertTrue(repair.report(-1).contains("Roles whose users now see everyone's recordings: support"), repair.report(-1));
  }

  private static Snapshot withZoneA(Snapshot stored, @Nullable Integer recordingOptional, int retired) {
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(stored.scopes());
    Snapshot.Scope zone = scopes.get("zone:a");
    scopes.put("zone:a", new Snapshot.Scope(
        zone.id(), zone.kind(), zone.parent(), zone.name(), retired, recordingOptional));
    return new Snapshot(
        stored.users(), stored.roles(), scopes, stored.tools(), stored.latestVersions(), stored.launch(),
        stored.variants());
  }

  /**
   * A zone without a recording policy: the gateway uses none of its tools, which must be recorded, so neither may the
   * previews. Repairing it shows the reviewers their recordings again, as bringing the zone back from retirement does.
   */
  @Test
  void aZoneWithoutARecordingPolicyIsRepairedLikeOneBackFromRetirement() {
    Snapshot stored = stored(FILE);
    assertEquals(0, stored.scopes().get("zone:a").recordingOptional());
    Snapshot.User bob = stored.users().values().stream()
        .filter(user -> user.certIdentity().equals("CN=bob")).findFirst().orElseThrow();
    assertEquals(Set.of("t", "x", "p"), Launchability.usable(stored).keySet());
    assertTrue(EffectiveAccess.launchable(stored, bob, null).contains("x"));

    Snapshot damaged = withZoneA(stored, null, 0);
    assertEquals(Map.of(), Launchability.usable(damaged));
    assertEquals(Set.of(), EffectiveAccess.launchable(damaged, bob, null));
    // Any other value is a policy, as the gateway reads it: the tools needn't be recorded
    assertEquals(Set.of("t", "x", "p"), Launchability.usable(withZoneA(stored, 2, 0)).keySet());
    assertEquals(true, Launchability.recordingOptional(withZoneA(stored, 2, 0), stored.path("x")));
    assertEquals(null, Launchability.recordingOptional(damaged, stored.path("x")));

    ImportPlan repair = plan(at(5, UUID_A, false), damaged, FILE);
    ImportPlan back = plan(at(5, UUID_A, false), withZoneA(stored, 0, 1), FILE);
    assertEquals(Verdict.APPLY, repair.verdict(), repair.problems().toString());
    assertFalse(back.exposedGroups().isEmpty());
    assertEquals(back.exposedGroups(), repair.exposedGroups());
    assertTrue(repair.exposedGroups().stream().anyMatch(group -> group.people().contains(bob.id())),
        repair.exposedGroups().toString());
    assertTrue(repair.exposure().stream().anyMatch(condition -> condition.contains("'x'")), repair.exposure().toString());
    // Named as the import names them
    Map<Integer, Set<String>> owners = new TreeMap<>();
    for (int i = 0; i < repair.exposedGroups().size(); i++) {
      owners.put(i, Set.of("carol"));
    }
    TerminalStore.Exposed exposed =
        new TerminalStore.Exposed(4, TerminalStore.exposedPeople(repair.exposedGroups(), owners));
    assertTrue(exposed.identities(repair.after()).contains("CN=bob"), exposed.identities(repair.after()).toString());
  }

  /** A tool back from retirement shows its recordings again to the reviewers who may launch it. */
  @Test
  void aToolBackAgainShowsItsRecordings() {
    Snapshot retired = stored(FILE.replace("system: s, runAs: me, executable: /bin/true }", "system: s, runAs: me, executable: /bin/true, retired: true }"));
    List<String> conditions = plan(at(5, UUID_A, false), retired, FILE).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id IN ('x')"), conditions.get(0));
  }

  private static ImportPlan planAs(String admin, Snapshot before, String yaml) {
    return ImportPlan.of(at(5, UUID_A, false), before, ImportFile.parse(yaml).withAdmin(admin), null);
  }

  /** The one the settings name is an admin, and may sign in, whatever's stored: if they're stored at all. */
  @Test
  void theAdminOfTheSettingsAlwaysIs() {
    Snapshot stored = stored(FILE.replace("roles: [ops]", "roles: [ops, admins]"));
    assertTrue(plan(at(5, UUID_A, false), stored, FILE).report(-1).contains("People who are no longer admins: CN=sam"));
    String report = planAs("CN=sam", stored, FILE).report(-1);
    assertFalse(report.contains("admins: CN=sam"), report);

    // Disabled, and staying so: they may sign in anyway, and replay what support may
    String disabled = FILE.replace("roles: [ops] }", "roles: [ops], enabled: false }");
    String more = disabled.replace("roles: [ops]", "roles: [ops, support]");
    assertEquals(List.of(), plan(at(5, UUID_A, false), stored(disabled), more).exposure());
    ImportPlan plan = planAs("CN=sam", stored(disabled), more);
    assertEquals(Verdict.APPLY, plan.verdict(), plan.problems().toString());
    List<String> conditions = plan.exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id IN ('x')"), conditions.get(0));
    assertTrue(conditions.get(0).contains("r.user_id NOT IN ('"), conditions.get(0));
    // Not someone who's new, though: without their user, nobody could sign in as them
    report = planAs("CN=new", stored, FILE.replace("roles: [ops] }", "roles: [ops, admins] }")).report(-1);
    assertTrue(report.contains("People who are now admins: CN=new"), report);
  }

  /** What's in zone a, each with its own Deny for support if it has exceptions, or none of them. */
  private static String many(int count, boolean exceptions, boolean tools) {
    StringBuilder list = new StringBuilder();
    for (int i = 1; i <= count; i++) {
      list.append("  - { id: y").append(i).append(", zone: a, runAs: me, executable: /bin/true")
          .append(exceptions ? T_DENIES : " }").append("\n");
    }
    return FILE + (tools ? list : "");
  }

  /** Every one, however many: what the role has instead is in each. */
  @Test
  void namesEveryExceptionRemoved() {
    String report = plan(at(5, UUID_A, false), stored(many(21, true, true)), many(21, false, true)).report(-1);
    String line =
        report.lines().filter(each -> each.startsWith("Exceptions removed")).findFirst().orElseThrow();
    assertTrue(line.contains("support on tool:y1: launch deny, now allow from zone:a"), line);
    assertTrue(line.contains("support on tool:y21: launch deny, now allow from zone:a"), line);
    assertFalse(line.contains(" more"), line);

    // Of what's retired now too, once
    report = plan(at(5, UUID_A, false), stored(FILE),
        FILE.replace(T_DENIES, ", retired: true }"))
        .report(-1);
    assertTrue(report.contains("support on tool:t, retired now: launch deny, now allow from zone:a"), report);
    assertEquals(1, report.split("support on tool:t", -1).length - 1, report);
  }

  /** The file names the role, not what's retired: its settings stay, and the report says which. */
  @Test
  void namesEveryPermissionKeptForWhatsRetired() {
    String report = plan(at(5, UUID_A, false), stored(many(21, true, true)), many(21, false, false)).report(-1);
    String line = report.lines().filter(each -> each.startsWith("Permissions kept")).findFirst().orElseThrow();
    assertTrue(line.contains("support on tool:y1 (launch: deny)"), line);
    assertTrue(line.contains("support on tool:y21 (launch: deny)"), line);
    assertFalse(line.contains(" more"), line);
    assertFalse(report.contains("Exceptions removed"), report);
  }

  /** Stored, but not as the import would have it: such a tool can't be launched, and nothing loops. */
  @Test
  void aDamagedHierarchyIsntFollowed() {
    Snapshot stored = stored(FILE);
    for (Snapshot.Scope damaged :
        List.of(
            new Snapshot.Scope("system:a/s", "SYSTEM", "system:a/s", "S", 0, null),
            new Snapshot.Scope("system:a/s", "SYSTEM", "zone:b", "S", 0, null),
            new Snapshot.Scope("system:a/s", "ZONE", null, "S", 0, null))) {
      Map<String, Snapshot.Scope> scopes = new TreeMap<>(stored.scopes());
      scopes.put(damaged.id(), damaged);
      Snapshot before =
          new Snapshot(
              stored.users(), stored.roles(), scopes, stored.tools(), stored.latestVersions(), stored.launch(),
              stored.variants());
      String report = plan(at(5, UUID_A, false), before, FILE).report(-1);
      assertTrue(report.contains("Role ops may now launch: x"), report);
    }
  }
  /** As the gateway's acceptance cases have it: zones a and b, a variant for reporting and a tool's own Deny. */
  private static final String SUPPORT =
      """
      format: 3
      roles:
        support: {}
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
      zones:
        a:
          name: Zone A
          launch: { roles: { rules: { support: allow } } }
          systems: { a3: { name: System A3, launch: { roles: { rules: { support: deny } } } } }
        b:
          name: Zone B
          launch: { roles: { rules: { support: deny } } }
          systems: { b5: { name: System B5, launch: { roles: { rules: { support: allow } } } } }
      tools:
        - { id: a-status, zone: a, runAs: me, executable: /bin/echo }
        - id: a-verify
          zone: a
          system: a3
          runAs: me
          executable: /bin/echo
          args: ["{database}"]
          params: { database: { type: enum, values: [reporting, production] } }
          launch: { roles: { rules: { support: deny } } }
        - id: a-verify-support
          name: a-verify (support)
          zone: a
          system: a3
          variantOf: a-verify
          limits: { database: [reporting] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: b-report, zone: b, system: b5, runAs: me, executable: /bin/echo }
        - { id: b-restore, zone: b, system: b5, runAs: me, executable: /bin/echo, launch: { roles: { rules: { support: deny } } } }
      """;

  /**
   * A tool a file leaves out is retired with its rules, which the summary names. Brought back without them, they're
   * dropped, and said so.
   */
  @Test
  void keepsTheRulesOfWhatIsRetiredAndSaysWhatGoes() {
    Snapshot before = stored(SUPPORT);
    String retired = SUPPORT.replaceAll("(?m)^.*id: b-restore.*\n", "");
    ImportPlan plan = plan(at(5, UUID_A, false), before, retired);
    assertEquals(List.of(), plan.problems());
    String kept = "Kept permissions of what's retired: support on tool:b-restore (launch: deny)";
    assertTrue(plan.summary().endsWith("Retired: tool:b-restore. " + kept), plan.summary());
    assertTrue(plan.report(-1).contains("support on tool:b-restore (launch: deny)"), plan.report(-1));
    Snapshot without = plan.after();
    assertEquals(before.launch().get("tool:b-restore"), without.launch().get("tool:b-restore"));
    // Said once
    assertFalse(plan(at(6, UUID_A, false), without, retired).summary().contains("Kept"));

    // Back with them: nothing dropped. Back without: both
    assertFalse(plan(at(6, UUID_A, false), without, SUPPORT).summary().contains("Dropped"));
    String back =
        SUPPORT.replace("executable: /bin/echo, launch: { roles: { rules: { support: deny } } } }", "executable: /bin/echo }");
    ImportPlan dropping = plan(at(6, UUID_A, false), without, back);
    assertEquals(List.of(), dropping.problems());
    assertTrue(
        dropping.summary().contains(
            "Dropped permissions of what's back, as the file doesn't have them: support on tool:b-restore (launch: deny). "),
        dropping.summary());
    assertEquals(null, dropping.after().launch().get("tool:b-restore"));

    // A variant that goes is retired, and its rules stay
    String unlimited = SUPPORT.replaceAll("(?m)^  - id: a-verify-support\n(    .*\n)*", "")
        .replace("    launch: { roles: { rules: { support: deny } } }\n  - { id: b-report", "    launch: { roles: { rules: { support: allow } } }\n  - { id: b-report");
    assertFalse(unlimited.contains("a-verify-support"), unlimited);
    ImportPlan withoutVariant = plan(at(6, UUID_A, false), before, unlimited);
    assertTrue(withoutVariant.summary().contains("Retired: tool:a-verify-support. Kept permissions of what's retired:"
        + " everyone on tool:a-verify-support (launch: deny, roles: replace, users: replace),"
        + " support on tool:a-verify-support (launch: allow)"), withoutVariant.summary());
  }

  /** Two tools that let only support in, whatever's inherited: one of them of Podman. */
  private static final String OWN =
      """
      format: 3
      roles:
        support: {}
        ops: {}
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=carol, roles: [ops] }
      zones:
        a: { name: Zone A, launch: { roles: { rules: { support: allow, ops: allow } } } }
      tools:
        - { id: a-status, zone: a, runAs: me, executable: /bin/echo }
      @TOOLS@
      """;

  private static final String OWN_TOOLS =
      """
        - id: purge
          zone: a
          runAs: me
          executable: /bin/true
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - id: sandbox
          zone: a
          backend: podman
          runAs: sandbox
          executable: /usr/bin/python3
          container: { image: "localhost/python:3" }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
      """;

  private static String own(String tools) {
    return OWN.replace("@TOOLS@\n", tools.indent(0));
  }

  /**
   * Retired by a file that leaves them out, tools keep their rules as they're stored: those of roles and of users, also
   * those an admin added. Brought back, they get their rules of the file again.
   */
  @Test
  void retiringToolsThatNeedTheirOwnGrantsKeepsTheirRules() {
    Snapshot first = stored(own(OWN_TOOLS));
    String carol =
        first.users().values().stream()
            .filter(u -> u.certIdentity().equals("CN=carol"))
            .findFirst()
            .orElseThrow()
            .id();
    Map<String, Snapshot.Launch> launch = new TreeMap<>(first.launch());
    for (String scope : List.of("tool:purge", "tool:sandbox")) {
      Snapshot.Launch made = launch.get(scope);
      assertEquals(new Snapshot.Launch("DENY", 1, Map.of("support", "ALLOW"), 1, Map.of()), made);
      // As an admin may have added since
      launch.put(scope, new Snapshot.Launch("DENY", 1, made.roles(), 1, Map.of(carol, "ALLOW")));
    }
    Snapshot before =
        new Snapshot(
            first.users(), first.roles(), first.scopes(), first.tools(), first.latestVersions(), launch,
            first.variants());

    String retired = own("");
    ImportPlan plan = plan(at(5, UUID_A, false), before, retired);
    assertEquals(List.of(), plan.problems());
    assertTrue(plan.summary().contains("Retired: tool:purge, tool:sandbox"), plan.summary());
    for (String scope : List.of("tool:purge", "tool:sandbox")) {
      assertEquals(launch.get(scope), plan.after().launch().get(scope), scope);
    }
    // Again, it changes none of them
    ImportPlan again = plan(at(6, UUID_A, false), plan.after(), retired);
    assertEquals(List.of(), again.problems());
    assertEquals(plan.after().launch(), again.after().launch());

    // Back: the file's grants, as when first imported, and nobody else's
    ImportPlan back = plan(at(6, UUID_A, false), plan.after(), own(OWN_TOOLS));
    assertEquals(List.of(), back.problems());
    for (String scope : List.of("tool:purge", "tool:sandbox")) {
      assertEquals(first.launch().get(scope), back.after().launch().get(scope), scope);
    }
  }
}
