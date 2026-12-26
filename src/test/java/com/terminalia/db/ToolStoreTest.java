package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What's stored about roles and tools, which may have been changed without the import. */
class ToolStoreTest {
  @Test
  void readsLimitsAsTheyWereWritten() {
    Map<String, Limit> limits =
        Map.of(
            "count", new Limit(null, BigDecimal.ONE, null),
            "ratio", new Limit(null, new BigDecimal("0.000001"), new BigDecimal("123456789.012345")),
            "text", new Limit(List.of("", "5", "é\"\\"), null, null));
    assertEquals(limits, ToolStore.limits(Json.write(limits)));
  }

  /** Read leniently, some of these would allow more than they seem to. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"count\":{\"min\":1,\"mx\":2}}",
        "{\"count\":{\"max\":5,\"max\":10}}",
        "{\"count\":{\"max\":5},\"count\":{\"max\":10}}",
        "{\"count\":{\"min\":1,\"max\":\"\"}}",
        "{\"count\":{\"min\":1,\"max\":\"2\"}}",
        "{\"count\":{\"max\":5}} {}",
        "{\"count\":{\"max\":5}",
        "{\"count\":null}",
        "{\"text\":{\"values\":[null]}}",
        "{\"text\":{\"values\":\"a\"}}",
        "[]",
        "\"\"",
        "null",
        "",
      })
  void refusesLimitsThatAreMalformed(String json) {
    assertThrows(RuntimeException.class, () -> ToolStore.limits(json));
  }

  private static final Tool TOOL =
      ImportFile.parse(
              """
              tools:
                - id: t
                  runAs: me
                  executable: /bin/echo
                  args: ["{count}", "{service}"]
                  params:
                    count: { type: integer, min: 1, max: 9, default: 5, suggestions: [7] }
                    service: { type: enum, values: [billing] }
              """)
          .tools()
          .get(0);

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "\"type\":\"INTEGER\" | \"type\":null",
        "\"type\":\"INTEGER\", | ``",
        "\"name\":\"count\" | \"name\":null",
        "\"values\":[\"billing\"] | \"values\":null",
        "\"values\":[\"billing\"] | \"values\":[null]",
        "\"defaultValue\":\"5\" | \"defaultValue\":\"x\"",
        "\"defaultValue\":\"5\" | \"defaultValue\":\"10\"",
        "\"suggestions\":[\"7\"] | \"suggestions\":[\"x\"]",
        "\"suggestions\":[\"7\"] | \"suggestions\":[null]",
        "\"params\":[ | \"params\":[null,",
        "\"args\":[ | \"args\":[null,",
        "\"backend\":\"LOCAL\" | \"backend\":null",
        "\"recording\":\"REQUIRED\" | \"recording\":null",
        "\"runAs\":\"me\" | \"runAs\":null",
      })
  void findsWhatsMissingInStoredTools(String from, String to) {
    String stored = Json.write(TOOL);
    assertEquals(List.of(), ToolAccess.problems(ToolStore.tool(stored), false));
    String changed = stored.replace(from, to);
    assertFalse(changed.equals(stored), stored);
    assertEquals(1, ToolAccess.problems(ToolStore.tool(changed), false).size());
  }

  @Test
  void knowsWhichScopesBelongTogether() {
    assertTrue(ToolPath.isIn("zone:a", "zone:a"));
    assertTrue(ToolPath.isIn("system:a/x", "zone:a"));
    assertFalse(ToolPath.isIn("system:ab/x", "zone:a"));
    assertFalse(ToolPath.isIn("zone:b", "zone:a"));
    assertFalse(ToolPath.isIn("tool:a", "tool:a"));
    assertFalse(ToolPath.isIn("tool:x", "zone:a"));
  }
}
