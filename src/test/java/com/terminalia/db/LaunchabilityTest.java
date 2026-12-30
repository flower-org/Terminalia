package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.ImportFile;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class LaunchabilityTest {
  private final Snapshot snapshot = LaunchFixture.snapshot();

  /** What the rules allow, of the tools that can be used: what the gateway's own statement lets each user launch. */
  @Test
  void agreesWithTheRulesForEveryUserAndTool() {
    Map<String, ToolAccess> usable = Launchability.usable(snapshot);
    assertEquals(LaunchFixture.paths(snapshot).keySet(), usable.keySet());
    for (Snapshot.User user : snapshot.users().values()) {
      Set<String> expected = new TreeSet<>();
      usable.keySet().forEach(tool -> {
        if (LaunchFixture.allowed(snapshot, user, tool)) {
          expected.add(tool);
        }
      });
      assertEquals(
          expected, Launchability.launchable(snapshot.rules(), usable, user.id(), user.roles()), user.certIdentity());
    }
  }

  /**
   * A tool whose rules allow it, but which can't be used, can't be launched, so it gives nobody its recordings. The
   * others still can, and what an import repairs it with can be compared with it.
   */
  @Test
  void aToolThatCantBeUsedIsntLaunchableWhateverItsRulesSay() {
    Snapshot.User bob = snapshot.users().get("CN=bob");
    assertTrue(Launchability.launchable(snapshot.rules(), Launchability.usable(snapshot), bob.id(), bob.roles())
        .contains("purge"));
    Set<String> others = new TreeSet<>(Launchability.usable(snapshot).keySet());
    others.remove("purge");
    for (String damaged : new String[] {"{", "{\"id\": \"other\"}", "{\"id\": \"purge\"}", "null", " null ", "[]", "\"purge\""}) {
      Map<String, Snapshot.StoredTool> tools = new HashMap<>(snapshot.tools());
      Snapshot.StoredTool purge = tools.get("purge");
      tools.put("purge", new Snapshot.StoredTool("purge", purge.scope(), purge.version(), damaged));
      Snapshot broken = new Snapshot(
          snapshot.users(), snapshot.roles(), snapshot.scopes(), tools, snapshot.latestVersions(),
          snapshot.launch(), snapshot.variants());
      Map<String, ToolAccess> usable = Launchability.usable(broken);
      assertFalse(usable.containsKey("purge"), damaged);
      assertFalse(Launchability.launchable(broken.rules(), usable, bob.id(), bob.roles()).contains("purge"), damaged);
      assertEquals(others, usable.keySet(), damaged);
      // Both ways: as what's stored, which the import repairs, and as what it would be
      Exposure.conditions(broken, snapshot, null);
      Exposure.conditions(snapshot, broken, null);
    }
  }

  /**
   * As the gateway's query finds a tool whose parent is another tool: no zone, and no recording policy. Unusable, and
   * nothing fails, so the other tools still are.
   */
  @Test
  void aToolInAnotherToolIsntUsable() {
    Snapshot.StoredTool purge = snapshot.tools().get("purge");
    String zone = "zone:a";
    // The flag is checked only once the path is valid
    assertTrue(Launchability.usable(
        "purge", purge.version(), purge.definition(), purge.scope(), zone, zone, "A", null, Boolean.TRUE, false).isPresent());
    for (String[] path : new String[][] {{"tool:t", "system:a/s"}, {"tool:t", null}, {"tool:t", "tool:t"}}) {
      assertFalse(Launchability.usable(
          "purge", purge.version(), purge.definition(), purge.scope(), path[0], path[1], "A", null, null, true).isPresent(),
          String.join(" ", java.util.Arrays.asList(path)));
    }
    // A zone without its flag
    assertFalse(Launchability.usable(
        "purge", purge.version(), purge.definition(), purge.scope(), zone, zone, "A", null, null, true).isPresent());
  }

  @Test
  void aRetiredToolOrPlaceIsntLaunchable() {
    for (String retired : new String[] {"tool:purge", "zone:a"}) {
      Map<String, Snapshot.Scope> scopes = new HashMap<>(snapshot.scopes());
      scopes.put(retired, scopes.get(retired).asRetired());
      Snapshot changed = new Snapshot(
          snapshot.users(), snapshot.roles(), scopes, snapshot.tools(), snapshot.latestVersions(),
          snapshot.launch(), snapshot.variants());
      assertFalse(Launchability.usable(changed).containsKey("purge"), retired);
    }
  }

  // Recordings follow launch: which a person sees, as the gateway finds it from what's stored

  private static Snapshot imported(String yaml) {
    return Snapshot.EMPTY.replacedBy(ImportFile.parse("format: 3\n" + yaml));
  }

  private static RecordingAccess recordings(Snapshot snapshot, String identity) {
    return Launchability.recordings(snapshot, Launchability.usable(snapshot), snapshot.users().get(identity));
  }

  private static String id(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  /**
   * A command split into a variant keeps its earlier recordings: a Support member left with only the variant no longer
   * sees them, and one who is also a DBA still does.
   */
  @Test
  void aSplitCommandsRecordingsStayWithTheOriginal() {
    Snapshot snapshot = imported(
        """
        roles:
          support:
          dba:
        users:
          - { certIdentity: CN=sue, roles: [support] }
          - { certIdentity: CN=dan, roles: [support, dba] }
        zones:
          a: { name: A }
        tools:
          - id: verify
            zone: a
            runAs: me
            executable: /bin/echo
            args: ["{database}"]
            params: { database: { type: enum, values: [reporting, production], required: true } }
            launch: { roles: { rules: { dba: allow } } }
          - id: verify-reporting
            zone: a
            variantOf: verify
            limits: { database: [reporting] }
            launch: { roles: { rules: { support: allow } } }
        """);
    String sue = id(snapshot, "CN=sue");
    String dan = id(snapshot, "CN=dan");
    RecordingAccess sues = recordings(snapshot, "CN=sue");
    assertFalse(sues.sees(sue, "verify"));
    assertTrue(sues.sees(sue, "verify-reporting"));
    RecordingAccess dans = recordings(snapshot, "CN=dan");
    assertTrue(dans.sees(dan, "verify"));
    assertTrue(dans.sees(dan, "verify-reporting"));
    // Users, so neither sees the other's
    assertFalse(dans.sees(sue, "verify-reporting"));
  }

  /** Two reviewers with the same roles and opposing direct rules: only the one allowed sees others' recordings. */
  @Test
  void opposingDirectRulesDecideForEachReviewer() {
    Snapshot snapshot = imported(
        """
        roles:
          review: { reviewer: true }
        users:
          - { certIdentity: CN=yes, roles: [review] }
          - { certIdentity: CN=no, roles: [review] }
          - { certIdentity: CN=eve }
        zones:
          a: { name: A, launch: { roles: { rules: { review: allow } } } }
        tools:
          - id: t
            zone: a
            runAs: me
            executable: /bin/true
            launch: { users: { rules: { CN=yes: allow, CN=no: deny } } }
        """);
    String eve = id(snapshot, "CN=eve");
    String no = id(snapshot, "CN=no");
    assertEquals(RecordingAccess.Kind.REVIEWER, recordings(snapshot, "CN=yes").kind());
    assertTrue(recordings(snapshot, "CN=yes").sees(eve, "t"));
    assertFalse(recordings(snapshot, "CN=no").sees(eve, "t"));
    assertFalse(recordings(snapshot, "CN=no").sees(no, "t"));
  }

  /** A retired command shows nobody its recordings, nor does one that can't be used, whatever its rules allow. */
  @Test
  void nobodySeesRecordingsOfARetiredOrUnusableCommand() {
    String yaml =
        """
        roles:
          boss: { admin: true }
        users:
          - { certIdentity: CN=amy, roles: [boss] }
        zones:
          a: { name: A, launch: { all: allow } }
        tools:
          - { id: t, zone: a, runAs: me, executable: /bin/true }
          - { id: old, zone: a, runAs: me, executable: /bin/true, retired: true }
        """;
    Snapshot snapshot = imported(yaml);
    String amy = id(snapshot, "CN=amy");
    assertTrue(recordings(snapshot, "CN=amy").sees(amy, "t"));
    assertFalse(recordings(snapshot, "CN=amy").sees(amy, "old"));
    Map<String, Snapshot.StoredTool> tools = new HashMap<>(snapshot.tools());
    Snapshot.StoredTool t = tools.get("t");
    tools.put("t", new Snapshot.StoredTool("t", t.scope(), t.version(), "{\"id\": \"t\"}"));
    Snapshot damaged = new Snapshot(
        snapshot.users(), snapshot.roles(), snapshot.scopes(), tools, snapshot.latestVersions(), snapshot.launch(),
        snapshot.variants());
    assertFalse(recordings(damaged, "CN=amy").sees(amy, "t"));
    assertFalse(recordings(damaged, "CN=amy").sees("someone", "t"));
  }

  /** A command moved to another system: who sees its recordings, earlier ones included, follows its current place. */
  @Test
  void visibilityFollowsAMovedCommand() {
    String yaml =
        """
        roles:
          east: { reviewer: true }
          west: { reviewer: true }
        users:
          - { certIdentity: CN=ed, roles: [east] }
          - { certIdentity: CN=wes, roles: [west] }
          - { certIdentity: CN=eve }
        zones:
          a:
            name: A
            systems:
              e: { name: E, launch: { roles: { rules: { east: allow } } } }
              w: { name: W, launch: { roles: { rules: { west: allow } } } }
        tools:
          - { id: t, zone: a, system: e, runAs: me, executable: /bin/true }
        """;
    Snapshot before = imported(yaml);
    String eve = id(before, "CN=eve");
    assertTrue(recordings(before, "CN=ed").sees(eve, "t"));
    assertFalse(recordings(before, "CN=wes").sees(eve, "t"));
    Snapshot after = before.replacedBy(ImportFile.parse("format: 3\n" + yaml.replace("system: e", "system: w")));
    assertEquals(eve, id(after, "CN=eve"));
    assertFalse(recordings(after, "CN=ed").sees(eve, "t"));
    assertTrue(recordings(after, "CN=wes").sees(eve, "t"));
  }

  /** An admin sees everyone's recordings, but only of the commands they may launch. */
  @Test
  void anAdminSeesOthersRecordingsOnlyOfWhatTheyMayLaunch() {
    Snapshot snapshot = imported(
        """
        roles:
          boss: { admin: true }
        users:
          - { certIdentity: CN=amy, roles: [boss] }
          - { certIdentity: CN=eve }
        zones:
          a: { name: A, launch: { roles: { rules: { boss: allow } } } }
        tools:
          - { id: t, zone: a, runAs: me, executable: /bin/true }
          - { id: r, zone: a, runAs: me, executable: /bin/true, launch: { roles: { mode: replace } } }
        """);
    String eve = id(snapshot, "CN=eve");
    RecordingAccess amy = recordings(snapshot, "CN=amy");
    assertEquals(RecordingAccess.Kind.ADMIN, amy.kind());
    assertTrue(amy.sees(eve, "t"));
    assertFalse(amy.sees(eve, "r"));
    assertFalse(amy.sees(id(snapshot, "CN=amy"), "r"));
  }

  // A variant is used only as what's stored says it is: with its limits, as its base runs, and while its base can be

  private static final String VARIANT =
      """
      roles:
        support: { reviewer: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
        - { certIdentity: sam@example.com, displayName: Sam, roles: [support] }
      zones:
        a: { name: A, launch: { roles: { rules: { support: allow } } } }
      tools:
        - id: t
          zone: a
          runAs: ops
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders] } }
          launch: { roles: { rules: { support: deny } } }
        - id: t-billing
          zone: a
          variantOf: t
          limits: { service: [billing] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: other, zone: a, runAs: ops, executable: /bin/true }
      """;

  private static Snapshot with(
      Snapshot s, Map<String, Snapshot.StoredTool> tools, Map<String, Snapshot.Scope> scopes,
      Map<String, Snapshot.Variant> variants) {
    return new Snapshot(s.users(), s.roles(), scopes, tools, s.latestVersions(), s.launch(), variants);
  }

  /** With the tool's stored definition as {@code definition}. */
  private static Snapshot defined(Snapshot s, String id, String definition) {
    Map<String, Snapshot.StoredTool> tools = new HashMap<>(s.tools());
    Snapshot.StoredTool stored = tools.get(id);
    tools.put(id, new Snapshot.StoredTool(id, stored.scope(), stored.version(), definition));
    return with(s, tools, s.scopes(), s.variants());
  }

  private static Tool copy(Tool t, String executable, List<Tool.Param> params) {
    return new Tool(
        t.id(), t.name(), t.description(), t.backend(), t.host(), t.runAs(), executable, t.args(), t.env(), t.container(),
        params, t.recording(), t.showCommand());
  }

  /** Each way the database may have it, which the import never leaves so. */
  private static Map<String, Snapshot> damaged(Snapshot s) {
    Tool variant = java.util.Objects.requireNonNull(s.tool("t-billing"));
    Tool base = java.util.Objects.requireNonNull(s.tool("t"));
    Map<String, Snapshot> damaged = new java.util.LinkedHashMap<>();
    damaged.put(
        "its limits are gone",
        defined(s, "t-billing",
            Json.write(copy(variant, variant.executable(), variant.params().stream().map(p -> p.limited(null)).toList()))));
    Map<String, Snapshot.Variant> notAVariant = new HashMap<>(s.variants());
    notAVariant.remove("t-billing");
    damaged.put("it has limits, but isn't stored as a variant", with(s, s.tools(), s.scopes(), notAVariant));
    Map<String, Snapshot.Scope> retired = new HashMap<>(s.scopes());
    retired.put("tool:t", retired.get("tool:t").asRetired());
    damaged.put("its base is retired", with(s, s.tools(), retired, s.variants()));
    damaged.put("its base can't be read", defined(s, "t", "{"));
    Map<String, Snapshot.Variant> chained = new HashMap<>(s.variants());
    chained.put("t", new Snapshot.Variant("other"));
    damaged.put("its base is stored as a variant", with(s, s.tools(), s.scopes(), chained));
    damaged.put("it runs something else", defined(s, "t-billing", Json.write(copy(variant, "/bin/sh", variant.params()))));
    damaged.put("its base runs something else", defined(s, "t", Json.write(copy(base, "/bin/sh", base.params()))));
    return damaged;
  }

  /**
   * A damaged variant can't be used, though its rules allow it: not launched or previewed, as the gateway finds what it
   * lets someone use by the same check; not shown as launchable on People, nor counted by an import; and its recordings
   * are seen by nobody but their owners, so repairing it exposes them again. The other tools still can be used.
   */
  @Test
  void aDamagedVariantCantBeUsedAnywhere() {
    Snapshot intact = imported(VARIANT);
    Snapshot.User bob = intact.users().get("bob@example.com");
    String sam = id(intact, "sam@example.com");
    assertTrue(Launchability.usable(intact).containsKey("t-billing"));
    assertEquals(Set.of("other", "t-billing"), EffectiveAccess.launchable(intact, bob, null));
    assertTrue(recordings(intact, "bob@example.com").sees(sam, "t-billing"));
    assertTrue(EffectiveAccess.of(intact, bob.id(), null).orElseThrow().launches().stream()
        .anyMatch(l -> l.tool().id().equals("t-billing") && l.allowed() && l.problems().isEmpty()));
    damaged(intact).forEach((how, d) -> {
      Map<String, ToolAccess> usable = Launchability.usable(d);
      assertFalse(usable.containsKey("t-billing"), how);
      assertTrue(usable.containsKey("other"), how);
      assertEquals(Set.of("other"), EffectiveAccess.launchable(d, bob, null), how);
      EffectiveAccess.Launch shown = EffectiveAccess.of(d, bob.id(), null).orElseThrow().launches().stream()
          .filter(l -> l.tool().id().equals("t-billing")).findFirst().orElseThrow();
      assertFalse(shown.allowed(), how);
      assertFalse(shown.problems().isEmpty(), how);
      assertFalse(recordings(d, "bob@example.com").sees(sam, "t-billing"), how);
      assertTrue(recordings(d, "bob@example.com").sees(sam, "other"), how);
      // Repaired, Bob and Sam see each other's recordings of it again; damaged, nobody sees more
      List<String> repair = Exposure.conditions(d, intact, null);
      assertEquals(1, repair.size(), how + ": " + repair);
      assertTrue(repair.get(0).contains("r.tool_id IN ('t-billing')"), how + ": " + repair);
      assertEquals(List.of(), Exposure.conditions(intact, d, null), how);
    });
  }

  /** Why, as People shows it and the gateway logs it: without the values of its limits. */
  @Test
  void saysWhyAVariantCantBeUsed() {
    Snapshot intact = imported(VARIANT);
    Map<String, String> expected = Map.of(
        "its limits are gone", "it's a variant, but narrows no parameter",
        "it has limits, but isn't stored as a variant", "it has limits, but isn't a variant",
        "its base is retired", "its base t can't be used",
        "its base can't be read", "its base t can't be used",
        "its base is stored as a variant", "its base is a variant itself",
        "it runs something else", "it doesn't run what its base runs",
        "its base runs something else", "it doesn't run what its base runs");
    damaged(intact).forEach((how, d) -> {
      Tool tool = java.util.Objects.requireNonNull(d.tool("t-billing"));
      List<String> problems = Launchability.variantProblems(d, "t-billing", tool);
      assertEquals(List.of(expected.get(how)), problems, how);
      assertFalse(problems.toString().contains("billing]"), how);
    });
    Tool tool = java.util.Objects.requireNonNull(intact.tool("t-billing"));
    assertEquals(List.of(), Launchability.variantProblems(intact, "t-billing", tool));
    assertEquals(List.of(), Launchability.variantProblems(intact, "t", java.util.Objects.requireNonNull(intact.tool("t"))));
  }
}
