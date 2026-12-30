package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.Tool.Arg;
import com.terminalia.tool.Tool.Param;
import com.terminalia.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A variant accepts exactly the launches of its base whose values fit its limits, and runs exactly the same command for
 * them: compared through typed values as the API gets them, with left out and null values, defaults, and the
 * arguments, environment and preview that come of them.
 */
public class VariantsTest {
  private static final ToolPath PATH = new ToolPath(ToolPath.GENERAL, "General", null, null);

  private static Param param(
      String name, Tool.Type type, boolean required, @Nullable String defaultValue, @Nullable String min,
      @Nullable String max, @Nullable String pattern, List<String> values, boolean optional, boolean startsOmitted) {
    return new Param(
        name, null, null, type, required, false, defaultValue, min == null ? null : new BigDecimal(min),
        max == null ? null : new BigDecimal(max), pattern == null ? null : 20, pattern, values, false, optional,
        startsOmitted, List.of());
  }

  /** A parameter of each kind, as flags, options, joined and plain arguments, and in the environment. */
  public static final Tool BASE =
      new Tool(
          "export", "Export", "Exports a database", Tool.Backend.LOCAL, null, "ops", "/usr/bin/export",
          List.of(
              new Arg(Arg.Kind.FLAG, "--force", "force", false),
              new Arg(Arg.Kind.OPTION, "-n", "count", false),
              new Arg(Arg.Kind.JOINED, "--ratio", "ratio", false),
              new Arg(Arg.Kind.OPTION, "--mode", "mode", false),
              new Arg(Arg.Kind.OPTION, "--note", "note", false),
              new Arg(Arg.Kind.OPTION, "--level", "level", false),
              Arg.text("--into=/backups/{db}"),
              new Arg(Arg.Kind.PARAM, null, "db", false)),
          Map.of("EXPORT_MODE", "plain"),
          null,
          List.of(
              param("force", Tool.Type.BOOLEAN, false, "false", null, null, null, List.of(), false, false),
              param("count", Tool.Type.INTEGER, false, "10", "0", "1000", null, List.of(), false, false),
              param("ratio", Tool.Type.NUMBER, false, "0.5", "0", "10", null, List.of(), false, false),
              param("db", Tool.Type.STRING, true, null, null, null, "[a-z]+", List.of(), false, false),
              param("mode", Tool.Type.ENUM, false, "safe", null, null, null, List.of("fast", "slow", "safe"), false,
                  false),
              param("note", Tool.Type.STRING, false, null, null, null, null, List.of(), true, true),
              param("level", Tool.Type.INTEGER, false, "3", "1", "9", null, List.of(), true, false)),
          Tool.Recording.OFF,
          true);

  private static Limit values(String... values) {
    return new Limit(List.of(values), null, null);
  }

  private static Limit range(@Nullable String min, @Nullable String max) {
    return new Limit(null, min == null ? null : new BigDecimal(min), max == null ? null : new BigDecimal(max));
  }

  /** Each as a variant's limits. */
  private static final List<Map<String, Limit>> LIMITS =
      List.of(
          Map.of("force", values("true")),
          Map.of("force", values("false")),
          Map.of("count", range("5", "50")),
          Map.of("count", range("5", null)),
          Map.of("count", values("10", "20")),
          Map.of("ratio", range(null, "1.5")),
          Map.of("ratio", values("0.5", "1")),
          Map.of("db", values("reporting", "billing")),
          Map.of("mode", values("fast")),
          Map.of("note", values("hello")),
          Map.of("level", values("3")),
          Map.of("level", values("4")),
          Map.of("count", range("5", "50"), "db", values("reporting"), "force", values("false")));

  /** Absent, null, of the right type and in or out of what's allowed, and of the wrong type. */
  private static final Map<String, List<Object>> CANDIDATES =
      Map.of(
          "force", List.of(true, false, "true", 1),
          "count", List.of(5, 10, 20, 50, 51, 4, 2000, 10.5, "10"),
          "ratio", List.of(0.5, 1, 1.5, 1.6, new BigDecimal("1.50"), 11, "1"),
          "db", List.of("reporting", "billing", "other", "Reporting", "x".repeat(21), 3),
          "mode", List.of("fast", "slow", "safe", "turbo"),
          "note", List.of("hello", "other", ""),
          "level", List.of(3, 4, 9, 10));

  /** What came of a launch: what it runs, or how it was refused. */
  private record Outcome(@Nullable Object ran, @Nullable Object preview) {}

  private static Outcome launch(ToolAccess access, Map<String, ?> given) {
    Object ran;
    try {
      CommandResolver.Resolved resolved = CommandResolver.resolve(access, given, new Secrets(null));
      ran = List.of(resolved.args(), resolved.env(), resolved.maskedArgs());
    } catch (ApiException e) {
      ran = List.of(e.status(), e.code(), e.getMessage(), e.fields());
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
    Object preview;
    try {
      preview = CommandResolver.preview(access, given);
    } catch (ApiException e) {
      preview = List.of(e.status(), e.code(), e.getMessage(), e.fields());
    }
    return new Outcome(ran, preview);
  }

  private static final ToolAccess UNLIMITED = new ToolAccess(BASE, 1, PATH, true);

  private static ToolAccess variant(Map<String, Limit> limits) {
    Tool variant = Variants.derive(BASE, "export-support", "Export (support)", null, limits);
    return new ToolAccess(variant, 1, PATH, true);
  }

  /** How a launch is refused that the base accepts, but whose values don't fit the variant's limits. */
  private static final Object DENIED = refusal(ApiException.denied("Your permissions don't allow these parameter values"));

  private static Object refusal(ApiException e) {
    return List.of(e.status(), e.code(), e.getMessage(), e.fields());
  }

  /**
   * What the variant should do: what the base does with the same values, if they fit every limit, and nothing that's
   * limited is left out, as the tool would use its own default then; otherwise it's denied. What the base refuses, the
   * variant refuses the same way.
   */
  private static Outcome expected(Map<String, Limit> limits, Map<String, ?> given) {
    Outcome base = launch(UNLIMITED, given);
    return new Outcome(
        expected(base.ran(), limits, given, false), expected(base.preview(), limits, given, true));
  }

  private static @Nullable Object expected(
      @Nullable Object base, Map<String, Limit> limits, Map<String, ?> given, boolean preview) {
    Map<String, String> values;
    try {
      values = CommandResolver.values(UNLIMITED, given, preview);
    } catch (ApiException e) {
      return base;
    }
    for (Map.Entry<String, Limit> limit : limits.entrySet()) {
      Param param = BASE.params().stream().filter(p -> p.name().equals(limit.getKey())).findFirst().orElseThrow();
      String value = values.get(limit.getKey());
      if (value == null || !limit.getValue().allows(param, value)) {
        return DENIED;
      }
    }
    return base;
  }

  @Test
  void acceptsAndRunsExactlyWhatTheBaseDoesWithinItsLimits() {
    Random random = new Random(48);
    List<String> names = new ArrayList<>(CANDIDATES.keySet());
    names.sort(null);
    int accepted = 0;
    int refused = 0;
    for (Map<String, Limit> limits : LIMITS) {
      ToolAccess after = variant(limits);
      for (int i = 0; i < 1500; i++) {
        Map<String, Object> given = new LinkedHashMap<>();
        for (String name : names) {
          int pick = random.nextInt(CANDIDATES.get(name).size() + 2);
          if (pick == 0) {
            continue;
          }
          // A null is what the form sends for an optional one left out
          given.put(name, pick == 1 ? null : CANDIDATES.get(name).get(pick - 2));
        }
        Outcome expected = expected(limits, given);
        assertEquals(expected, launch(after, given), limits + " with " + given);
        if (expected.ran() instanceof List<?> list && list.get(0) instanceof List) {
          accepted++;
        } else {
          refused++;
        }
      }
    }
    // Both kinds of outcome were compared, often
    assertTrue(accepted > 500 && refused > 1000, accepted + " accepted, " + refused + " refused");
  }

  /** The cases that matter most, each on its own, so that a failure says which. */
  @Test
  void keepsTypesOmissionAndDefaults() {
    Map<String, Object> minimal = new HashMap<>(Map.of("db", "reporting"));
    // A boolean flag stays a flag: only true adds it
    assertRuns(true, Map.of("force", values("true")), with(minimal, "force", true));
    assertRuns(false, Map.of("force", values("true")), minimal);
    // Integer and decimal values and ranges
    assertRuns(true, Map.of("count", range("5", null)), with(minimal, "count", 999));
    assertRuns(false, Map.of("count", range("5", null)), with(minimal, "count", 4));
    assertRuns(true, Map.of("ratio", values("0.5", "1")), with(minimal, "ratio", new BigDecimal("1.0")));
    // A string keeps its own checks
    assertRuns(false, Map.of("db", values("reporting")), Map.of("db", "Reporting"));
    // A limited optional one can't be left out, explicitly or by starting omitted
    assertRuns(false, Map.of("note", values("hello")), minimal);
    assertRuns(false, Map.of("note", values("hello")), with(minimal, "note", null));
    assertRuns(false, Map.of("level", values("3")), with(minimal, "level", null));
    // A default inside the limit counts, one outside it is refused
    assertRuns(true, Map.of("level", values("3")), minimal);
    assertRuns(false, Map.of("level", values("4")), minimal);
  }

  private static Map<String, Object> with(Map<String, Object> given, String name, @Nullable Object value) {
    Map<String, Object> more = new HashMap<>(given);
    more.put(name, value);
    return more;
  }

  /** As {@link #expected}, and run or refused as said. */
  private static void assertRuns(boolean runs, Map<String, Limit> limits, Map<String, ?> given) {
    Outcome outcome = launch(variant(limits), given);
    assertEquals(expected(limits, given), outcome, limits + " with " + given);
    assertEquals(runs, outcome.ran() instanceof List<?> list && list.get(0) instanceof List, limits + " with " + given);
  }

  @Test
  void keepsEverythingTheBaseRuns() {
    Tool variant = Variants.derive(BASE, "export-support", "Export (support)", "Only reporting", Map.of("db", values("reporting")));
    assertEquals("export-support", variant.id());
    assertEquals("Export (support)", variant.name());
    assertEquals("Only reporting", variant.description());
    assertTrue(Variants.runsAs(variant, BASE));
    assertEquals(values("reporting"), variant.params().get(3).limit());
    // Type, default and everything else of the parameter as they were
    assertEquals(BASE.params().get(3), variant.params().get(3).limited(null));
    assertEquals(Map.of("db", values("reporting")), CommandResolver.limits(variant));
    assertEquals(Map.of(), CommandResolver.limits(BASE));
  }

  /** What the comparison of what runs must notice, and what it may ignore. */
  @Test
  void runsAsComparesAllThatRuns() {
    Tool variant = Variants.derive(BASE, "v", "V", null, Map.of("db", values("reporting")));
    Tool renamed = new Tool("other", "Other", "Else", BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(),
        BASE.args(), BASE.env(), BASE.container(), BASE.params(), BASE.recording(), BASE.showCommand());
    assertTrue(Variants.runsAs(variant, renamed));
    List<Tool> different =
        List.of(
            new Tool("v", "V", null, BASE.backend(), BASE.host(), "root2", BASE.executable(), BASE.args(), BASE.env(),
                BASE.container(), variant.params(), BASE.recording(), BASE.showCommand()),
            new Tool("v", "V", null, BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(),
                BASE.args().subList(1, BASE.args().size()), BASE.env(), BASE.container(), variant.params(),
                BASE.recording(), BASE.showCommand()),
            new Tool("v", "V", null, BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(), BASE.args(),
                Map.of("EXPORT_MODE", "all"), BASE.container(), variant.params(), BASE.recording(), BASE.showCommand()),
            new Tool("v", "V", null, BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(), BASE.args(),
                BASE.env(), BASE.container(), variant.params(), Tool.Recording.REQUIRED, BASE.showCommand()),
            new Tool("v", "V", null, BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(), BASE.args(),
                BASE.env(), BASE.container(), variant.params().subList(0, 6), BASE.recording(), BASE.showCommand()));
    for (Tool tool : different) {
      assertFalse(Variants.runsAs(tool, BASE), tool.toString());
    }
  }

  @Test
  void refusesLimitsThatDontSuitTheBase() {
    assertEquals(List.of("it narrows no parameter"), Variants.problems(BASE, Map.of()));
    assertEquals(List.of("size: its base has no such parameter"), Variants.problems(BASE, Map.of("size", values("1"))));
    assertEquals(
        List.of("db: a range is only for a number"), Variants.problems(BASE, Map.of("db", range("1", "2"))));
    assertEquals(1, Variants.problems(BASE, Map.of("mode", values("turbo"))).size());
    Tool variant = Variants.derive(BASE, "v", "V", null, Map.of("db", values("reporting")));
    assertEquals(List.of("its base is a variant itself"), Variants.problems(variant, Map.of("mode", values("fast"))));
    assertThrows(IllegalArgumentException.class, () -> Variants.derive(BASE, "v", "V", null, Map.of()));
  }

  /** Stored as the import never writes it: nobody may use it, and what it says quotes none of the limit's values. */
  @Test
  void aStoredLimitThatDoesntSuitItsParameterMakesItUnusable() {
    Param token =
        new Param(
            "token", null, null, Tool.Type.STRING, true, true, null, null, null, null, null, List.of(), false, false,
            false, List.of());
    Map<String, Limit> limits =
        Map.of(
            "mode", values("turbo-secret"),
            "db", range("1", "2"),
            "count", range("50", "5"),
            "token", values("hunter2-secret"));
    for (Map.Entry<String, Limit> limit : limits.entrySet()) {
      List<Param> params = new ArrayList<>(BASE.params());
      params.add(token);
      params.replaceAll(p -> p.name().equals(limit.getKey()) ? p.limited(limit.getValue()) : p);
      Tool stored =
          new Tool("v", "V", null, BASE.backend(), BASE.host(), BASE.runAs(), BASE.executable(), BASE.args(),
              BASE.env(), BASE.container(), params, BASE.recording(), BASE.showCommand());
      List<String> problems = ToolAccess.problems(stored, true);
      assertEquals(List.of("parameter " + limit.getKey() + ": its limit doesn't suit it"), problems, limit.getKey());
      assertFalse(problems.toString().contains("secret"), problems.toString());
    }
    // One that suits it is fine
    Tool suits = Variants.derive(BASE, "v", "V", null, Map.of("count", range("5", "50")));
    assertEquals(List.of(), ToolAccess.problems(suits, true));
  }

  /** Stored and read back as any definition is, with the limits; one without them reads as before. */
  @Test
  void isStoredWithItsLimits() {
    Tool variant = Variants.derive(BASE, "v", "V", null, Map.of("count", range("5", "50")));
    String stored = com.terminalia.db.Json.write(variant);
    assertEquals(variant, com.terminalia.db.ToolStore.tool(stored));
    assertEquals(BASE, com.terminalia.db.ToolStore.tool(com.terminalia.db.Json.write(BASE)));
  }
}
