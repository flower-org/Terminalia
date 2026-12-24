package com.terminalia.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.terminalia.api.model.ToolParameterType;
import com.terminalia.db.Json;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class ControllersTest {
  private static com.terminalia.api.model.Tool shown(
      Tool.Type type, @Nullable String defaultValue, List<String> values, Map<String, Limit> limits) {
    var param =
        new Tool.Param("p", null, null, type, true, true, defaultValue, null, null, null, null, values, false);
    var tool =
        new Tool(
            "t", "t", null, Tool.Backend.LOCAL, null, "nobody", "/bin/echo", List.of("{p}"), Map.of(), null,
            List.of(param), Tool.Recording.OFF);
    return Controllers.tool(new ToolAccess(tool, 1, List.of(limits)));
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
}
