package com.terminalia.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.EffectiveAccess;
import com.terminalia.db.EffectiveAccess.Kind;
import com.terminalia.db.Json;
import com.terminalia.db.People;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What's sent for the People page. */
class AdminControllersTest {
  private static final EffectiveAccess.Scope TOOL = new EffectiveAccess.Scope(Kind.TOOL, "t", "a", null, "T", false);

  /** Whatever a hidden limit carries, none of it is sent. */
  @Test
  void neverSendsWhatsHidden() {
    var person =
        new EffectiveAccess.Person("id", "bob@example.com", "Bob", true, List.of("support"), true, false, List.of(), List.of());
    var limits =
        List.of(
            new EffectiveAccess.ShownLimit("token", true, List.of("dummy-hidden"), BigDecimal.ONE, BigDecimal.TEN),
            new EffectiveAccess.ShownLimit("depth", false, null, null, new BigDecimal("2.50")));
    // A variant, whose stored definition limits a sensitive parameter, which the import refuses
    var launch =
        new EffectiveAccess.Launch(
            TOOL, new ToolPath("a", "A", null, null), true, LaunchRules.Tier.ROLE, List.of(),
            List.of(
                new EffectiveAccess.LaunchSource(
                    LaunchRules.Tier.ROLE, "support", LaunchRules.Decision.ALLOW, TOOL, false)),
            new EffectiveAccess.Variant(new EffectiveAccess.Scope(Kind.TOOL, "base", "a", null, "Base", false), limits));
    String sent =
        Json.write(
            AdminControllers.access(
                new People.Details(
                    new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592"),
                    new EffectiveAccess.Details(person, List.of(launch), List.of()),
                    null)));
    assertFalse(sent.contains("dummy-hidden"), sent);
    // Neither has values: an empty list would say that none is allowed
    assertFalse(sent.contains("\"values\""), sent);
    assertTrue(sent.contains("\"hidden\":true") && sent.contains("\"max\":\"2.50\""), sent);
    assertTrue(sent.contains("\"revision\":\"13-87ec6580-4a48-4430-a8dc-7b697df2f592\""), sent);
    // A hidden limit has no range either
    assertFalse(sent.contains("\"min\":\"1\"") || sent.contains("\"max\":\"10\""), sent);
  }
}
