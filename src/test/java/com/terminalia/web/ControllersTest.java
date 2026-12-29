package com.terminalia.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.terminalia.api.model.ToolParameterType;
import com.terminalia.db.Json;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class ControllersTest {
  private static final ToolPath PATH = new ToolPath(ToolPath.GENERAL, "General", null, null);

  private static com.terminalia.api.model.Tool shown(
      Tool.Type type, @Nullable String defaultValue, List<String> values, Map<String, Limit> limits) {
    var param =
        new Tool.Param("p", null, null, type, true, true, defaultValue, null, null, null, null, values, false,
            false, false, List.of());
    var tool =
        new Tool(
            "t", "t", null, Tool.Backend.LOCAL, null, "nobody", "/bin/echo", List.of(Tool.Arg.text("{p}")), Map.of(),
            null, List.of(param), Tool.Recording.OFF, false, false);
    return Controllers.tool(new ToolAccess(tool, 1, PATH, true, List.of(limits)));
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
            null, List.of(param), Tool.Recording.OFF, false, false);
    Map<String, Limit> limited = Map.of("p", new Limit(null, null, BigDecimal.valueOf(5)));
    assertEquals(List.of("2"), suggestions(tool, List.of(limited)));
    assertEquals(List.of("2", "9"), suggestions(tool, List.of(limited, Map.of())));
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
            null, List.of(param), Tool.Recording.OFF, false, false);
    var shown = Controllers.tool(new ToolAccess(tool, 1, PATH, true, List.of(Map.of()))).getParameters().get(0);
    assertEquals("9007199254740993", shown.getDefaultValue());
    assertEquals("-9223372036854775808", shown.getMinimum());
    assertEquals("9223372036854775807", shown.getMaximum());
  }

  /** A variant's form is what a role with the same limits saw on its base: the same choices, ranges and omission. */
  @Test
  void showsAVariantAsTheLimitedBaseWasShown() {
    Tool base = com.terminalia.tool.VariantsTest.BASE;
    List<Map<String, Limit>> cases =
        List.of(
            Map.of("force", new Limit(List.of("true"), null, null)),
            Map.of("count", new Limit(null, BigDecimal.valueOf(5), null)),
            Map.of("count", new Limit(List.of("10", "20"), null, null)),
            Map.of("ratio", new Limit(null, null, new BigDecimal("1.5"))),
            Map.of("db", new Limit(List.of("reporting", "billing"), null, null)),
            Map.of("note", new Limit(List.of("hello"), null, null)),
            Map.of("level", new Limit(List.of("4"), null, null)),
            Map.of("count", new Limit(null, BigDecimal.valueOf(5), BigDecimal.valueOf(50)),
                "db", new Limit(List.of("reporting"), null, null)));
    for (Map<String, Limit> limits : cases) {
      Tool variant = com.terminalia.tool.Variants.derive(base, base.id(), base.name(), base.description(), limits);
      var before = Controllers.tool(new ToolAccess(base, 1, PATH, true, List.of(limits)));
      var after = Controllers.tool(new ToolAccess(variant, 1, PATH, true, List.of(Map.of())));
      assertEquals(Json.write(before.getParameters()), Json.write(after.getParameters()), limits.toString());
      assertEquals(Json.write(before), Json.write(after), limits.toString());
    }
  }

  private static List<String> suggestions(Tool tool, List<Map<String, Limit>> permissions) {
    return Controllers.tool(new ToolAccess(tool, 1, PATH, true, permissions)).getParameters().get(0).getSuggestions();
  }
}
