package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.Access.Launch;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What roles allow, and how the import file says it. */
class AccessTest {
  private static final String FILE =
      """
      roles:
        support:
          access:
            - { zone: a, launch: allow }
            - { zone: a, system: a3, launch: none }
            - { tool: verify, launch: allow, limits: { database: [reporting], count: { max: 5 } } }
        viewer: { viewRecordings: true }
        empty:
      zones:
        a: { systems: { a3: } }
        b: { systems: { a3: } }
      tools:
        - id: verify
          zone: a
          system: a3
          runAs: me
          executable: /bin/echo
          args: ["{database}", "{count}", "{text}", "{password}"]
          params:
            database: { type: enum, values: [reporting, production] }
            count: { type: integer, min: 1, max: 10 }
            text: { type: string }
            password: { type: string, sensitive: true }
        - { id: pod, backend: podman, runAs: me, container: { image: x } }
      """;
  private static final ImportFile PARSED = ImportFile.parse(FILE);
  private static final Tool VERIFY = PARSED.tools().get(0);
  private static final Tool POD = PARSED.tools().get(1);
  private static final ToolPath IN_SYSTEM = new ToolPath("a", "A", "a3", "A3");
  private static final ToolPath IN_ZONE = new ToolPath("a", "A", null, null);
  private static final Map<String, Limit> REPORTING = Map.of("database", new Limit(List.of("reporting"), null, null));

  private static @Nullable Launch launch(String setting) {
    return switch (setting) {
      case "allow" -> Launch.ALLOW;
      case "none" -> Launch.NONE;
      case "limited" -> new Launch(true, REPORTING);
      case "broken" -> new Launch(true, Map.of("gone", new Limit(List.of("x"), null, null)));
      default -> null;
    };
  }

  /** Each role's settings for the zone, the system and the tool. */
  private static Access access(String... roles) {
    Access access = new Access();
    for (int i = 0; i < roles.length; i++) {
      List<String> settings = List.of(roles[i].split(" ", -1));
      List<String> scopes = List.of("zone:a", "system:a/a3", "tool:verify");
      for (int j = 0; j < settings.size(); j++) {
        Launch launch = launch(settings.get(j));
        if (launch != null) {
          access.setLaunch("role" + i, scopes.get(j), launch);
        }
      }
    }
    return access;
  }

  private static String found(Access.Launches launches) {
    return String.join(
        " ", launches.permissions().stream().map(limits -> limits.isEmpty() ? "free" : "limited").toList());
  }

  @ParameterizedTest
  @CsvSource({
    // The nearest setting counts
    "- - -, '', ''",
    "allow - -, free, free",
    "none allow -, free, ''",
    "allow none -, '', free",
    "allow none allow, free, free",
    "allow allow none, '', ''",
    "allow none limited, limited, limited",
    "none none limited, limited, limited",
    // Never what would be inherited instead
    "allow allow broken, '', ''",
    // Limits that aren't a tool's own
    "limited - -, '', ''",
    "allow limited -, '', free",
  })
  void takesTheNearestSetting(String settings, String inSystem, String inZone) {
    assertEquals(inSystem, found(access(settings).launches(VERIFY, IN_SYSTEM)));
    assertEquals(inZone, found(access(settings).launches(VERIFY, IN_ZONE)));
  }

  @Test
  void addsUpRoles() {
    assertEquals("free", found(access("allow none -", "- allow -").launches(VERIFY, IN_SYSTEM)));
    assertEquals("limited free", found(access("- - limited", "allow - none", "allow - -").launches(VERIFY, IN_SYSTEM)));
    var launches = access("- - broken", "- - limited").launches(VERIFY, IN_SYSTEM);
    assertEquals("limited", found(launches));
    assertEquals(1, launches.problems().size());
    assertTrue(launches.problems().get(0).contains("role0"), launches.problems().toString());
  }

  @Test
  void needsAnEntryForTheToolIfThatIsRequired() {
    Tool explicit = ImportFile.parse(FILE.replace("- id: verify", "- id: verify\n    explicitLaunch: true")).tools().get(0);
    assertTrue(explicit.explicitLaunch());
    assertEquals("", found(access("allow allow -", "allow - -").launches(explicit, IN_SYSTEM)));
    assertEquals("free", found(access("none none allow", "allow - -").launches(explicit, IN_SYSTEM)));
    assertEquals("limited", found(access("allow allow limited").launches(explicit, IN_SYSTEM)));
    assertEquals("", found(access("allow allow broken").launches(explicit, IN_SYSTEM)));

    // Always for Podman, whatever is stored
    assertTrue(POD.explicitLaunch());
    Tool stored =
        new Tool(
            POD.id(), POD.name(), null, POD.backend(), null, POD.runAs(), null, POD.args(), POD.env(), POD.container(),
            POD.params(), POD.recording(), false, false);
    Access access = access("allow allow allow");
    assertEquals("", found(access.launches(stored, IN_SYSTEM)));
    access.setLaunch("role0", "tool:pod", Launch.ALLOW);
    assertEquals("free", found(access.launches(stored, IN_SYSTEM)));
  }

  @Test
  void limitsHaveToSuitTheTool() {
    List<Map<String, Limit>> broken =
        List.of(
            Map.of(),
            Map.of("password", new Limit(List.of("open-sesame"), null, null)),
            Map.of("database", new Limit(List.of("reporting", "gone"), null, null)),
            Map.of("database", new Limit(List.of(), null, null)),
            Map.of("database", new Limit(null, null, null)),
            Map.of("text", new Limit(null, null, BigDecimal.TEN)),
            Map.of("count", new Limit(List.of("11"), null, null)),
            Map.of("count", new Limit(null, new BigDecimal(5), BigDecimal.ONE)),
            Map.of("count", new Limit(null, new BigDecimal(11), null)));
    for (Map<String, Limit> limits : broken) {
      Access access = access("allow");
      access.setLaunch("role0", "tool:verify", new Launch(true, limits));
      var launches = access.launches(VERIFY, IN_SYSTEM);
      assertEquals(List.of(), launches.permissions(), limits.toString());
      assertEquals(1, launches.problems().size());
      assertFalse(launches.problems().toString().contains("open-sesame"));
    }
  }

  @Test
  void anEmptyTextCanBeAllowed() {
    String yaml = FILE.replace("database: [reporting]", "text: ['']");
    var limits = ImportFile.parse(yaml).permissions().get(2).launch().limits();
    assertEquals(new Limit(List.of(""), null, null), Objects.requireNonNull(limits).get("text"));
  }

  @Test
  void readsTheAccessOfRoles() {
    assertEquals(
        List.of("support zone:a true", "support system:a/a3 false", "support tool:verify true"),
        PARSED.permissions().stream().map(p -> p.role() + " " + p.scope() + " " + p.launch().allowed()).toList());
    assertNull(PARSED.permissions().get(0).launch().limits());
    assertEquals(
        Map.of("database", new Limit(List.of("reporting"), null, null), "count", new Limit(null, null, new BigDecimal(5))),
        PARSED.permissions().get(2).launch().limits());
    assertFalse(VERIFY.explicitLaunch());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "{ zone: a, launch: allow } | { zone: c, launch: allow } | no such zone",
        "{ zone: a, launch: allow } | { tool: other, launch: allow } | no such tool",
        "system: a3, launch | system: a4, launch | no such system",
        "{ zone: a, launch: allow } | { system: a3, launch: allow } | must name a tool, or a zone",
        "{ zone: a, launch: allow } | { launch: allow } | must name a tool, or a zone",
        "{ zone: a, launch: allow } | { zone: a, tool: pod, launch: allow } | must name a tool, or a zone",
        "{ zone: a, launch: allow } | { tool: pod, system: a3, launch: allow } | must name a tool, or a zone",
        "{ zone: a, launch: allow } | { zone: a } | launch must be allow or none",
        "{ zone: a, launch: allow } | { zone: a, launch: } | launch must be allow or none",
        "{ zone: a, launch: allow } | { zone: a, launch: maybe } | launch must be allow or none",
        // A key without a value isn't as if it weren't there
        "{ zone: a, launch: allow } | { zone: a, system: null, launch: allow } | system in access has no value",
        "{ zone: a, launch: allow } | { zone: a, system: , launch: allow } | system in access has no value",
        "{ zone: a, launch: allow } | { zone: a, system: '', launch: allow } | system in access has no value",
        "{ zone: a, launch: allow } | { zone: a, system: [], launch: allow } | system in access has no value",
        "{ zone: a, launch: allow } | { zone: a, tool: null, launch: allow } | tool in access has no value",
        "{ tool: verify, launch | { zone: null, tool: verify, launch | zone in access has no value",
        "zone: a\\n    system: a3 | zone: a\\n    system: | system has no value",
        "zone: a\\n    system: a3 | zone:\\n    system: a3 | zone has no value",
        "system: a3\\n    runAs | system: a3\\n    explicitLaunch:\\n    runAs | explicitLaunch must be true or false",
        "system: a3\\n    runAs | system: a3\\n    explicitLaunch: 'true'\\n    runAs | explicitLaunch must be true or false",
        "database: [reporting] | text: [null] | one of the values is empty",
        "database: [reporting] | text: [[]] | one of the values is empty",
        "database: [reporting] | text: [{}] | one of the values is empty",
        "count: { max: 5 } | count: [1, null] | one of the values is empty",
        "{ zone: a, launch: allow } |  | is empty",
        "{ zone: a, launch: allow } | { zone: a, system: a3, launch: allow } | is defined twice",
        "{ zone: a, launch: allow } | { zone: a, launch: allow, limits: { count: [1] } } | only for a tool",
        "launch: allow, limits: | launch: none, limits: | only for a tool, with launch: allow",
        "{ database: [reporting], count: { max: 5 } } | {} | limits must have parameters",
        "{ database: [reporting], count: { max: 5 } } | | limits must have parameters",
        "{ database: [reporting], count: { max: 5 } } | [reporting] | limits must have parameters",
        "database: [reporting] | database: | must be a list of values",
        "database: [reporting] | database: [] | it has no values",
        "database: [reporting] | database: [gone] | must be one of",
        "database: [reporting] | gone: [reporting] | no such parameter",
        "database: [reporting] | password: [open-sesame] | sensitive parameter",
        "count: { max: 5 } | count: { min: 11 } | none of the tool's values",
        "- { id: pod, | - { id: pod, explicitLaunch: false, | always on for podman",
      })
  void refusesAccessThatDoesntFit(String from, @Nullable String to, String expected) {
    String changed = FILE.replace(from.replace("\\n", "\n"), to == null ? "" : to.replace("\\n", "\n"));
    assertFalse(changed.equals(FILE));
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
    // The list of permissions it replaces, and rights that don't exist yet, aren't ignored
    for (String unknown : Arrays.asList("permissions: []\n" + FILE, FILE.replace("a, launch", "a, ownRecordings: none, launch"))) {
      assertThrows(RuntimeException.class, () -> ImportFile.parse(unknown));
    }
  }
}
