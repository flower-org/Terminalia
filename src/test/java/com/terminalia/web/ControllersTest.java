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

  private static List<String> suggestions(Tool tool, List<Map<String, Limit>> permissions) {
    return Controllers.tool(new ToolAccess(tool, 1, PATH, true, permissions)).getParameters().get(0).getSuggestions();
  }
}
