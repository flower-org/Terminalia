package com.terminalia.db;

import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * A zone's, system's or tool's launch rules, saved in the browser: its whole block, which replaces what it has. Only
 * that scope's flags and rules are written. A scope that's retired, or in something retired, keeps its rules as the
 * import left them. A save that replaces or removes a damaged rule says so, and has to be confirmed; nothing else
 * changes a damaged rule, as nothing else is written.
 *
 * @param scopeId as {@link ToolPath} has them
 * @param all ALLOW or DENY; null to inherit it
 */
public record RuleEdit(String scopeId, @Nullable String all, Tier roles, Tier users) implements AdminWriter.Edit {
  /**
   * A tier's rules, as given.
   *
   * @param mode MERGE or REPLACE. A merge without rules inherits the tier; a replacement without rules allows nothing
   *     through it, and the other tiers still can
   * @param rules null if none were given, which is refused rather than read as none, as is an entry that's null
   */
  public record Tier(String mode, @Nullable List<@Nullable Entry> rules) {
    public Tier {
      rules = rules == null ? null : Collections.unmodifiableList(new ArrayList<>(rules));
    }

    /** A tier that wasn't given at all: refused. */
    public static Tier missing() {
      return new Tier("", null);
    }

    public static Tier inherit() {
      return new Tier("MERGE", List.of());
    }
  }

  /**
   * One rule, as given.
   *
   * @param target the role's ID, or the user's ID, not their identity
   * @param decision ALLOW or DENY
   */
  public record Entry(String target, String decision) {}

  /**
   * One of the scope's damaged rules, and what this save makes of it.
   *
   * @param target the role's or user's ID; null for the rule for all, and for a tier's mode
   * @param mode whether it's the tier's mode that's damaged, rather than a rule
   * @param problem what's wrong, without the stored value
   * @param becomes ALLOW or DENY for a rule, MERGE or REPLACE for a mode; null if it's removed
   */
  public record Damaged(
      LaunchRules.Tier tier, @Nullable String target, RuleView.@Nullable Person person, boolean mode, String problem,
      @Nullable String becomes) {}

  /**
   * Someone an added {@code all: allow} doesn't let launch the tool, as a rule of theirs or their roles' decides first.
   *
   * @param roles the roles whose Deny decides, if it's theirs that does
   */
  public record Kept(RuleView.Person person, LaunchRules.Tier tier, List<String> roles) {}

  /**
   * What an added {@code all: allow} does on a tool below that it reaches and can be used.
   *
   * @param newly who may launch it after, and couldn't before
   * @param already who already could
   * @param denied who still may not, and the rule that decides
   */
  public record AllAllow(EffectiveAccess.Scope tool, List<RuleView.Person> newly, List<RuleView.Person> already,
      List<Kept> denied) {}

  /**
   * What a save of rules does, beyond who may launch what.
   *
   * @param damaged the scope's damaged rules, each replaced or removed: confirmed before saving
   * @param allAllow for an added {@code all: allow}, on each tool below it reaches: shown, not confirmed
   */
  public record Notice(List<Damaged> damaged, List<AllAllow> allAllow) {}

  private static final Set<String> DECISIONS = Set.of("ALLOW", "DENY");
  private static final Set<String> MODES = Set.of("MERGE", "REPLACE");
  private static final Snapshot.Launch NONE = new Snapshot.Launch(null, 0, Map.of(), 0, Map.of());

  @Override
  public Snapshot apply(Snapshot before) {
    if (!before.scopes().containsKey(scopeId)) {
      throw new AdminWriter.NotFound();
    }
    List<String> problems = new ArrayList<>();
    if (RoleView.retired(before, scopeId)) {
      problems.add("its rules can't be changed in the browser while it, or what it's in, is retired");
    }
    if (all != null && !DECISIONS.contains(all)) {
      problems.add("the rule for all has to be ALLOW or DENY, or left out to inherit it");
    }
    Map<String, String> roleRules = rules("roles", roles, before.roles().keySet()::contains, "there's no role", problems);
    Set<String> userIds = new HashSet<>();
    before.users().values().forEach(user -> userIds.add(user.id()));
    Map<String, String> userRules = rules("users", users, userIds::contains, "there's no user with the ID", problems);
    if (!problems.isEmpty()) {
      throw new AdminWriter.Invalid(problems);
    }
    Snapshot.Launch launch =
        new Snapshot.Launch(
            all, roles.mode().equals("REPLACE") ? 1 : 0, roleRules, users.mode().equals("REPLACE") ? 1 : 0, userRules);
    Map<String, Snapshot.Launch> rules = new TreeMap<>(before.launch());
    // As the import writes it: a block that inherits everything is no rules
    if (launch.equals(NONE)) {
      rules.remove(scopeId);
    } else {
      rules.put(scopeId, launch);
    }
    return new Snapshot(
        before.users(), before.roles(), before.scopes(), before.tools(), before.latestVersions(), rules,
        before.variants());
  }

  /** The tier's rules by target, with what's wrong with them added to {@code problems}. */
  private static Map<String, String> rules(
      String name, Tier tier, Predicate<String> there, String missing, List<String> problems) {
    if (!MODES.contains(tier.mode())) {
      problems.add("the mode of " + name + " has to be MERGE or REPLACE");
    }
    Map<String, String> rules = new TreeMap<>();
    List<@Nullable Entry> given = tier.rules();
    if (given == null) {
      problems.add(name + ": the rules have to be given, as an empty list for none");
      return rules;
    }
    Set<String> twice = new TreeSet<>();
    boolean empty = false;
    for (Entry entry : given) {
      if (entry == null) {
        empty = true;
        continue;
      }
      if (!there.test(entry.target())) {
        problems.add(name + ": " + missing + " " + quoted(entry.target()));
        continue;
      }
      if (!DECISIONS.contains(entry.decision())) {
        problems.add(name + ": the decision for " + entry.target() + " has to be ALLOW or DENY");
        continue;
      }
      if (rules.put(entry.target(), entry.decision()) != null) {
        twice.add(entry.target());
      }
    }
    if (empty) {
      problems.add(name + ": a rule can't be null");
    }
    twice.forEach(target -> problems.add(name + ": " + target + " has more than one rule"));
    return rules;
  }

  /** What isn't there is named, but never at length. */
  private static String quoted(String target) {
    return "\"" + (target.length() > 64 ? target.substring(0, 64) + "…" : target) + "\"";
  }

  @Override
  public String subject(Snapshot after) {
    return scopeId;
  }

  @Override
  public Future<Void> write(SqlClient db, Snapshot before, Snapshot after) {
    Snapshot.Launch rules = after.launch().getOrDefault(scopeId, NONE);
    Future<?> done =
        db.preparedQuery("UPDATE scopes SET launch_all = ?, roles_replace = ?, users_replace = ? WHERE id = ?")
            .execute(Tuple.of(rules.all(), rules.rolesReplace(), rules.usersReplace(), scopeId))
            .compose(x -> db.preparedQuery("DELETE FROM launch_role_rules WHERE scope_id = ?").execute(Tuple.of(scopeId)))
            .compose(x -> db.preparedQuery("DELETE FROM launch_user_rules WHERE scope_id = ?").execute(Tuple.of(scopeId)));
    for (Map.Entry<String, String> role : new TreeMap<>(rules.roles()).entrySet()) {
      done = done.compose(x -> db.preparedQuery("INSERT INTO launch_role_rules (scope_id, role_id, decision) VALUES (?, ?, ?)")
          .execute(Tuple.of(scopeId, role.getKey(), role.getValue())));
    }
    for (Map.Entry<String, String> user : new TreeMap<>(rules.users()).entrySet()) {
      done = done.compose(x -> db.preparedQuery("INSERT INTO launch_user_rules (scope_id, user_id, decision) VALUES (?, ?, ?)")
          .execute(Tuple.of(scopeId, user.getKey(), user.getValue())));
    }
    return done.mapEmpty();
  }

  /** The scope as the audit log names it: "system a/a3". */
  public static String label(String scopeId) {
    int colon = scopeId.indexOf(':');
    return colon < 0 ? scopeId : scopeId.substring(0, colon) + " " + scopeId.substring(colon + 1);
  }

  @Override
  public String summary(Snapshot before, Snapshot after) {
    Snapshot.Launch was = before.launch().getOrDefault(scopeId, NONE);
    Snapshot.Launch is = after.launch().getOrDefault(scopeId, NONE);
    List<String> changes = new ArrayList<>();
    if (!Objects.equals(was.all(), is.all())) {
      changes.add("all " + decision(was.all()) + " → " + decision(is.all()));
    }
    tier(changes, "roles", was.rolesReplace(), is.rolesReplace(), was.roles(), is.roles(), role -> role);
    tier(changes, "users", was.usersReplace(), is.usersReplace(), was.users(), is.users(), user -> {
      RuleView.Person person = RuleView.person(before, user, null);
      return person == null ? "someone who isn't there" : person.certIdentity();
    });
    return "Changed launch rules of " + label(scopeId) + " in the browser: " + String.join(", ", changes);
  }

  private static void tier(
      List<String> changes, String name, int wasMode, int isMode, Map<String, String> was, Map<String, String> is,
      Function<String, String> named) {
    if (wasMode != isMode) {
      changes.add(name + " " + mode(wasMode) + " → " + mode(isMode));
    }
    Set<String> targets = new TreeSet<>(was.keySet());
    targets.addAll(is.keySet());
    // By how they're named, as an ID says nothing
    Map<String, String> byName = new TreeMap<>();
    for (String target : targets) {
      if (!Objects.equals(was.get(target), is.get(target))) {
        byName.put(named.apply(target) + "\u0000" + target, decision(was.get(target)) + " → " + decision(is.get(target)));
      }
    }
    byName.forEach((key, change) -> changes.add(name + " " + key.substring(0, key.indexOf('\u0000')) + " " + change));
  }

  /** Never what's stored if it isn't valid. */
  private static String decision(@Nullable String stored) {
    if (stored == null) {
      return "none";
    }
    return DECISIONS.contains(stored) ? stored.toLowerCase(Locale.ROOT) : "damaged";
  }

  private static String mode(int stored) {
    return stored == 0 ? "merge" : stored == 1 ? "replace" : "damaged";
  }

  @Override
  public Notice rules(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    return new Notice(damaged(before, after, configuredAdmin), allAllow(before, after, configuredAdmin));
  }

  /** The scope's damaged rules: all of them go, as the whole block is replaced, so each is replaced or removed. */
  private List<Damaged> damaged(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    Snapshot.Launch was = before.launch().get(scopeId);
    if (was == null) {
      return List.of();
    }
    Snapshot.Launch is = after.launch().getOrDefault(scopeId, NONE);
    RuleView.OwnRules own = RuleView.own(before, was, Set.of(), configuredAdmin);
    List<Damaged> damaged = new ArrayList<>();
    RuleView.Own allRule = own.all();
    if (allRule != null && allRule.problem() != null) {
      damaged.add(new Damaged(LaunchRules.Tier.ALL, null, null, false, allRule.problem(), is.all()));
    }
    damaged(damaged, LaunchRules.Tier.ROLE, own.roles(), is.rolesReplace(), is.roles());
    damaged(damaged, LaunchRules.Tier.USER, own.users(), is.usersReplace(), is.users());
    return damaged;
  }

  private static void damaged(
      List<Damaged> damaged, LaunchRules.Tier tier, RuleView.OwnTier was, int mode, Map<String, String> is) {
    String modeProblem = was.problem();
    if (modeProblem != null) {
      damaged.add(new Damaged(tier, null, null, true, modeProblem, mode == 0 ? "MERGE" : "REPLACE"));
    }
    for (RuleView.Own rule : was.rules()) {
      String problem = rule.problem();
      String target = rule.target();
      if (problem != null && target != null) {
        damaged.add(new Damaged(tier, target, rule.person(), false, problem, is.get(target)));
      }
    }
  }

  /**
   * For an {@code all: allow} this save adds, on each tool below that it reaches and can be used: who it newly lets
   * launch it, who already could, and who a rule of theirs or their roles' still keeps out.
   */
  private List<AllAllow> allAllow(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    Snapshot.Launch was = before.launch().get(scopeId);
    if (!"ALLOW".equals(all) || (was != null && "ALLOW".equals(was.all()))) {
      return List.of();
    }
    LaunchRules then = before.rules();
    LaunchRules now = after.rules();
    List<Snapshot.User> people = RuleView.signingIn(after, configuredAdmin);
    Map<Snapshot.User, Set<String>> roles = new HashMap<>();
    people.forEach(user -> roles.put(user, EffectiveAccess.roles(after, user)));
    List<AllAllow> found = new ArrayList<>();
    for (RuleView.Below below : RuleView.below(after, scopeId)) {
      String tool = below.stored().id();
      LaunchRules.Rule reaching = now.effective(LaunchRules.path(tool, below.path())).all();
      if (reaching == null || !reaching.scope().equals(scopeId)
          || !EffectiveAccess.usable(after, below.stored(), below.path())) {
        continue;
      }
      List<RuleView.Person> newly = new ArrayList<>();
      List<RuleView.Person> already = new ArrayList<>();
      List<Kept> denied = new ArrayList<>();
      for (Snapshot.User user : people) {
        Set<String> theirs = Objects.requireNonNull(roles.get(user));
        LaunchRules.Verdict verdict = now.decide(tool, below.path(), user.id(), theirs);
        RuleView.Person person = RuleView.person(user, configuredAdmin);
        if (!verdict.allowed()) {
          LaunchRules.Tier tier = Objects.requireNonNullElse(verdict.tier(), LaunchRules.Tier.ALL);
          denied.add(new Kept(person, tier, tier == LaunchRules.Tier.ROLE
              ? verdict.matches().stream().map(LaunchRules.Match::target).filter(Objects::nonNull).toList()
              : List.of()));
        } else if (then.decide(tool, below.path(), user.id(), theirs).allowed()) {
          already.add(person);
        } else {
          newly.add(person);
        }
      }
      found.add(new AllAllow(EffectiveAccess.scope(after, ToolPath.toolId(tool)), newly, already, denied));
    }
    found.sort(Comparator.comparing((AllAllow a) -> a.tool().name()).thenComparing(a -> a.tool().id()));
    return found;
  }
}
