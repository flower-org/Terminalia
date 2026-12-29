package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import com.terminalia.db.ImportPlan.Verdict;
import com.terminalia.tool.ImportFile;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
    return Snapshot.EMPTY.imported(ImportFile.parse(yaml));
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
    assertTrue(report.contains("Exceptions removed, so it's inherited now: support on tool:t: launch deny, now allow from zone:a"),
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
    // As before, p needed a permission of its own, so its rules deny all and replace those inherited
    assertFalse(report.contains("support on tool:p"), report);

    // Without the explicit protection, what's inherited counts
    report = plan(at(5, UUID_A, false), stored, FILE.replace(", explicitLaunch: true", "")).report(-1);
    assertTrue(report.contains("Role support may now launch: p (inherited from zone:a)"), report);

    // Its own permission instead of the one it inherited
    report = plan(at(5, UUID_A, false), stored, FILE.replace("{ tool: x, othersRecordings: none }",
        "{ tool: x, launch: allow, othersRecordings: none }")).report(-1);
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
      Map<String, Snapshot.Scope> scopes = new TreeMap<>(stored.scopes());
      scopes.put(damaged.id(), damaged);
      Snapshot before =
          new Snapshot(
              stored.users(), stored.roles(), scopes, stored.tools(), stored.latestVersions(), stored.permissions(),
              stored.launch(), stored.variants());
      String report = plan(at(5, UUID_A, false), before, FILE).report(-1);
      assertTrue(report.contains("Role ops may now launch: x"), report);
    }
  }
  /** As the gateway's acceptance cases have it, of format 1: zones a and b, a limited grant and a tool's own Deny. */
  private static final String SUPPORT =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow }
            - { zone: a, system: a3, launch: none }
            - { tool: a-verify, launch: allow, limits: { database: [reporting] } }
            - { zone: b, launch: none }
            - { zone: b, system: b5, launch: allow, othersRecordings: none }
            - { tool: b-restore, launch: none, othersRecordings: none }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
      zones:
        a: { name: Zone A, systems: { a3: { name: System A3 } } }
        b: { name: Zone B, systems: { b5: { name: System B5 } } }
      tools:
        - { id: a-status, zone: a, runAs: me, executable: /bin/echo }
        - id: a-verify
          zone: a
          system: a3
          runAs: me
          executable: /bin/echo
          args: ["{database}"]
          params: { database: { type: enum, values: [reporting, production] } }
        - { id: b-report, zone: b, system: b5, runAs: me, executable: /bin/echo }
        - { id: b-restore, zone: b, system: b5, runAs: me, executable: /bin/echo }
      """;

  /**
   * A tool a file of format 1 leaves out is retired with its rules, which the summary names: they're checked against
   * nothing, as its settings of version 8 are gone. Brought back without them, they're dropped, and said so.
   */
  @Test
  void keepsTheRulesOfWhatIsRetiredAndSaysWhatGoes() {
    Snapshot before = stored(SUPPORT);
    String retired = SUPPORT.replaceAll("(?m)^.*(id|tool): b-restore.*\n", "");
    ImportPlan plan = plan(at(5, UUID_A, false), before, retired);
    assertEquals(List.of(), plan.problems());
    String kept = "Kept permissions of what's retired: support on tool:b-restore (launch: deny, othersRecordings: none)";
    assertTrue(plan.summary().endsWith("Retired: tool:b-restore. " + kept), plan.summary());
    assertTrue(plan.summary().contains("5 permissions. Launch settings of format 1 written as launch rules and variants. "),
        plan.summary());
    assertTrue(plan.report(-1).contains("support on tool:b-restore (launch: deny, othersRecordings: none)"), plan.report(-1));
    Snapshot without = plan.after();
    assertEquals(before.launch().get("tool:b-restore"), without.launch().get("tool:b-restore"));
    // Said once
    assertFalse(plan(at(6, UUID_A, false), without, retired).summary().contains("Kept"));

    // Back with them: nothing dropped. Back without: both
    assertFalse(plan(at(6, UUID_A, false), without, SUPPORT).summary().contains("Dropped"));
    String back = SUPPORT.replaceAll("(?m)^.*tool: b-restore.*\n", "");
    ImportPlan dropping = plan(at(6, UUID_A, false), without, back);
    assertEquals(List.of(), dropping.problems());
    assertTrue(
        dropping.summary().contains(
            "Dropped permissions of what's back, as the file doesn't have them: support on tool:b-restore (launch: deny,"
                + " othersRecordings: none). "),
        dropping.summary());
    assertEquals(null, dropping.after().launch().get("tool:b-restore"));

    // A limited grant that goes retires its variant, whose rules stay
    ImportPlan unlimited =
        plan(at(6, UUID_A, false), before, SUPPORT.replace(", limits: { database: [reporting] }", ""));
    assertTrue(unlimited.summary().contains("Retired: tool:a-verify-support. Kept permissions of what's retired:"
        + " everyone on tool:a-verify-support (launch: deny, roles: replace, users: replace),"
        + " support on tool:a-verify-support (launch: allow)"), unlimited.summary());
  }

  /** Of format 1: a tool that needs its own grants, and a Podman tool, each granted to support. */
  private static final String OWN =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow }
      @GRANTS@
        ops:
          access:
            - { zone: a, launch: allow }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=carol, roles: [ops] }
      zones:
        a: { name: Zone A }
      tools:
        - { id: a-status, zone: a, runAs: me, executable: /bin/echo }
      @TOOLS@
      """;

  private static final String OWN_GRANTS =
      """
            - { tool: purge, launch: allow }
            - { tool: sandbox, launch: allow }
      """;

  private static final String OWN_TOOLS =
      """
        - { id: purge, zone: a, runAs: me, executable: /bin/true, explicitLaunch: true }
        - id: sandbox
          zone: a
          backend: podman
          runAs: sandbox
          executable: /usr/bin/python3
          container: { image: "localhost/python:3" }
      """;

  private static String own(String grants, String tools) {
    return OWN.replace("@GRANTS@\n", grants.indent(0)).replace("@TOOLS@\n", tools.indent(0));
  }

  /**
   * Retired by a file of format 1 that leaves them out, tools that need their own grants keep their rules as they're
   * stored: those of roles and of users. Brought back, they get their rules of the file again.
   */
  @Test
  void retiringToolsThatNeedTheirOwnGrantsKeepsTheirRules() {
    Snapshot migrated = stored(own(OWN_GRANTS, OWN_TOOLS));
    String carol =
        migrated.users().values().stream()
            .filter(u -> u.certIdentity().equals("CN=carol"))
            .findFirst()
            .orElseThrow()
            .id();
    Map<String, Snapshot.Launch> launch = new TreeMap<>(migrated.launch());
    for (String scope : List.of("tool:purge", "tool:sandbox")) {
      Snapshot.Launch made = launch.get(scope);
      assertEquals(new Snapshot.Launch("DENY", 1, Map.of("support", "ALLOW"), 1, Map.of()), made);
      // As an admin may have added since
      launch.put(scope, new Snapshot.Launch("DENY", 1, made.roles(), 1, Map.of(carol, "ALLOW")));
    }
    Snapshot before =
        new Snapshot(
            migrated.users(), migrated.roles(), migrated.scopes(), migrated.tools(), migrated.latestVersions(),
            migrated.permissions(), launch, migrated.variants());

    String retired = own("", "");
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

    // Settings for them, while it leaves them out, aren't accepted: nothing could change their rules
    String setting = own("      - { tool: purge, launch: none }\n", "");
    assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(setting));

    // Back: the file's grants, as when first imported, and nobody else's
    ImportPlan back = plan(at(6, UUID_A, false), plan.after(), own(OWN_GRANTS, OWN_TOOLS));
    assertEquals(List.of(), back.problems());
    for (String scope : List.of("tool:purge", "tool:sandbox")) {
      assertEquals(migrated.launch().get(scope), back.after().launch().get(scope), scope);
    }
  }
}
