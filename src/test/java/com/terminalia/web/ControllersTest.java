package com.terminalia.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.terminalia.api.model.ToolParameterType;
import com.terminalia.db.Json;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ControllersTest {
  private static final ToolPath PATH = new ToolPath(ToolPath.GENERAL, "General", null, null);

  private static com.terminalia.api.model.Tool shown(
      Tool.Type type, @Nullable String defaultValue, List<String> values, Map<String, Limit> limits) {
    var param =
        new Tool.Param("p", null, null, type, true, true, defaultValue, null, null, null, null, values, false,
            false, false, List.of()).limited(limits.get("p"));
    var tool =
        new Tool(
            "t", "t", null, Tool.Backend.LOCAL, null, "nobody", "/bin/echo", List.of(Tool.Arg.text("{p}")), Map.of(),
            null, List.of(param), Tool.Recording.OFF, false);
    return Controllers.tool(new ToolAccess(tool, 1, PATH, true));
  }

  @Test
  void neverShowsSensitiveValues() {
    for (var tool :
        List.of(
            shown(Tool.Type.STRING, "dummy-value", List.of(), Map.of()),
            shown(Tool.Type.ENUM, null, List.of("dummy-value"), Map.of()),
            shown(Tool.Type.STRING, null, List.of(), Map.of("p", new Limit(List.of("dummy-value"), null, null))))) {
      assertFalse(Json.write(tool).contains("dummy-value"), Json.write(tool));
      assertEquals(ToolParameterType.STRING, tool.getParameters().get(0).getType());
      assertEquals(8, tool.getParameters().get(0).getMinLength());
    }
  }

  @Test
  void suggestsOnlyWhatTheUserMayChoose() {
    var param =
        new Tool.Param(
            "p", null, null, Tool.Type.INTEGER, true, false, null, BigDecimal.ONE, BigDecimal.TEN, null, null, List.of(),
            false, false, false, List.of("2", "9"));
    var tool =
        new Tool(
            "t", "t", null, Tool.Backend.LOCAL, null, "nobody", "/bin/echo", List.of(Tool.Arg.text("{p}")), Map.of(),
            null, List.of(param), Tool.Recording.OFF, false);
    Tool variant = Variants.derive(tool, "t-low", "Low", null, Map.of("p", new Limit(null, null, BigDecimal.valueOf(5))));
    assertEquals(List.of("2"), suggestions(variant));
    assertEquals(List.of("2", "9"), suggestions(tool));
  }

  /** A browser would round them as JSON numbers. */
  @Test
  void showsLargeNumbersExactly() {
    var param =
        new Tool.Param(
            "p", null, null, Tool.Type.INTEGER, false, false, "9007199254740993", BigDecimal.valueOf(Long.MIN_VALUE),
            BigDecimal.valueOf(Long.MAX_VALUE), null, null, List.of(), false, false, false, List.of());
    var tool =
        new Tool(
            "t", "t", null, Tool.Backend.LOCAL, null, "nobody", "/bin/echo", List.of(Tool.Arg.text("{p}")), Map.of(),
            null, List.of(param), Tool.Recording.OFF, false);
    var shown = Controllers.tool(new ToolAccess(tool, 1, PATH, true)).getParameters().get(0);
    assertEquals("9007199254740993", shown.getDefaultValue());
    assertEquals("-9223372036854775808", shown.getMinimum());
    assertEquals("9223372036854775807", shown.getMaximum());
  }

  /**
   * A variant's form offers only what its limits allow: the choices and ranges, and what's limited can't be left out.
   * As type, required, optional, included, minimum, maximum and allowed values.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "force|values|true||BOOLEAN false false false null null [true]",
        "count|range|5||INTEGER false false false 5 1000 null",
        "count|values|10,20||INTEGER false false false 10 20 null",
        "ratio|range||1.5|NUMBER false false false 0 1.5 null",
        "db|values|reporting,billing||ENUM true false false null null [reporting, billing]",
        "note|values|hello||ENUM true false false null null [hello]",
        "level|values|4||INTEGER true false false 4 4 null",
      })
  void showsOnlyWhatAVariantAllows(
      String name, String kind, @Nullable String from, @Nullable String to, String expected) {
    Tool base = com.terminalia.tool.VariantsTest.BASE;
    Limit limit =
        kind.equals("values")
            ? new Limit(List.of(Objects.requireNonNull(from).split(",")), null, null)
            : new Limit(null, from == null ? null : new BigDecimal(from), to == null ? null : new BigDecimal(to));
    Tool variant = Variants.derive(base, "export-limited", "Export (limited)", null, Map.of(name, limit));
    assertEquals(expected, summary(variant, name));
    // The others are as the base has them
    for (Tool.Param param : base.params()) {
      if (!param.name().equals(name)) {
        assertEquals(summary(base, param.name()), summary(variant, param.name()), param.name());
      }
    }
  }

  /** The base, unlimited: optional ones can be left out, and all values are offered. */
  @Test
  void showsAllOfAToolWithoutLimits() {
    Tool base = com.terminalia.tool.VariantsTest.BASE;
    assertEquals("INTEGER false true true 1 9 null", summary(base, "level"));
    assertEquals("STRING false true false null null null", summary(base, "note"));
    assertEquals("INTEGER false false false 0 1000 null", summary(base, "count"));
  }

  private static String summary(Tool tool, String name) {
    var shown =
        Controllers.tool(new ToolAccess(tool, 1, PATH, true)).getParameters().stream()
            .filter(p -> p.getName().equals(name))
            .findFirst()
            .orElseThrow();
    return String.join(
        " ", shown.getType().name(), String.valueOf(shown.getRequired()), String.valueOf(shown.getOptional()),
        String.valueOf(shown.getIncluded()), String.valueOf(shown.getMinimum()), String.valueOf(shown.getMaximum()),
        String.valueOf(shown.getAllowedValues()));
  }

  private static List<String> suggestions(Tool tool) {
    return Controllers.tool(new ToolAccess(tool, 1, PATH, true)).getParameters().get(0).getSuggestions();
  }
}
