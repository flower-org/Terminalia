package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.Access.Launch;
import com.terminalia.tool.Access.Level;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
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
        viewer: { access: [{ zone: a, othersRecordings: replay }, { tool: verify, ownRecordings: download, othersRecordings: none }] }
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
    var limits = launch(ImportFile.parse(yaml).permissions().get(2)).limits();
    assertEquals(new Limit(List.of(""), null, null), Objects.requireNonNull(limits).get("text"));
  }

  private static Launch launch(ImportFile.Permission permission) {
    return Objects.requireNonNull(permission.launch());
  }

  @Test
  void readsRightsToRecordings() {
    List<ImportFile.Permission> viewer =
        PARSED.permissions().stream().filter(p -> p.role().equals("viewer")).toList();
    assertEquals(
        List.of(
            new ImportFile.Permission("viewer", "zone:a", null, null, Level.REPLAY),
            new ImportFile.Permission("viewer", "tool:verify", null, Level.DOWNLOAD, Level.NONE)),
        viewer);
    assertTrue(PARSED.zones().stream().allMatch(ImportFile.Zone::ownReplay));
    // The settings for everyone's recordings that these replace
    for (String gone : List.of("viewRecordings: true", "downloadRecordings: true")) {
      assertThrows(RuntimeException.class, () -> ImportFile.parse(FILE.replace("viewer: {", "viewer: { " + gone + ",")));
    }
  }

  /** The levels are those of the zone, the system and the tool, for each role: "-" is inherited. */
  @ParameterizedTest
  @CsvSource({
    "- - -, , NONE",
    "REPLAY - -, , REPLAY",
    "- DOWNLOAD -, , DOWNLOAD",
    "- - REPLAY, , REPLAY",
    "DOWNLOAD REPLAY -, , REPLAY",
    "REPLAY NONE -, , NONE",
    "REPLAY NONE DOWNLOAD, , DOWNLOAD",
    "DOWNLOAD - NONE, , NONE",
    "DOWNLOAD - NONE, REPLAY - -, REPLAY",
    "REPLAY - -, NONE NONE NONE, REPLAY",
    "REPLAY - -, - DOWNLOAD -, DOWNLOAD",
    "- - NONE, - - -, NONE",
  })
  void theNearestLevelOfEachRoleCounts(String first, @Nullable String second, Level expected) {
    for (boolean own : List.of(true, false)) {
      Access access = new Access();
      List<String> scopes = List.of("zone:a", "system:a/a3", "tool:verify");
      int role = 0;
      for (String settings : second == null ? List.of(first) : List.of(first, second)) {
        for (int i = 0; i < scopes.size(); i++) {
          String setting = settings.split(" ", -1)[i];
          Level level = setting.equals("-") ? null : Level.valueOf(setting);
          // The other one is always the opposite, and mustn't matter
          Level other = level == Level.NONE ? Level.DOWNLOAD : Level.NONE;
          access.setRecordings("role" + role, scopes.get(i), own ? level : other, own ? other : level);
        }
        role++;
      }
      assertEquals(expected, access.recordings(own, "verify", "system:a/a3"));
      assertEquals(Level.NONE, access.recordings(own, "other", "zone:b"));
    }
  }

  /** The list's conditions must show exactly the recordings that can be opened one by one. */
  @Test
  void theConditionsForListsAgreeWithEachRecording() {
    List<String> tools = List.of("t1", "t2", "t3", "t4");
    // One zone's id starts with the other's, and both have a system of the same name
    List<String> places = List.of("zone:a", "system:a/s", "system:a/s2", "zone:ab", "system:ab/s", "zone:c");
    List<String> scopes = new ArrayList<>(places);
    tools.forEach(tool -> scopes.add(ToolPath.toolId(tool)));
    int shown = 0;
    int hidden = 0;
    for (int seed = 0; seed < 20_000; seed++) {
      int current = seed;
      Random random = new Random(seed);
      Access access = new Access();
      places.forEach(access::addPlace);
      for (String zone : List.of("zone:a", "zone:ab", "zone:c")) {
        if (random.nextInt(3) == 0) {
          access.setOwnReplay(zone);
        }
      }
      int roles = random.nextInt(4);
      int rare = 1 + random.nextInt(4);
      for (int role = 0; role < roles; role++) {
        for (String scope : scopes) {
          if (random.nextInt(rare) == 0) {
            access.setRecordings("role" + role, scope, level(random), level(random));
          }
        }
      }
      for (boolean own : List.of(true, false)) {
        Access.Visible visible = access.visible(own);
        for (String tool : tools) {
          for (String place : places) {
            boolean listed =
                visible.tools().contains(tool)
                    || visible.places().entrySet().stream()
                        .anyMatch(e -> e.getValue().contains(place) && !e.getKey().contains(tool));
            assertEquals(
                access.recordings(own, tool, place) != Level.NONE, listed,
                () -> "seed " + current + ", own " + own + ", " + tool + " in " + place + ": " + visible);
            if (listed) {
              shown++;
            } else {
              hidden++;
            }
          }
        }
      }
    }
    assertTrue(shown > 100_000 && hidden > 100_000, shown + " shown, " + hidden + " hidden");
  }

  private static @Nullable Level level(Random random) {
    return Arrays.asList(null, Level.NONE, Level.REPLAY, Level.DOWNLOAD).get(random.nextInt(4));
  }

  @Test
  void aZoneCanLetAllReplayTheirOwn() {
    Access access = new Access();
    access.setOwnReplay("zone:a");
    access.setRecordings("role", "tool:verify", Level.NONE, null);
    for (String parent : List.of("zone:a", "system:a/a3")) {
      assertEquals(Level.REPLAY, access.recordings(true, "verify", parent));
      assertEquals(Level.NONE, access.recordings(false, "verify", parent));
    }
    assertEquals(Level.NONE, access.recordings(true, "verify", "zone:b"));
    assertEquals(Level.NONE, access.recordings(true, "verify", "system:ab/a3"));
    assertEquals(Level.NONE, access.recordings(true, "verify", "tool:verify"));
    access.setRecordings("other", "zone:a", Level.DOWNLOAD, null);
    assertEquals(Level.DOWNLOAD, access.recordings(true, "verify", "system:a/a3"));
  }

  @Test
  void readsTheAccessOfRoles() {
    assertEquals(
        List.of("support zone:a true", "support system:a/a3 false", "support tool:verify true"),
        PARSED.permissions().stream()
            .filter(p -> p.launch() != null)
            .map(p -> p.role() + " " + p.scope() + " " + launch(p).allowed())
            .toList());
    assertNull(launch(PARSED.permissions().get(0)).limits());
    assertEquals(
        Map.of("database", new Limit(List.of("reporting"), null, null), "count", new Limit(null, null, new BigDecimal(5))),
        launch(PARSED.permissions().get(2)).limits());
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
        "{ zone: a, launch: allow } | { zone: a } | launch, ownRecordings or othersRecordings is missing",
        "{ zone: a, launch: allow } | { zone: a, launch: } | launch has no value",
        "{ zone: a, launch: allow } | { zone: a, launch: maybe } | launch must be allow or none",
        "{ zone: a, launch: allow } | { zone: a, ownRecordings: allow } | ownRecordings must be none, replay or download",
        "{ zone: a, launch: allow } | { zone: a, othersRecordings: Replay } | othersRecordings must be none, replay",
        "{ zone: a, launch: allow } | { zone: a, othersRecordings: } | othersRecordings has no value",
        "launch: allow, limits: | othersRecordings: replay, limits: | only for a tool, with launch: allow",
        // A key without a value isn't as if it weren't there
        "{ zone: a, launch: allow } | { zone: a, system: null, launch: allow } | system has no value",
        "{ zone: a, launch: allow } | { zone: a, system: , launch: allow } | system has no value",
        "{ zone: a, launch: allow } | { zone: a, system: '', launch: allow } | no such system",
        "{ zone: a, launch: allow } | { zone: a, tool: null, launch: allow } | tool has no value",
        "{ tool: verify, launch | { zone: null, tool: verify, launch | zone has no value",
        "zone: a\\n    system: a3 | zone: a\\n    system: | system has no value",
        "zone: a\\n    system: a3 | zone:\\n    system: a3 | zone has no value",
        "system: a3\\n    runAs | system: a3\\n    explicitLaunch:\\n    runAs | explicitLaunch has no value",
        "database: [reporting] | text: [null] | text[0] has no value",
        "database: [reporting] | text: [[]] | must be a list of plain values",
        "database: [reporting] | text: [{}] | must be a list of plain values",
        "count: { max: 5 } | count: [1, null] | count[1] has no value",
        "{ zone: a, launch: allow } |  | access[0] has no value",
        "{ zone: a, launch: allow } | { zone: a, system: a3, launch: allow } | is defined twice",
        "{ zone: a, launch: allow } | { zone: a, launch: allow, limits: { count: [1] } } | only for a tool",
        "launch: allow, limits: | launch: none, limits: | only for a tool, with launch: allow",
        "{ database: [reporting], count: { max: 5 } } | {} | limits must have parameters",
        "{ database: [reporting], count: { max: 5 } } | | limits has no value",
        "database: [reporting] | database: | database has no value",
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
    for (String unknown : Arrays.asList("permissions: []\n" + FILE, FILE.replace("a, launch", "a, deleteRecordings: none, launch"))) {
      assertThrows(RuntimeException.class, () -> ImportFile.parse(unknown));
    }
  }
}
