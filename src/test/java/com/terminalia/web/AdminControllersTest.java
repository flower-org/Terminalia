package com.terminalia.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.api.model.AdminPreview;
import com.terminalia.api.model.AllAllowTool;
import com.terminalia.api.model.Impact;
import com.terminalia.api.model.LaunchTier;
import com.terminalia.api.model.RuleEntryChange;
import com.terminalia.api.model.RulePerson;
import com.terminalia.api.model.RuleTierChange;
import com.terminalia.api.model.RulesChange;
import com.terminalia.api.model.RulesNotice;
import com.terminalia.api.model.Scope;
import com.terminalia.api.model.ScopeRules;
import com.terminalia.db.AdminWriter;
import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.EffectiveAccess;
import com.terminalia.db.EffectiveAccess.Kind;
import com.terminalia.db.Json;
import com.terminalia.db.People;
import com.terminalia.db.RuleEdit;
import com.terminalia.db.RuleView;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What's sent for the People page. */
class AdminControllersTest {
  private static final EffectiveAccess.Scope TOOL = new EffectiveAccess.Scope(Kind.TOOL, "t", "a", null, "T", false);

  /** Whatever a hidden limit carries, none of it is sent: of a variant they may launch, or one denied by default. */
  @Test
  void neverSendsWhatsHidden() {
    var person =
        new EffectiveAccess.Person("id", "bob@example.com", "Bob", true, List.of("support"), true, false, List.of(), List.of(), List.of());
    var limits =
        List.of(
            new EffectiveAccess.ShownLimit("token", true, List.of("dummy-hidden"), BigDecimal.ONE, BigDecimal.TEN),
            new EffectiveAccess.ShownLimit("depth", false, null, null, new BigDecimal("2.50")));
    // A variant, whose stored definition limits a sensitive parameter, which the import refuses
    var launch =
        new EffectiveAccess.Launch(
            TOOL, new ToolPath("a", "A", null, null), true, LaunchRules.Tier.ROLE, null, List.of(),
            List.of(
                new EffectiveAccess.LaunchSource(
                    LaunchRules.Tier.ROLE, "support", LaunchRules.Decision.ALLOW, TOOL, false)),
            List.of(
                new EffectiveAccess.LaunchSource(
                    LaunchRules.Tier.ROLE, "viewers", LaunchRules.Decision.DENY, TOOL, false)),
            new EffectiveAccess.Variant(new EffectiveAccess.Scope(Kind.TOOL, "base", "a", null, "Base", false), limits));
    var other = new EffectiveAccess.Scope(Kind.TOOL, "u", "a", null, "U", false);
    var denied =
        new EffectiveAccess.Launch(
            other, new ToolPath("a", "A", null, null), false, null, EffectiveAccess.Denial.DEFAULT, List.of(), List.of(),
            List.of(),
            new EffectiveAccess.Variant(
                new EffectiveAccess.Scope(Kind.TOOL, "base", "a", null, "Base", false),
                List.of(new EffectiveAccess.ShownLimit("token", true, List.of("dummy-denied"), BigDecimal.ONE, null))));
    String sent =
        Json.write(
            AdminControllers.access(
                new People.Details(
                    new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592"),
                    new EffectiveAccess.Details(person, List.of(launch, denied)),
                    null)));
    assertFalse(sent.contains("dummy-hidden") || sent.contains("dummy-denied"), sent);
    // The Deny that lost is apart from the Allow that decided, and only the denied tool says how it's denied
    assertTrue(sent.contains("\"overridden\":[{\"tier\":\"ROLE\",\"decision\":\"DENY\"")
        && sent.contains("\"role\":\"viewers\"}]"), sent);
    assertTrue(sent.contains("\"denial\":\"DEFAULT\"") && sent.indexOf("\"denial\"") == sent.lastIndexOf("\"denial\""), sent);
    // Neither has values: an empty list would say that none is allowed
    assertFalse(sent.contains("\"values\""), sent);
    assertTrue(sent.contains("\"hidden\":true") && sent.contains("\"max\":\"2.50\""), sent);
    assertTrue(sent.contains("\"revision\":\"13-87ec6580-4a48-4430-a8dc-7b697df2f592\""), sent);
    // A hidden limit has no range either
    assertFalse(sent.contains("\"min\":\"1\"") || sent.contains("\"max\":\"10\""), sent);
  }

  /** The rules of a variant: neither its hidden limit, nor a damaged rule's stored value, is sent. */
  @Test
  void neverSendsWhatsHiddenOfAScopesRules() {
    var limits = List.of(new EffectiveAccess.ShownLimit("token", true, List.of("dummy-rules"), BigDecimal.ONE, null));
    var launch =
        new EffectiveAccess.Launch(
            TOOL, new ToolPath("a", "A", null, null), false, LaunchRules.Tier.ALL, EffectiveAccess.Denial.ALL, List.of(),
            List.of(new EffectiveAccess.LaunchSource(LaunchRules.Tier.ALL, null, LaunchRules.Decision.DENY, TOOL, false)),
            List.of(),
            new EffectiveAccess.Variant(new EffectiveAccess.Scope(Kind.TOOL, "base", "a", null, "Base", false), limits));
    var bob = new RuleView.Person("id", "bob@example.com", "Bob", true);
    var damaged =
        new RuleView.Own(LaunchRules.Tier.ROLE, "support", null, LaunchRules.Decision.DENY, "it isn't valid, so it denies", false);
    var own =
        new RuleView.OwnRules(
            new RuleView.Own(LaunchRules.Tier.ALL, null, null, LaunchRules.Decision.DENY, null, true),
            new RuleView.OwnTier(RuleView.Mode.REPLACE, null, false, List.of(damaged)),
            new RuleView.OwnTier(RuleView.Mode.MERGE, null, false, List.of()));
    var zone = new EffectiveAccess.Scope(Kind.ZONE, "a", "a", null, "A", false);
    var inherited =
        new RuleView.Reaching(LaunchRules.Tier.ROLE, "ops", null, LaunchRules.Decision.DENY, zone, "it isn't valid, so it denies");
    var details =
        new RuleView.Details(
            TOOL, true, own, List.of(inherited),
            List.of(inherited, new RuleView.Reaching(LaunchRules.Tier.ALL, null, null, LaunchRules.Decision.DENY, TOOL, null)),
            List.of(zone), List.of(new RuleView.PersonLaunch(bob, launch)), List.of(), 1);
    String sent = Json.write(scopeRules(details, false));
    assertFalse(sent.contains("dummy-rules"), sent);
    assertFalse(sent.contains("\"values\""), sent);
    // What's wrong, and how the gateway reads it, never what's stored
    assertTrue(sent.contains("\"problem\":\"it isn't valid, so it denies\"") && sent.contains("\"damaged\":true"), sent);
    assertTrue(sent.contains("\"mode\":\"REPLACE\"") && sent.contains("\"ineffective\":true"), sent);
    assertTrue(sent.contains("\"revision\":\"13-87ec6580-4a48-4430-a8dc-7b697df2f592\""), sent);
    // A damaged rule above stays marked where it reaches, and so does the scope that has it
    ScopeRules rules = scopeRules(details, false);
    assertEquals("it isn't valid, so it denies", rules.getInherited().get(0).getProblem());
    assertEquals("it isn't valid, so it denies", rules.getEffective().get(0).getProblem());
    assertNull(rules.getEffective().get(1).getProblem());
    assertEquals(List.of("a"), rules.getDamagedAbove().stream().map(Scope::getId).toList());
  }

  /** When only imports change the configuration, no scope's rules are editable in the browser, retired or not. */
  @Test
  void nothingIsEditableWhenOnlyImportsChangeIt() {
    var none = new RuleView.OwnTier(RuleView.Mode.MERGE, null, false, List.of());
    for (boolean active : List.of(true, false)) {
      var details =
          new RuleView.Details(
              TOOL, active, new RuleView.OwnRules(null, none, none), List.of(), List.of(), List.of(), List.of(), List.of(), 0);
      ScopeRules editable = scopeRules(details, false);
      assertFalse(editable.getReadOnly());
      assertEquals(active, editable.getEditable());
      ScopeRules readOnly = scopeRules(details, true);
      assertTrue(readOnly.getReadOnly());
      assertFalse(readOnly.getEditable());
    }
  }

  /** A rules save as given. What's left out stays missing, so that {@link RuleEdit} refuses it: never read as none. */
  @Test
  void takesARulesSaveAsGiven() {
    var change = new RulesChange("13-87ec6580-4a48-4430-a8dc-7b697df2f592", new RuleTierChange("REPLACE", List.of(
        new RuleEntryChange("support", "ALLOW"), new RuleEntryChange("ops", "maybe"))), new RuleTierChange("MERGE", List.of()));
    change.setAll("DENY");
    assertEquals(
        new RuleEdit("system:a/a3", "DENY",
            new RuleEdit.Tier("REPLACE", List.of(new RuleEdit.Entry("support", "ALLOW"), new RuleEdit.Entry("ops", "maybe"))),
            RuleEdit.Tier.inherit()),
        AdminControllers.ruleEdit("system:a/a3", change));
    var partial = new RulesChange("1-x", new RuleTierChange(null, null), null);
    partial.getRoles().setRules(null);
    assertEquals(
        new RuleEdit("zone:a", null, new RuleEdit.Tier("", null), RuleEdit.Tier.missing()),
        AdminControllers.ruleEdit("zone:a", partial));
    var withNull = new RulesChange("1-x", new RuleTierChange("MERGE", new java.util.ArrayList<>(java.util.Arrays.asList(
        new RuleEntryChange("ops", "DENY"), null))), new RuleTierChange("MERGE", List.of()));
    assertEquals(
        new RuleEdit("zone:a", null, new RuleEdit.Tier("MERGE", java.util.Arrays.asList(new RuleEdit.Entry("ops", "DENY"), null)),
            RuleEdit.Tier.inherit()),
        AdminControllers.ruleEdit("zone:a", withNull));
  }

  /** What a rules save does: its damaged rules, to be confirmed, never with what's stored; and an added all: allow. */
  @Test
  void showsWhatARulesSaveDoes() {
    var sue = new RuleView.Person("s", "sue@example.com", "Sue", true);
    var vic = new RuleView.Person("v", "vic@example.com", "Vic", true);
    var notice =
        new RuleEdit.Notice(
            List.of(
                new RuleEdit.Damaged(LaunchRules.Tier.ROLE, "ops", null, false, "it isn't valid, so it denies", null),
                new RuleEdit.Damaged(LaunchRules.Tier.USER, null, null, true, "it's stored as neither merge nor replace, so it replaces", "MERGE")),
            List.of(new RuleEdit.AllAllow(TOOL, List.of(sue), List.of(), List.of(new RuleEdit.Kept(vic, LaunchRules.Tier.ROLE, List.of("viewers"))))));
    var impact =
        new AdminWriter.Impact(
            List.of(), List.of(), false, List.of(), 0, 0, List.of(), List.of(), "", null, List.of(), List.of(), notice);
    AdminPreview preview =
        AdminControllers.preview(new AdminWriter.Preview(new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592"), true, impact));
    assertEquals(List.of(Impact.NeedsEnum.DAMAGED), preview.getImpact().getNeeds());
    RulesNotice rules = preview.getImpact().getRules();
    assertEquals("ops", rules.getDamaged().get(0).getTarget());
    assertNull(rules.getDamaged().get(0).getBecomes());
    assertFalse(rules.getDamaged().get(0).getMode());
    assertTrue(rules.getDamaged().get(1).getMode());
    assertEquals("MERGE", rules.getDamaged().get(1).getBecomes());
    AllAllowTool t = rules.getAllAllow().get(0);
    assertEquals(List.of("sue@example.com"), t.getNewly().stream().map(RulePerson::getCertIdentity).toList());
    assertEquals(List.of(), t.getAlready());
    assertEquals(LaunchTier.ROLE, t.getDenied().get(0).getTier());
    assertEquals(List.of("viewers"), t.getDenied().get(0).getRoles());
    // Any other change has none
    assertNull(AdminControllers.preview(new AdminWriter.Preview(new Revision(1, "x"), false, new AdminWriter.Impact(List.of(), List.of(), false, List.of(), 0, 0))).getImpact().getRules());
  }

  private static ScopeRules scopeRules(RuleView.Details details, boolean readOnly) {
    return AdminControllers.scopeRules(
        new People.ScopeRules(new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592"), details), readOnly);
  }
}
