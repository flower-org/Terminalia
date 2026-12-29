package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Configuration.State;
import com.terminalia.db.ImportPlan.Verdict;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Files of format 2, with launch rules and variants, and those of format 1, whose launch settings are migrated. */
class LaunchFormatTest {
  private static final Revision REVISION = new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592");

  /** Of version 8: launch settings on roles, limits on a grant, explicitLaunch. */
  private static final String OLD =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow, ownRecordings: download }
            - { tool: t, launch: allow, limits: { count: { min: 2, max: 5 }, service: [billing] } }
            - { tool: purge, launch: allow }
        ops: { access: [{ zone: a, system: s, launch: allow }] }
        viewers: { access: [{ tool: t, launch: none, othersRecordings: replay }] }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=sam, roles: [ops] }
        - { certIdentity: CN=val, roles: [viewers, support] }
      zones:
        a: { name: A, systems: { s: { name: S } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}", { option: --count, param: count }]
          params:
            service: { type: enum, values: [billing, orders], required: true }
            count: { type: integer, min: 1, max: 9, optional: true }
        - { id: purge, zone: a, runAs: me, executable: /bin/true, explicitLaunch: true }
        - { id: x, zone: a, system: s, runAs: me, executable: /bin/true }
      """;

  /** Of format 2: each kind of rule, an empty replacement, a user rule and a variant. */
  private static final String NEW =
      """
      format: 2
      roles:
        support: { access: [{ zone: a, ownRecordings: download }] }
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

  private static String refused(String yaml) {
    return assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(yaml)).getMessage();
  }

  @Test
  void readsLaunchRulesAndVariants() {
    ImportFile file = ImportFile.parse(NEW);
    assertEquals(2, file.format());
    assertEquals(
        new LaunchRules.Block(
            LaunchRules.Decision.DENY, false, Map.of("support", LaunchRules.Decision.ALLOW), false, Map.of()),
        file.launch().get("zone:a"));
    // An empty replacement is kept: it takes away what's inherited
    LaunchRules.Block t = file.launch().get("tool:t");
    assertTrue(t.rolesReplace() && t.roles().isEmpty(), t.toString());
    assertEquals(Map.of("CN=sam", LaunchRules.Decision.ALLOW), t.users());
    assertEquals(new ImportFile.Variant("t", null, Map.of("service", new Limit(List.of("billing"), null, null))),
        file.variants().get("t-billing"));
    var variant = file.tools().stream().filter(tool -> tool.id().equals("t-billing")).findFirst().orElseThrow();
    assertEquals("T for billing", variant.name());
    assertEquals("/bin/echo", variant.executable());
    // Without explicitLaunch, also for podman: rules keep out what's inherited
    assertFalse(file.tools().stream().anyMatch(tool -> tool.explicitLaunch()));
    assertTrue(file.launch().keySet().containsAll(Set.of("zone:a", "system:a/s", "tool:t", "tool:t-billing")));
  }

  @Test
  void refusesWhatIsntOfItsFormat() {
    String three = refused("format: 3\n" + NEW.substring("format: 2\n".length()));
    assertTrue(three.contains("format must be 2"), three);
    String one = NEW.replace("format: 2\n", "");
    assertTrue(refused(one).contains("zone a: launch rules need format: 2"), refused(one));
    String noRules =
        one.replaceAll("(?m)^ *launch: .*\n", "").replaceAll(", launch: \\{.*} }", " }");
    assertTrue(refused(noRules).contains("tool t-billing: variantOf, generatedFor and limits are for variants"),
        refused(noRules));
    assertTrue(
        refused(NEW.replace("access: [{ zone: a, ownRecordings: download }]", "access: [{ zone: a, launch: allow }]"))
            .contains("A role's access is only for recordings"));
    assertTrue(
        refused(NEW.replace("access: [{ zone: a, ownRecordings: download }]",
                "access: [{ tool: t, limits: { service: [billing] } }]"))
            .contains("A role's access is only for recordings"));
    assertTrue(refused(NEW.replace("executable: /bin/echo\n", "executable: /bin/echo\n    explicitLaunch: true\n"))
        .contains("explicitLaunch is gone in format 2"));
  }

  @Test
  void refusesRulesThatDontSuitTheFile() {
    for (String[] wrong :
        new String[][] {
          {"all: deny", "all: maybe", "zone a: launch: all must be allow or deny"},
          {"{ support: allow } } }", "{ nobody: allow } } }", "zone a: launch: roles: no role nobody"},
          {"CN=sam: allow", "CN=eve: allow", "tool t: launch: users: no user CN=eve among users"},
          {"CN=sam: allow", "CN=sam: yes", "launch: users: CN=sam must be allow or deny"},
          {"roles: { mode: replace }", "roles: { mode: swap }", "mode must be merge or replace"},
        }) {
      String message = refused(NEW.replace(wrong[0], wrong[1]));
      assertTrue(message.contains(wrong[2]), wrong[2] + " in " + message);
    }
  }

  @Test
  void refusesVariantsThatDontSuitTheirBase() {
    for (String[] wrong :
        new String[][] {
          {"variantOf: t", "variantOf: nothing", "variantOf names no tool of the file: nothing"},
          {"variantOf: t", "variantOf: purge", "tool t-billing, limit service: the tool has no such parameter"},
          {"limits: { service: [billing] }", "limits: { service: [billing, hr] }", "tool t-billing"},
          {"limits: { service: [billing] }", "limits: { missing: [1] }", "tool t-billing"},
          {"limits: { service: [billing] }", "limits: {}", "tool t-billing"},
          {"variantOf: t", "variantOf: t\n    executable: /bin/rm", "a variant runs what its base runs"},
          {"variantOf: t", "variantOf: t\n    generatedFor: not an id", "generatedFor"},
        }) {
      String message = refused(NEW.replace(wrong[0], wrong[1]));
      assertTrue(message.contains(wrong[2]), wrong[2] + " in " + message);
    }
    // Not of a variant
    String ofVariant =
        NEW + """
          - { id: t-twice, zone: a, variantOf: t-billing, limits: { service: [billing] } }
        """;
    assertTrue(refused(ofVariant).contains("tool t-twice"), refused(ofVariant));
    // Nor active while its base is retired
    String retiredBase = NEW.replace("    system: s\n    runAs: me", "    system: s\n    retired: true\n    runAs: me");
    assertTrue(refused(retiredBase).contains("its base t is retired, so it must be as well"), refused(retiredBase));
  }

  @Test
  void writesAndReadsItBackAsItIs() {
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
    String yaml = Export.yaml(stored, REVISION);
    for (String expected :
        List.of("format: 2\n", "variantOf: t", "all: deny", "mode: replace", "CN=sam: allow", "support: allow")) {
      assertTrue(yaml.contains(expected), expected + " in\n" + yaml);
    }
    assertFalse(yaml.contains("explicitLaunch"), yaml);
    Snapshot again = stored.imported(ImportFile.parse(yaml));
    assertEquals(List.of(), Configuration.changes(stored.items(), again.items()));
    assertEquals(stored.launch(), again.launch());
    assertEquals(stored.variants(), again.variants());
    assertEquals(Verdict.CURRENT, plan(at(5, true), stored, yaml).verdict());
    // Users by their id, written by their identity
    String sam = stored.users().get("CN=sam").id();
    assertEquals(Map.of(sam, "ALLOW"), stored.launch().get("tool:t").users());
  }

  /** What the upgrade writes of a database of version 8, and what an import of its file writes, are the same. */
  @Test
  void aFileOfFormat1IsImportedAsTheUpgradeWritesIt() {
    // As version 8 stores it
    Snapshot old = Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD));
    LaunchMigration.Result upgrade = LaunchMigration.migrate(old, Set.of());
    assertEquals(List.of(), LaunchMigration.differences(old, upgrade));
    Snapshot upgraded = upgrade.migrated();
    assertEquals(Set.of("t-support"), upgraded.variants().keySet());

    // Imported where it's stored, so that the users keep their ids
    Snapshot imported = old.imported(ImportFile.parse(OLD));
    assertEquals(List.of(), Configuration.changes(upgraded.items(), imported.items()));
    assertEquals(upgraded.launch(), imported.launch());
    assertEquals(upgraded.variants(), imported.variants());

    // On the upgraded database, the old file and the new one change nothing: no versions, no revision
    ImportPlan again = plan(at(5, true), upgraded, OLD);
    assertEquals(Verdict.CURRENT, again.verdict(), again.report(-1));
    assertEquals(upgraded.latestVersions(), again.after().latestVersions());
    String exported = Export.yaml(upgraded, REVISION);
    assertEquals(Verdict.CURRENT, plan(at(13, false), upgraded, exported).verdict());
    assertEquals(Verdict.CURRENT, plan(at(13, true), upgraded, exported.replaceFirst("(?m)^revision: .*\n", ""))
        .verdict());

    // The report says how the settings were written
    ImportPlan fresh = plan(at(0, false), Snapshot.EMPTY, OLD);
    assertEquals(Verdict.APPLY, fresh.verdict(), fresh.problems().toString());
    assertTrue(fresh.report(-1).contains("The file's launch settings, as launch rules and variants"), fresh.report(-1));
  }

  /**
   * A stored definition may still have explicitLaunch, which a file of format 2 doesn't: that alone makes no new version.
   * Anything that runs differently does, for the tool and for its variant, which is derived from it.
   */
  @Test
  void onlyWhatRunsMakesANewVersion() {
    Snapshot upgraded = LaunchMigration.migrate(Snapshot.EMPTY.replacedBy(ImportFile.parse(OLD)), Set.of()).migrated();
    assertTrue(ToolStore.tool(upgraded.tools().get("purge").definition()).explicitLaunch());
    String exported = Export.yaml(upgraded, REVISION);
    assertEquals(upgraded.latestVersions(), plan(at(13, false), upgraded, exported).after().latestVersions());
    ImportPlan changed = plan(at(13, false), upgraded, exported.replace("executable: /bin/echo", "executable: /bin/cat"));
    assertEquals(Verdict.APPLY, changed.verdict());
    Map<String, Long> versions = changed.after().latestVersions();
    assertEquals(Long.valueOf(upgraded.latestVersions().get("t") + 1), versions.get("t"));
    assertEquals(Long.valueOf(upgraded.latestVersions().get("t-support") + 1), versions.get("t-support"));
    assertEquals(upgraded.latestVersions().get("purge"), versions.get("purge"));
    // Of format 1, explicitLaunch is still compared: it's what the launch settings are migrated by
    ImportPlan unprotected = plan(at(13, false), upgraded, OLD.replace(", explicitLaunch: true", ""));
    assertEquals(
        Long.valueOf(upgraded.latestVersions().get("purge") + 1), unprotected.after().latestVersions().get("purge"));
  }

  private static final String WITHOUT_VARIANT = NEW.replaceAll("(?m)^  - id: t-billing\n(    .*\n)*", "");

  /** Left out, it's retired, and runs what its base runs: every configuration that's imported can be exported. */
  @Test
  void aVariantLeftOutIsDerivedFromItsChangedBase() {
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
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
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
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

  @Test
  void eachBaseHasOneVariantForARole() {
    String two =
        NEW.replace("variantOf: t\n", "variantOf: t\n    generatedFor: support\n")
            + "  - { id: t-orders, zone: a, variantOf: t, generatedFor: support, limits: { service: [orders] } }\n";
    assertTrue(refused(two).contains("tool t-billing is already the variant of t made for role support"), refused(two));
    // Nor one besides that the database keeps
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW.replace("variantOf: t\n", "variantOf: t\n    generatedFor: support\n")));
    ImportPlan plan =
        plan(at(5, false), stored,
            WITHOUT_VARIANT + "  - { id: t-orders, zone: a, variantOf: t, generatedFor: support, limits: { service: [orders] } }\n");
    assertEquals(Verdict.REFUSED, plan.verdict());
    assertTrue(plan.problems().toString().contains("variant t-billing is already the one of t made for role support"),
        plan.problems().toString());
    // Made for no role, there may be more
    String unmade = NEW + "  - { id: t-orders, zone: a, variantOf: t, limits: { service: [orders] } }\n";
    assertEquals(2, ImportFile.parse(unmade).variants().size());
  }

  /** What a person's own rules change, also of someone without roles. */
  @Test
  void reportsWhatEachPersonMayLaunch() {
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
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
    Snapshot stored2 = Snapshot.EMPTY.imported(ImportFile.parse(disabled).withAdmin("CN=sam"));
    String unlaunched = disabled.replace("CN=sam: allow", "CN=sam: deny");
    report = ImportPlan.of(at(5, false), stored2, ImportFile.parse(unlaunched).withAdmin("CN=sam"), null).report(-1);
    assertTrue(report.contains("CN=sam may no longer launch: t"), report);
    report = ImportPlan.of(at(5, false), stored2, ImportFile.parse(unlaunched), null).report(-1);
    assertFalse(report.contains("CN=sam may no longer launch"), report);
  }

  @Test
  void aVariantStaysWhatItIs() {
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
    // Made for a role, or for another base
    for (String changed :
        List.of(
            NEW.replace("variantOf: t\n", "variantOf: t\n    generatedFor: support\n"),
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
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(NEW));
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
    Snapshot stored = Snapshot.EMPTY.imported(ImportFile.parse(ranged));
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
