package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import com.terminalia.db.ImportPlan.Verdict;
import com.terminalia.tool.ImportFile;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Preview and import decide the same way: what they compare, and when they refuse. Without a database. */
class ImportPlanTest {
  private static final String UUID_A = "87ec6580-4a48-4430-a8dc-7b697df2f592";
  private static final String UUID_B = "0c2b1b4e-7d0a-4a3f-9e57-1f6f3c6c9a11";

  private static final String FILE =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow, othersRecordings: replay }
            - { tool: t, launch: none }
            - { tool: x, othersRecordings: none }
        ops: { access: [{ zone: a, system: s, launch: allow }] }
        admins: { admin: true }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=sam, roles: [ops] }
      zones:
        a: { name: A, systems: { s: { name: S } } }
      tools:
        - { id: t, zone: a, runAs: me, executable: /bin/echo, args: ["dummy-value"] }
        - { id: x, zone: a, system: s, runAs: me, executable: /bin/true }
        - { id: p, zone: a, runAs: me, executable: /bin/true, explicitLaunch: true }
      """;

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
    report = plan(at(5, UUID_A, false), stored, FILE.replace("ops: {", "ops: { admin: true,")).report(-1);
    assertTrue(report.contains("Roles whose users are now admins: ops"), report);
    assertTrue(report.contains("People who are now admins: CN=sam"), report);
  }

  /** The exception goes, and what the role has for the zone takes its place. */
  @Test
  void reportsWhatsInheritedOnceAnExceptionIsRemoved() {
    Snapshot stored = stored(FILE);
    String report =
        plan(at(5, UUID_A, false), stored, FILE.replace("      - { tool: t, launch: none }\n", "")).report(-1);
    assertTrue(report.contains("Exceptions removed, so it's inherited now: support on tool:t: launch none, now allow from zone:a"),
        report);
    assertTrue(report.contains("Role support may now launch: t (inherited from zone:a)"), report);

    report = plan(at(5, UUID_A, false), stored, FILE.replace("      - { tool: x, othersRecordings: none }\n", "")).report(-1);
    assertTrue(report.contains("support on tool:x: othersRecordings none, now replay from zone:a"), report);
  }

  @Test
  void reportsWhatAChangeOfWhatsInheritedDoesToTools() {
    Snapshot stored = stored(FILE);
    // Of the zone: t keeps its exception, p needs a permission of its own
    String report =
        plan(at(5, UUID_A, false), stored, FILE.replace("{ zone: a, launch: allow, othersRecordings: replay }",
            "{ zone: a, othersRecordings: replay }")).report(-1);
    assertTrue(report.contains("Role support may no longer launch: x"), report);
    assertFalse(report.contains("may no longer launch: p") || report.contains("x, p") || report.contains("t, x"), report);
    assertTrue(report.contains("support on zone:a: launch allow, now not allowed: nothing is inherited"), report);

    // Without the explicit protection, what's inherited counts
    report = plan(at(5, UUID_A, false), stored, FILE.replace(", explicitLaunch: true", "")).report(-1);
    assertTrue(report.contains("Role support may now launch: p (inherited from zone:a)"), report);

    // Its own permission instead of the one it inherited
    report = plan(at(5, UUID_A, false), stored, FILE.replace("{ tool: x, othersRecordings: none }",
        "{ tool: x, launch: allow, othersRecordings: none }")).report(-1);
    assertTrue(report.contains("Role support may still launch, but now: x (its own permission)"), report);
  }

  @Test
  void reportsHowManyRecordingsOfOthersBecomeVisible() {
    ImportPlan plan = plan(at(5, UUID_A, false), stored(FILE), CHANGED);
    assertTrue(plan.report(0).contains("couldn't before: none"), plan.report(0));
    assertTrue(plan.report(7).contains("couldn't before: 7. Some may"), plan.report(7));
    assertTrue(plan.report(1_000).contains("couldn't before: 1000."), plan.report(1_000));
    assertTrue(plan.report(1_001).contains("couldn't before: more than 1000."), plan.report(1_001));
  }

  @Test
  void looksForRecordingsOnlyIfSomeoneMaySeeMore() {
    Snapshot stored = stored(FILE);
    // Who may launch what doesn't matter
    assertEquals(List.of(), plan(at(5, UUID_A, false), stored, FILE.replace("launch: none", "launch: allow")).exposure());
    // Nor anyone disabled, or less
    assertEquals(List.of(), plan(at(5, UUID_A, false), stored, FILE.replace("othersRecordings: replay }", "}")).exposure());
    assertEquals(
        List.of(),
        plan(at(5, UUID_A, false), stored, FILE.replace("roles: [ops]", "roles: [ops, support], enabled: false"))
            .exposure());

    // Sam may replay others' in zone a, which only Bob could, so not those of Bob
    List<String> conditions =
        plan(at(5, UUID_A, false), stored, FILE.replace("roles: [ops]", "roles: [ops, support]")).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.parent_id IN ('system:a/s', 'zone:a') AND r.tool_id NOT IN ('x')"),
        conditions.get(0));
    assertTrue(conditions.get(0).contains(" AND NOT (1 = 0) AND r.user_id NOT IN ('"), conditions.get(0));

    // Downloads as well, where they could replay them already: only those, as nothing could be downloaded before
    conditions = plan(at(5, UUID_A, false), stored, FILE.replace("othersRecordings: replay }", "othersRecordings: download }"))
        .exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id NOT IN ('x')) AND NOT (1 = 0)"), conditions.get(0));

    // Two with the same roles: of each other too
    String two = FILE.replace("roles: [ops]", "roles: [support]").replace("othersRecordings: replay }", "othersRecordings: download }");
    Snapshot both = stored(FILE.replace("roles: [ops]", "roles: [support]"));
    conditions = plan(at(5, UUID_A, false), both, two).exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertFalse(conditions.get(0).contains("r.user_id NOT IN"), conditions.get(0));
  }

  @Test
  void anExceptionRemovedShowsRecordingsAgain() {
    List<String> conditions =
        plan(at(5, UUID_A, false), stored(FILE), FILE.replace("      - { tool: x, othersRecordings: none }\n", ""))
            .exposure();
    assertEquals(1, conditions.size(), conditions.toString());
    assertTrue(conditions.get(0).contains("r.tool_id NOT IN ('x')"), conditions.get(0));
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
    assertTrue(conditions.get(0).contains(" AND NOT (1 = 0) AND r.user_id NOT IN ('"), conditions.get(0));
    // Not someone who's new, though: without their user, nobody could sign in as them
    report = planAs("CN=new", stored, FILE.replace("roles: [ops] }", "roles: [ops, admins] }")).report(-1);
    assertTrue(report.contains("People who are now admins: CN=new"), report);
  }

  /** What's in zone a, with an exception for each of them. */
  private static String many(int count, boolean exceptions, boolean tools) {
    StringBuilder access = new StringBuilder();
    StringBuilder list = new StringBuilder();
    for (int i = 1; i <= count; i++) {
      access.append("      - { tool: y").append(i).append(", othersRecordings: none }\n");
      list.append("  - { id: y").append(i).append(", zone: a, runAs: me, executable: /bin/true }\n");
    }
    return FILE.replace("      - { tool: x, othersRecordings: none }\n",
            "      - { tool: x, othersRecordings: none }\n" + (exceptions ? access : ""))
        + (tools ? list : "");
  }

  /** Every one, however many: what the role has instead is in each. */
  @Test
  void namesEveryExceptionRemoved() {
    String report = plan(at(5, UUID_A, false), stored(many(21, true, true)), many(21, false, true)).report(-1);
    String line =
        report.lines().filter(each -> each.startsWith("Exceptions removed")).findFirst().orElseThrow();
    assertTrue(line.contains("support on tool:y1: othersRecordings none, now replay from zone:a"), line);
    assertTrue(line.contains("support on tool:y21: othersRecordings none, now replay from zone:a"), line);
    assertFalse(line.contains(" more"), line);

    // Of what's retired now too, once
    report = plan(at(5, UUID_A, false), stored(FILE),
        FILE.replace("      - { tool: x, othersRecordings: none }\n", "").replace("/bin/true }", "/bin/true, retired: true }"))
        .report(-1);
    assertTrue(report.contains("support on tool:x, retired now: othersRecordings none, now replay from zone:a"), report);
    assertEquals(1, report.split("support on tool:x", -1).length - 1, report);
  }

  /** The file names the role, not what's retired: its settings stay, and the report says which. */
  @Test
  void namesEveryPermissionKeptForWhatsRetired() {
    String report = plan(at(5, UUID_A, false), stored(many(21, true, true)), many(21, false, false)).report(-1);
    String line = report.lines().filter(each -> each.startsWith("Permissions kept")).findFirst().orElseThrow();
    assertTrue(line.contains("support on tool:y1 (othersRecordings: none)"), line);
    assertTrue(line.contains("support on tool:y21 (othersRecordings: none)"), line);
    assertFalse(line.contains(" more"), line);
    assertFalse(report.contains("Exceptions removed"), report);
  }

  /** Stored, but not as the import would have it: such a tool can't be launched, and nothing loops. */
  @Test
  void aDamagedHierarchyIsntFollowed() {
    Snapshot stored = stored(FILE);
    for (Snapshot.Scope damaged :
        List.of(
            new Snapshot.Scope("system:a/s", "SYSTEM", "system:a/s", "S", 0, null, null),
            new Snapshot.Scope("system:a/s", "SYSTEM", "zone:b", "S", 0, null, null),
            new Snapshot.Scope("system:a/s", "ZONE", null, "S", 0, null, null))) {
      java.util.Map<String, Snapshot.Scope> scopes = new java.util.TreeMap<>(stored.scopes());
      scopes.put(damaged.id(), damaged);
      Snapshot before =
          new Snapshot(stored.users(), stored.roles(), scopes, stored.tools(), stored.latestVersions(), stored.permissions());
      String report = plan(at(5, UUID_A, false), before, FILE).report(-1);
      assertTrue(report.contains("Role ops may now launch: x"), report);
    }
  }
}
