package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import com.terminalia.db.ImportPlan.Verdict;
import com.terminalia.tool.ImportFile;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Launch rules and variants in a file: what importing and exporting them does. */
class LaunchFormatTest {
  private static final Revision REVISION = new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592");

  /** Each kind of rule, an empty replacement, a user rule and a variant. */
  private static final String NEW =
      """
      format: 3
      roles:
        support: {}
        ops: {}
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=sam, roles: [ops] }
      zones:
        a:
          name: A
          launch: { all: deny, roles: { rules: { support: allow } } }
          systems:
            s: { name: S, launch: { roles: { rules: { ops: allow } } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders], required: true } }
          launch: { roles: { mode: replace }, users: { rules: { CN=sam: allow } } }
        - id: t-billing
          name: T for billing
          zone: a
          system: s
          variantOf: t
          limits: { service: [billing] }
          launch: { roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: purge, zone: a, backend: podman, runAs: me, container: { image: x:1 } }
      """;

  private static State at(long number, boolean adminEdited) {
    return new State(new Revision(number, REVISION.id()), adminEdited);
  }

  private static ImportPlan plan(State state, Snapshot before, String yaml) {
    return ImportPlan.of(state, before, ImportFile.parse(yaml), null);
  }

  @Test
  void writesAndReadsItBackAsItIs() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    String yaml = Export.yaml(stored, REVISION);
    for (String expected :
        List.of("format: 3\n", "variantOf: t", "all: deny", "mode: replace", "CN=sam: allow", "support: allow")) {
      assertTrue(yaml.contains(expected), expected + " in\n" + yaml);
    }
    Snapshot again = stored.replacedBy(ImportFile.parse(yaml));
    assertEquals(List.of(), Configuration.changes(stored.items(), again.items()));
    assertEquals(stored.launch(), again.launch());
    assertEquals(stored.variants(), again.variants());
    assertEquals(Verdict.CURRENT, plan(at(5, true), stored, yaml).verdict());
    // Users by their id, written by their identity
    String sam = stored.users().get("CN=sam").id();
    assertEquals(Map.of(sam, "ALLOW"), stored.launch().get("tool:t").users());
  }

  /** Only what runs differently makes a new version: of the tool, and of its variant, which is derived from it. */
  @Test
  void onlyWhatRunsMakesANewVersion() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    String exported = Export.yaml(stored, REVISION);
    assertEquals(stored.latestVersions(), plan(at(13, false), stored, exported).after().latestVersions());
    ImportPlan changed = plan(at(13, false), stored, exported.replace("executable: /bin/echo", "executable: /bin/cat"));
    assertEquals(Verdict.APPLY, changed.verdict());
    Map<String, Long> versions = changed.after().latestVersions();
    assertEquals(Long.valueOf(stored.latestVersions().get("t") + 1), versions.get("t"));
    assertEquals(Long.valueOf(stored.latestVersions().get("t-billing") + 1), versions.get("t-billing"));
    assertEquals(stored.latestVersions().get("purge"), versions.get("purge"));
  }

  private static final String WITHOUT_VARIANT = NEW.replaceAll("(?m)^  - id: t-billing\n(    .*\n)*", "");

  /** Left out, it's retired, and runs what its base runs: every configuration that's imported can be exported. */
  @Test
  void aVariantLeftOutIsDerivedFromItsChangedBase() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    String changed = WITHOUT_VARIANT.replace("args: [\"{service}\"]", "args: [\"{service}\", --verbose]");
    ImportPlan plan = plan(at(5, false), stored, changed);
    assertEquals(Verdict.APPLY, plan.verdict(), plan.problems().toString());
    Snapshot after = plan.after();
    assertTrue(after.scopes().get("tool:t-billing").isRetired());
    assertEquals(after.tool("t").args(), after.tool("t-billing").args());
    assertEquals(stored.latestVersions().get("t-billing") + 1, (long) after.latestVersions().get("t-billing"));
    assertEquals("T for billing", after.tool("t-billing").name());
    String yaml = Export.yaml(after, REVISION);
    assertEquals(Verdict.CURRENT, plan(at(6, false), after, yaml).verdict());
    // Unchanged, it isn't stored again
    ImportPlan same = plan(at(5, false), stored, WITHOUT_VARIANT);
    assertEquals(stored.latestVersions().get("t-billing"), same.after().latestVersions().get("t-billing"));
    Export.yaml(same.after(), REVISION);
  }

  @Test
  void aVariantLeftOutThatNoLongerSuitsItsBaseIsntImported() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    ImportPlan plan =
        plan(at(5, false), stored, WITHOUT_VARIANT.replace("values: [billing, orders]", "values: [orders, hr]"));
    assertEquals(Verdict.REFUSED, plan.verdict());
    assertTrue(plan.problems().toString().contains("variant t-billing of t is left out of the file, but its limits don't"
        + " suit what the file has of t"), plan.problems().toString());
    // Listed with limits that suit, it is
    ImportPlan listed =
        plan(at(5, false), stored, NEW.replace("values: [billing, orders]", "values: [orders, hr]")
            .replace("limits: { service: [billing] }", "limits: { service: [hr] }"));
    assertEquals(Verdict.APPLY, listed.verdict(), listed.problems().toString());
    Export.yaml(listed.after(), REVISION);
  }

  /** What a person's own rules change, also of someone without roles. */
  @Test
  void reportsWhatEachPersonMayLaunch() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    String report = plan(at(5, false), stored, NEW.replace("CN=sam: allow", "CN=sam: deny")).report(-1);
    assertTrue(report.contains("CN=sam may no longer launch: t"), report);
    assertFalse(report.contains("Role ops may no longer launch"), report);
    String eve =
        NEW.replace("CN=sam: allow", "CN=sam: allow, CN=eve: allow")
            .replace("  - { certIdentity: CN=sam, roles: [ops] }\n",
                "  - { certIdentity: CN=sam, roles: [ops] }\n  - { certIdentity: CN=eve }\n");
    report = plan(at(5, false), stored, eve).report(-1);
    assertTrue(report.contains("CN=eve may now launch: t"), report);
    // Through a role as well
    report = plan(at(5, false), stored, NEW.replace("CN=bob, roles: [support]", "CN=bob")).report(-1);
    assertTrue(report.contains("CN=bob may no longer launch: purge, t-billing"), report);
    // Disabled, but the admin the settings name, who signs in to recover: as the admins' report has it
    String disabled = NEW.replace("{ certIdentity: CN=sam, roles: [ops] }", "{ certIdentity: CN=sam, roles: [ops], enabled: false }");
    Snapshot stored2 = Snapshot.EMPTY.replacedBy(ImportFile.parse(disabled).withAdmin("CN=sam"));
    String unlaunched = disabled.replace("CN=sam: allow", "CN=sam: deny");
    report = ImportPlan.of(at(5, false), stored2, ImportFile.parse(unlaunched).withAdmin("CN=sam"), null).report(-1);
    assertTrue(report.contains("CN=sam may no longer launch: t"), report);
    report = ImportPlan.of(at(5, false), stored2, ImportFile.parse(unlaunched), null).report(-1);
    assertFalse(report.contains("CN=sam may no longer launch"), report);
  }

  @Test
  void aVariantStaysWhatItIs() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    // Of another base
    for (String changed :
        List.of(
            NEW.replace("  - { id: purge,", "  - { id: t2, zone: a, runAs: me, executable: /bin/echo, args: [\"{service}\"],"
                    + " params: { service: { type: enum, values: [billing, orders], required: true } } }\n  - { id: purge,")
                .replace("variantOf: t\n", "variantOf: t2\n"))) {
      ImportPlan plan = plan(at(5, false), stored, changed);
      assertEquals(Verdict.REFUSED, plan.verdict());
      assertTrue(plan.problems().toString().contains("tool t-billing is a variant of t, and that can't change"),
          plan.problems().toString());
    }
    // A variant can't become an ordinary tool, nor one the variant of another
    String ordinary =
        NEW.replaceAll("(?m)^  - id: t-billing\n(    .*\n)*", "")
            + "  - { id: t-billing, zone: a, runAs: me, executable: /bin/true }\n";
    ImportPlan plan = plan(at(5, false), stored, ordinary);
    assertTrue(plan.problems().toString().contains("tool t-billing is a variant of t, and stays one"), plan.problems().toString());
    String becomes =
        NEW.replace("  - { id: purge, zone: a, backend: podman, runAs: me, container: { image: x:1 } }\n",
            "  - { id: purge, zone: a, variantOf: t, limits: { service: [orders] } }\n");
    plan = plan(at(5, false), stored, becomes);
    assertTrue(plan.problems().toString().contains("tool purge isn't a variant, and can't become one"), plan.problems().toString());
    // Retired, then gone from the file: it's still its id
    plan = plan(at(5, false), stored, WITHOUT_VARIANT);
    assertEquals(List.of(), plan.problems());
  }

  @Test
  void saysWhichVariantsTheirBaseWidens() {
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(NEW));
    // billing is still all it allows
    ImportPlan same = plan(at(5, false), stored, NEW.replace("values: [billing, orders]", "values: [billing, orders, hr]"));
    assertFalse(same.report(-1).contains("may allow more"), same.report(-1));
    // A new parameter it doesn't narrow
    String added =
        NEW.replace(
            "params: { service: { type: enum, values: [billing, orders], required: true } }",
            "params: { service: { type: enum, values: [billing, orders], required: true },"
                + " path: { type: string, optional: true } }")
            .replace("args: [\"{service}\"]", "args: [\"{service}\", { option: --path, param: path }]");
    ImportPlan wider = plan(at(5, false), stored, added);
    assertTrue(
        wider.report(-1).contains("Variants that may allow more, as their base changed: t-billing (path: new in its base,"
            + " and not narrowed)"),
        wider.report(-1));
    assertEquals(Verdict.APPLY, wider.verdict());
    // Without values in the report
    assertFalse(wider.report(-1).contains("billing (") && wider.report(-1).contains("billing, orders"));
  }

  @Test
  void aWideningRangeIsFound() {
    String ranged =
        NEW.replace("params: { service: { type: enum, values: [billing, orders], required: true } }",
                "params: { service: { type: enum, values: [billing, orders], required: true },"
                    + " n: { type: integer, min: 0, max: 5, optional: true } }")
            .replace("args: [\"{service}\"]", "args: [\"{service}\", { option: -n, param: n }]")
            .replace("limits: { service: [billing] }", "limits: { n: { min: 1 } }");
    Snapshot stored = Snapshot.EMPTY.replacedBy(ImportFile.parse(ranged));
    ImportPlan narrower = plan(at(5, false), stored, ranged.replace("n: { type: integer, min: 0, max: 5, optional: true }", "n: { type: integer, min: 0, max: 4, optional: true }"));
    assertFalse(narrower.report(-1).contains("may allow more"), narrower.report(-1));
    ImportPlan wider = plan(at(5, false), stored, ranged.replace("n: { type: integer, min: 0, max: 5, optional: true }", "n: { type: integer, min: 0, max: 9, optional: true }"));
    assertTrue(wider.report(-1).contains("t-billing (n: allows a wider range)"), wider.report(-1));
    // Lower, where the variant's own minimum still bounds it
    ImportPlan lower =
        plan(at(5, false), stored, ranged.replace("n: { type: integer, min: 0, max: 5, optional: true }",
            "n: { type: integer, min: -5, max: 5, optional: true }"));
    assertFalse(lower.report(-1).contains("may allow more"), lower.report(-1));
    // The variant itself narrows it: 1 to 5 is still all of it
    assertTrue(ToolStore.tool(stored.tools().get("t-billing").definition()).params().stream()
        .anyMatch(p -> p.limit() != null));
  }
}
