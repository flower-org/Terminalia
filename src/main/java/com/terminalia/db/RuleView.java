package com.terminalia.db;

import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The launch rules of one zone, system or tool, for the rules editor, from one snapshot: its own as stored, damaged ones
 * marked; the rules it inherits; and the rules that reach it. For a tool, each person who may sign in and whether they
 * may launch it, and why; for a zone or system, the tools below it. A rule that removing would change no one's launch
 * today is marked, never removed. Writes nothing.
 */
public final class RuleView {
  private RuleView() {}

  /** How a tier's own rules start: with those inherited, or empty. */
  public enum Mode {
    MERGE,
    REPLACE
  }

  /**
   * Someone a user's rule is for.
   *
   * @param signsIn whether they may sign in: enabled, or the admin the settings name
   */
  public record Person(String id, String certIdentity, String displayName, boolean signsIn) {}

  /**
   * One of the scope's own rules, as stored.
   *
   * @param target the role's or user's ID as stored; null for the rule for all
   * @param person for a user's rule, the user, if they're stored
   * @param decision as the gateway reads it: what it can't read denies
   * @param problem why it's damaged, without values; null if it isn't
   * @param ineffective whether removing it would change no one's launch today, on any tool below. Never for a rule for
   *     someone who can't sign in: their person's {@code signsIn} says that instead, as they may be enabled again
   */
  public record Own(
      LaunchRules.Tier tier, @Nullable String target, @Nullable Person person, LaunchRules.Decision decision,
      @Nullable String problem, boolean ineffective) {}

  /**
   * A tier's own rules.
   *
   * @param mode as the gateway reads it: any stored number but 0 replaces
   * @param problem why its mode is damaged; null if it isn't
   * @param ineffective for a replacement, whether merging instead would change no one's launch today; false for a merge
   */
  public record OwnTier(Mode mode, @Nullable String problem, boolean ineffective, List<Own> rules) {
    public OwnTier {
      rules = List.copyOf(rules);
    }
  }

  /**
   * A scope's own rules, in their three tiers.
   *
   * @param all null if it inherits the rule for all
   */
  public record OwnRules(@Nullable Own all, OwnTier roles, OwnTier users) {
    public boolean damaged() {
      return roles.problem() != null
          || users.problem() != null
          || (all != null && all.problem() != null)
          || roles.rules().stream().anyMatch(r -> r.problem() != null)
          || users.rules().stream().anyMatch(r -> r.problem() != null);
    }
  }

  /**
   * A rule that reaches the scope, once inheritance is resolved.
   *
   * @param target the role's or user's ID; null for the rule for all
   * @param person for a user's rule, the user, if they're stored
   * @param decision as the gateway reads it: what it can't read denies
   * @param scope the zone, system or tool that has it
   * @param problem why it's damaged where it's stored, without values; null if it isn't
   */
  public record Reaching(
      LaunchRules.Tier tier, @Nullable String target, @Nullable Person person, LaunchRules.Decision decision,
      EffectiveAccess.Scope scope, @Nullable String problem) {}

  /** Someone who may sign in, and whether they may launch the tool, and why. */
  public record PersonLaunch(Person person, EffectiveAccess.Launch launch) {}

  /**
   * A tool below a zone or system that can be launched now.
   *
   * @param usable whether it can be used at all, whatever the rules say
   * @param allowed how many of those who may sign in may launch it
   */
  public record ToolBelow(EffectiveAccess.Scope tool, boolean usable, int allowed) {}

  /**
   * A zone's, system's or tool's rules.
   *
   * @param editable whether the browser may change them: not if it, or what it's in, is retired
   * @param inherited its parent's effective rules: none for a zone
   * @param effective what reaches it: its own on top of what it inherits
   * @param damagedAbove the zone and system above it whose own rules are damaged, outermost first: a damaged mode
   *     shapes what's inherited without being a rule that reaches it
   * @param people for a tool that can be launched now, everyone who may sign in; otherwise none
   * @param tools for a zone or system, the tools below it that can be launched now; otherwise none
   * @param signingIn how many may sign in
   */
  public record Details(
      EffectiveAccess.Scope scope, boolean editable, OwnRules own, List<Reaching> inherited, List<Reaching> effective,
      List<EffectiveAccess.Scope> damagedAbove, List<PersonLaunch> people, List<ToolBelow> tools, int signingIn) {}

  /**
   * A zone, system or tool in the tree, retired ones included.
   *
   * @param ownRules whether it has rules of its own
   * @param damaged whether one of them is damaged
   * @param children a zone's systems, then the tools directly in it; a system's tools; by name
   */
  public record Node(EffectiveAccess.Scope scope, boolean ownRules, boolean damaged, List<Node> children) {}

  private static final String UNREADABLE = "it isn't valid, so it denies";
  private static final String NOT_STORED = "it's for a role or person that isn't there, so it's for nobody";
  private static final String NEITHER = "it's stored as neither merge nor replace, so it replaces";

  /** Every zone, with its systems and tools. */
  static List<Node> tree(Snapshot snapshot) {
    Map<String, List<String>> children = new HashMap<>();
    snapshot.scopes().values().forEach(scope -> {
      if (scope.parent() != null) {
        children.computeIfAbsent(scope.parent(), parent -> new ArrayList<>()).add(scope.id());
      }
    });
    return snapshot.scopes().values().stream()
        .filter(scope -> scope.kind().equals("ZONE"))
        .map(scope -> node(snapshot, scope.id(), children, new HashSet<>()))
        .sorted(BY_NAME)
        .toList();
  }

  private static final Comparator<Node> BY_NAME =
      Comparator.comparing((Node n) -> n.scope().kind() == EffectiveAccess.Kind.TOOL)
          .thenComparing(n -> n.scope().name())
          .thenComparing(n -> n.scope().id());

  private static Node node(Snapshot snapshot, String id, Map<String, List<String>> children, Set<String> seen) {
    seen.add(id);
    List<Node> below = children.getOrDefault(id, List.of()).stream()
        .filter(child -> !seen.contains(child))
        .map(child -> node(snapshot, child, children, seen))
        .sorted(BY_NAME)
        .toList();
    Snapshot.Launch stored = snapshot.launch().get(id);
    return new Node(
        EffectiveAccess.scope(snapshot, id), stored != null,
        stored != null && own(snapshot, stored, Set.of(), null).damaged(), below);
  }

  /** The scope's ID, as {@link ToolPath} has them, if there's a scope of that kind. */
  static Optional<Details> of(Snapshot snapshot, String scopeId, @Nullable String configuredAdmin) {
    Snapshot.Scope scope = snapshot.scopes().get(scopeId);
    if (scope == null) {
      return Optional.empty();
    }
    List<String> chain = chain(snapshot, scopeId);
    LaunchRules rules = snapshot.rules();
    Snapshot.Launch stored = snapshot.launch().get(scopeId);
    Set<String> ineffective = stored == null ? Set.of() : ineffective(snapshot, scopeId, configuredAdmin);
    OwnRules own = stored == null
        ? new OwnRules(null, new OwnTier(Mode.MERGE, null, false, List.of()), new OwnTier(Mode.MERGE, null, false, List.of()))
        : own(snapshot, stored, ineffective, configuredAdmin);
    List<Snapshot.User> signingIn = signingIn(snapshot, configuredAdmin);
    List<PersonLaunch> people = new ArrayList<>();
    List<ToolBelow> tools = new ArrayList<>();
    if (ToolPath.isToolId(scopeId)) {
      String tool = ToolPath.toolOf(scopeId);
      Snapshot.StoredTool storedTool = snapshot.tools().get(tool);
      ToolPath path = snapshot.path(tool);
      if (storedTool != null && path != null) {
        for (Snapshot.User user : signingIn) {
          people.add(new PersonLaunch(
              person(user, configuredAdmin),
              EffectiveAccess.explain(snapshot, rules, user, EffectiveAccess.roles(snapshot, user), storedTool, path)));
        }
      }
    } else {
      for (Below below : below(snapshot, scopeId)) {
        boolean usable = EffectiveAccess.usable(snapshot, below.stored(), below.path());
        int allowed = 0;
        for (Snapshot.User user : signingIn) {
          if (usable
              && rules.decide(below.stored().id(), below.path(), user.id(), EffectiveAccess.roles(snapshot, user)).allowed()) {
            allowed++;
          }
        }
        tools.add(new ToolBelow(EffectiveAccess.scope(snapshot, ToolPath.toolId(below.stored().id())), usable, allowed));
      }
      tools.sort(Comparator.comparing((ToolBelow t) -> t.tool().name()).thenComparing(t -> t.tool().id()));
    }
    List<String> above = chain.subList(0, chain.size() - 1);
    List<EffectiveAccess.Scope> damagedAbove = above.stream()
        .filter(id -> {
          Snapshot.Launch theirs = snapshot.launch().get(id);
          return theirs != null && own(snapshot, theirs, Set.of(), null).damaged();
        })
        .map(id -> EffectiveAccess.scope(snapshot, id))
        .toList();
    return Optional.of(new Details(
        EffectiveAccess.scope(snapshot, scopeId), !RoleView.retired(snapshot, scopeId), own,
        reaching(snapshot, rules.effective(above), configuredAdmin),
        reaching(snapshot, rules.effective(chain), configuredAdmin), damagedAbove, people, tools, signingIn.size()));
  }

  /** From the zone to the scope, by the parents stored: also of what's retired. */
  private static List<String> chain(Snapshot snapshot, String scopeId) {
    List<String> chain = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String id = scopeId; id != null && seen.add(id); ) {
      chain.add(0, id);
      Snapshot.Scope scope = snapshot.scopes().get(id);
      id = scope == null ? null : scope.parent();
    }
    return chain;
  }

  static List<Snapshot.User> signingIn(Snapshot snapshot, @Nullable String configuredAdmin) {
    return snapshot.users().values().stream()
        .filter(user -> Exposure.signsIn(user, configuredAdmin))
        .sorted(Comparator.comparing(Snapshot.User::displayName).thenComparing(Snapshot.User::certIdentity))
        .toList();
  }

  static Person person(Snapshot.User user, @Nullable String configuredAdmin) {
    return new Person(user.id(), user.certIdentity(), user.displayName(), Exposure.signsIn(user, configuredAdmin));
  }

  static @Nullable Person person(Snapshot snapshot, String userId, @Nullable String configuredAdmin) {
    return snapshot.users().values().stream()
        .filter(user -> user.id().equals(userId))
        .findFirst()
        .map(user -> person(user, configuredAdmin))
        .orElse(null);
  }

  record Below(Snapshot.StoredTool stored, ToolPath path) {}

  /** The tools that can be launched now whose path goes through the scope, the scope itself if it's one. */
  static List<Below> below(Snapshot snapshot, String scopeId) {
    List<Below> below = new ArrayList<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      if (path != null && LaunchRules.path(stored.id(), path).contains(scopeId)) {
        below.add(new Below(stored, path));
      }
    }
    return below;
  }

  private static List<Reaching> reaching(Snapshot snapshot, LaunchRules.Effective effective, @Nullable String configuredAdmin) {
    List<Reaching> reaching = new ArrayList<>();
    LaunchRules.Rule all = effective.all();
    if (all != null) {
      Snapshot.Launch stored = snapshot.launch().get(all.scope());
      String decision = stored == null ? null : stored.all();
      reaching.add(new Reaching(
          LaunchRules.Tier.ALL, null, null, all.decision(), EffectiveAccess.scope(snapshot, all.scope()),
          decision == null || valid(decision) ? null : UNREADABLE));
    }
    effective.roles().forEach((role, rule) -> reaching.add(new Reaching(
        LaunchRules.Tier.ROLE, role, null, rule.decision(), EffectiveAccess.scope(snapshot, rule.scope()),
        stored(snapshot, rule.scope(), Snapshot.Launch::roles, role, snapshot.roles().containsKey(role)))));
    List<Reaching> users = new ArrayList<>();
    effective.users().forEach((user, rule) -> {
      Person person = person(snapshot, user, configuredAdmin);
      users.add(new Reaching(
          LaunchRules.Tier.USER, user, person, rule.decision(), EffectiveAccess.scope(snapshot, rule.scope()),
          stored(snapshot, rule.scope(), Snapshot.Launch::users, user, person != null)));
    });
    users.sort(Comparator.comparing((Reaching r) -> r.person() == null ? "" : r.person().displayName())
        .thenComparing(r -> String.valueOf(r.target())));
    reaching.addAll(users);
    return reaching;
  }

  /** What's wrong with a role's or user's rule where it's stored; null if nothing is. */
  private static @Nullable String stored(
      Snapshot snapshot, String scope, Function<Snapshot.Launch, Map<String, String>> tier,
      String target, boolean there) {
    Snapshot.Launch stored = snapshot.launch().get(scope);
    String decision = stored == null ? null : tier.apply(stored).get(target);
    return decision == null ? null : problem(decision, there);
  }

  /** @param ineffective what removing would change no launch, as {@link #key} has them */
  static OwnRules own(
      Snapshot snapshot, Snapshot.Launch stored, Set<String> ineffective, @Nullable String configuredAdmin) {
    Own all = stored.all() == null
        ? null
        : new Own(LaunchRules.Tier.ALL, null, null, read(stored.all()), valid(stored.all()) ? null : UNREADABLE,
            ineffective.contains(key(LaunchRules.Tier.ALL, null)));
    List<Own> roles = new ArrayList<>();
    stored.roles().forEach((role, decision) -> roles.add(new Own(
        LaunchRules.Tier.ROLE, role, null, read(decision),
        problem(decision, snapshot.roles().containsKey(role)), ineffective.contains(key(LaunchRules.Tier.ROLE, role)))));
    List<Own> users = new ArrayList<>();
    stored.users().forEach((user, decision) -> {
      Person person = person(snapshot, user, configuredAdmin);
      users.add(new Own(
          LaunchRules.Tier.USER, user, person, read(decision), problem(decision, person != null),
          (person == null || person.signsIn()) && ineffective.contains(key(LaunchRules.Tier.USER, user))));
    });
    roles.sort(Comparator.comparing(o -> String.valueOf(o.target())));
    users.sort(Comparator.comparing((Own o) -> o.person() == null ? "" : o.person().displayName())
        .thenComparing(o -> String.valueOf(o.target())));
    return new OwnRules(
        all,
        new OwnTier(mode(stored.rolesReplace()), stored.rolesReplace() > 1 || stored.rolesReplace() < 0 ? NEITHER : null,
            stored.rolesReplace() != 0 && ineffective.contains("roles:replace"), roles),
        new OwnTier(mode(stored.usersReplace()), stored.usersReplace() > 1 || stored.usersReplace() < 0 ? NEITHER : null,
            stored.usersReplace() != 0 && ineffective.contains("users:replace"), users));
  }

  private static Mode mode(int stored) {
    return stored != 0 ? Mode.REPLACE : Mode.MERGE;
  }

  private static boolean valid(String decision) {
    return decision.equals("ALLOW") || decision.equals("DENY");
  }

  /** As the gateway reads it. */
  private static LaunchRules.Decision read(String decision) {
    return decision.equals("ALLOW") ? LaunchRules.Decision.ALLOW : LaunchRules.Decision.DENY;
  }

  private static @Nullable String problem(String decision, boolean stored) {
    if (!stored) {
      return NOT_STORED;
    }
    return valid(decision) ? null : UNREADABLE;
  }

  private static String key(LaunchRules.Tier tier, @Nullable String target) {
    return tier.name() + ":" + target;
  }

  /**
   * The scope's own rules whose removal would change no one's launch today, on any tool below: whether they may launch
   * it, which needs it to be usable as well. A different explanation of the same outcome isn't a change.
   */
  private static Set<String> ineffective(Snapshot snapshot, String scopeId, @Nullable String configuredAdmin) {
    LaunchRules.Block block = snapshot.rules().block(scopeId);
    List<Snapshot.User> signingIn = signingIn(snapshot, configuredAdmin);
    List<Below> usable = below(snapshot, scopeId).stream()
        .filter(b -> EffectiveAccess.usable(snapshot, b.stored(), b.path()))
        .toList();
    Map<String, UnaryOperator<LaunchRules.Block>> removals = new TreeMap<>();
    if (block.all() != null) {
      removals.put(key(LaunchRules.Tier.ALL, null), b -> new LaunchRules.Block(null, b.rolesReplace(), b.roles(), b.usersReplace(), b.users()));
    }
    for (String role : block.roles().keySet()) {
      removals.put(key(LaunchRules.Tier.ROLE, role), b -> new LaunchRules.Block(b.all(), b.rolesReplace(), without(b.roles(), role), b.usersReplace(), b.users()));
    }
    for (String user : block.users().keySet()) {
      removals.put(key(LaunchRules.Tier.USER, user), b -> new LaunchRules.Block(b.all(), b.rolesReplace(), b.roles(), b.usersReplace(), without(b.users(), user)));
    }
    if (block.rolesReplace()) {
      removals.put("roles:replace", b -> new LaunchRules.Block(b.all(), false, b.roles(), b.usersReplace(), b.users()));
    }
    if (block.usersReplace()) {
      removals.put("users:replace", b -> new LaunchRules.Block(b.all(), b.rolesReplace(), b.roles(), false, b.users()));
    }
    Map<Snapshot.User, Set<String>> roles = new HashMap<>();
    signingIn.forEach(user -> roles.put(user, EffectiveAccess.roles(snapshot, user)));
    LaunchRules now = snapshot.rules();
    Set<String> ineffective = new HashSet<>();
    removals.forEach((key, removal) -> {
      LaunchRules without = snapshot.rules();
      without.set(scopeId, removal.apply(block));
      boolean same = true;
      for (Below below : usable) {
        for (Snapshot.User user : signingIn) {
          Set<String> theirs = Objects.requireNonNull(roles.get(user));
          boolean before = now.decide(below.stored().id(), below.path(), user.id(), theirs).allowed();
          boolean after = without.decide(below.stored().id(), below.path(), user.id(), theirs).allowed();
          if (before != after) {
            same = false;
            break;
          }
        }
        if (!same) {
          break;
        }
      }
      if (same) {
        ineffective.add(key);
      }
    });
    return ineffective;
  }

  private static Map<String, LaunchRules.Decision> without(Map<String, LaunchRules.Decision> rules, String target) {
    Map<String, LaunchRules.Decision> less = new TreeMap<>(rules);
    less.remove(target);
    return less;
  }
}
