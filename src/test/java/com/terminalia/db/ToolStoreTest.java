package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Secrets;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import com.terminalia.web.ApiException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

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

  /** The gateway's statement reads only some of the rules: what they decide is what all of them do. */
  @Test
  void decidesAsAllTheRulesDo() {
    Snapshot snapshot = LaunchFixture.snapshot();
    int allowed = 0;
    for (Snapshot.User user : snapshot.users().values()) {
      List<ToolStore.RuleRow> rows = LaunchFixture.ruleRows(snapshot, user);
      LaunchRules rules = ToolStore.rules(rows);
      for (Map.Entry<String, ToolPath> tool : LaunchFixture.paths(snapshot).entrySet()) {
        boolean expected = LaunchFixture.allowed(snapshot, user, tool.getKey());
        assertEquals(expected,
            rules.decide(tool.getKey(), tool.getValue(), user.id(), ToolStore.roles(rows)).allowed(),
            user.certIdentity() + " on " + tool.getKey());
        allowed += expected ? 1 : 0;
      }
    }
    // Not all one way: eve, who has no role, gets in on her own, and val's viewers deny on b
    Snapshot.User eve = snapshot.users().get("CN=eve");
    Snapshot.User val = snapshot.users().get("CN=val");
    assertTrue(eve.roles().isEmpty());
    assertTrue(LaunchFixture.allowed(snapshot, eve, "t") && LaunchFixture.allowed(snapshot, eve, "mine"));
    assertFalse(LaunchFixture.allowed(snapshot, eve, "open"));
    assertFalse(LaunchFixture.allowed(snapshot, val, "open"));
    assertTrue(LaunchFixture.allowed(snapshot, val, "purge"));
    assertTrue(allowed > 5, "" + allowed);
  }

  /** What can't be understood denies, never what's inherited instead. */
  /** Whatever a browser sends: a variant's limits hold on every launch, as the gateway reads it. */
  @Test
  void aVariantRefusesWhatItsLimitsDont() throws Exception {
    Snapshot snapshot = LaunchFixture.snapshot();
    Tool billing = java.util.Objects.requireNonNull(snapshot.tool("t-billing"));
    ToolAccess access = ToolStore.launchable(billing, 1, snapshot.path("t-billing"), false);
    Secrets secrets = new Secrets(null);
    assertEquals(List.of("billing"), CommandResolver.resolve(access, Map.of("service", "billing"), secrets).args().subList(0, 1));
    ApiException refused =
        assertThrows(ApiException.class, () -> CommandResolver.resolve(access, Map.of("service", "orders"), secrets));
    assertEquals(HttpStatus.FORBIDDEN, refused.status());
    assertThrows(ApiException.class, () -> CommandResolver.preview(access, Map.of("service", "orders")));
    // Its base, for whom the rules allow it, takes both
    Tool t = java.util.Objects.requireNonNull(snapshot.tool("t"));
    CommandResolver.resolve(ToolStore.launchable(t, 1, snapshot.path("t"), false), Map.of("service", "orders"), secrets);
  }

  @Test
  void aRuleThatIsntValidDenies() {
    Snapshot snapshot = LaunchFixture.snapshot();
    Snapshot.User bob = snapshot.users().get("CN=bob");
    ToolPath purge = snapshot.path("purge");
    List<ToolStore.RuleRow> rows = LaunchFixture.ruleRows(snapshot, bob);
    assertTrue(ToolStore.rules(rows).decide("purge", purge, bob.id(), ToolStore.roles(rows)).allowed());
    // His role's Allow on the zone, unreadable
    List<ToolStore.RuleRow> damaged = new java.util.ArrayList<>();
    for (ToolStore.RuleRow row : rows) {
      damaged.add(row.kind().equals("ROLE") && row.scope().equals("zone:a")
          ? new ToolStore.RuleRow("ROLE", row.scope(), row.target(), "MAYBE", null, null) : row);
    }
    assertFalse(ToolStore.rules(damaged).decide("purge", purge, bob.id(), ToolStore.roles(damaged)).allowed());
    // A rule of his own, unreadable, decides before his role's Allow
    damaged = new java.util.ArrayList<>(rows);
    damaged.add(new ToolStore.RuleRow("USER", "tool:purge", bob.id(), "allow ", null, null));
    assertFalse(ToolStore.rules(damaged).decide("purge", purge, bob.id(), ToolStore.roles(damaged)).allowed());
    // So does the zone's for all, for someone with no rule of their own or their roles'
    Snapshot.User sam = snapshot.users().get("CN=sam");
    ToolPath open = snapshot.path("open");
    List<ToolStore.RuleRow> samRows = new java.util.ArrayList<>();
    for (ToolStore.RuleRow row : LaunchFixture.ruleRows(snapshot, sam)) {
      samRows.add(row.kind().equals("SCOPE") && row.scope().equals("zone:b")
          ? new ToolStore.RuleRow("SCOPE", row.scope(), null, "", row.rolesReplace(), row.usersReplace()) : row);
    }
    assertTrue(ToolStore.rules(LaunchFixture.ruleRows(snapshot, sam)).decide("open", open, sam.id(), java.util.Set.of())
        .allowed());
    assertFalse(ToolStore.rules(samRows).decide("open", open, sam.id(), ToolStore.roles(samRows)).allowed());
  }
}
