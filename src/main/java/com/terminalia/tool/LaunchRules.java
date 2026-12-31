package com.terminalia.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Who may launch a tool, as in docs/PERMISSION-RULES.md. First the rules that reach the tool are resolved along its
 * path, from its zone to its system to the tool, each tier on its own. Then a person is evaluated against them: their
 * own rule, else their roles' rules, where any Allow wins, else the rule for all, else deny.
 */
public final class LaunchRules {
  public enum Decision {
    ALLOW,
    DENY
  }

  /** From the most specific: a rule for the person decides before one for their roles, and that before one for all. */
  public enum Tier {
    USER,
    ROLE,
    ALL
  }

  /**
   * A zone's, system's or tool's own launch rules, as configured. Omission means inherit: an absent {@code all}, and a
   * tier that is merged and has no rules, leave what is inherited as it is.
   *
   * @param all null to inherit it
   * @param rolesReplace whether the roles' rules start empty here instead of with those inherited: an empty replacement
   *     if it has none
   * @param roles by role id
   * @param users by the user's id
   */
  public record Block(
      @Nullable Decision all, boolean rolesReplace, Map<String, Decision> roles, boolean usersReplace,
      Map<String, Decision> users) {
    public static final Block INHERIT = new Block(null, false, Map.of(), false, Map.of());

    public Block {
      roles = Map.copyOf(roles);
      users = Map.copyOf(users);
    }

    /** Whether it changes nothing of what is inherited. */
    public boolean inherits() {
      return all == null && !rolesReplace && roles.isEmpty() && !usersReplace && users.isEmpty();
    }
  }

  /** A rule that reaches a tool, with the zone, system or tool that has it. */
  public record Rule(Decision decision, String scope) {}

  /**
   * The rules that reach a tool, once inheritance is resolved: at most one for all, and one per role and per user.
   *
   * @param roles by role id
   * @param users by the user's id
   */
  public record Effective(@Nullable Rule all, Map<String, Rule> roles, Map<String, Rule> users) {
    public static final Effective NONE = new Effective(null, Map.of(), Map.of());
  }

  /**
   * A rule that matched the person.
   *
   * @param target the user's or role's id, null for all
   */
  public record Match(Tier tier, @Nullable String target, Rule rule) {}

  /**
   * Whether the person may launch the tool, and why.
   *
   * @param tier the tier that decided, null if none had a rule for them, so that it's denied by default
   * @param matches the rules of that tier that decided: every role's Allow if roles allowed, otherwise every role's
   *     Deny; a single one for a person or for all; none by default
   * @param overridden the rules for the person that reach the tool but didn't decide: those of the tiers below the one
   *     that did, and when roles allow, the roles' Denies that lose. Never one of {@code matches}
   */
  public record Verdict(boolean allowed, @Nullable Tier tier, List<Match> matches, List<Match> overridden) {
    public Verdict {
      matches = List.copyOf(matches);
      overridden = List.copyOf(overridden);
    }

    public Verdict(boolean allowed, @Nullable Tier tier, List<Match> matches) {
      this(allowed, tier, matches, List.of());
    }
  }

  /** By the scope's id. What isn't there inherits. */
  private final Map<String, Block> blocks = new HashMap<>();

  public void set(String scope, Block block) {
    if (block.inherits()) {
      blocks.remove(scope);
    } else {
      blocks.put(scope, block);
    }
  }

  public Block block(String scope) {
    return blocks.getOrDefault(scope, Block.INHERIT);
  }

  /** The scopes that have rules of their own, by id. */
  public Map<String, Block> blocks() {
    return Map.copyOf(blocks);
  }

  /** The tool's path, outermost first: its zone, its system unless it's directly in the zone, and the tool. */
  public static List<String> path(String toolId, ToolPath path) {
    List<String> scopes = new ArrayList<>();
    String zone = ToolPath.zoneIdOf(path.parentId());
    scopes.add(zone);
    if (!zone.equals(path.parentId())) {
      scopes.add(path.parentId());
    }
    scopes.add(ToolPath.toolId(toolId));
    return scopes;
  }

  /** The rules that reach the last of {@code scopes}, which are outermost first. Also for a zone or system. */
  public Effective effective(List<String> scopes) {
    Rule all = null;
    Map<String, Rule> roles = new TreeMap<>();
    Map<String, Rule> users = new TreeMap<>();
    for (String scope : scopes) {
      Block block = blocks.get(scope);
      if (block == null) {
        continue;
      }
      if (block.all() != null) {
        all = new Rule(block.all(), scope);
      }
      tier(roles, block.rolesReplace(), block.roles(), scope);
      tier(users, block.usersReplace(), block.users(), scope);
    }
    return new Effective(all, roles, users);
  }

  private static void tier(Map<String, Rule> rules, boolean replace, Map<String, Decision> own, String scope) {
    if (replace) {
      rules.clear();
    }
    // Nearer takes the place of further out, whether it allows or denies
    own.forEach((target, decision) -> rules.put(target, new Rule(decision, scope)));
  }

  /** Whether the user may launch what {@code effective} is of, with these roles. */
  public static Verdict decide(Effective effective, String userId, Set<String> roles) {
    List<Match> allows = new ArrayList<>();
    List<Match> denies = new ArrayList<>();
    effective.roles().forEach(
        (role, rule) -> {
          if (roles.contains(role)) {
            (rule.decision() == Decision.ALLOW ? allows : denies).add(new Match(Tier.ROLE, role, rule));
          }
        });
    Rule all = effective.all();
    List<Match> forAll = all == null ? List.of() : List.of(new Match(Tier.ALL, null, all));
    Rule own = effective.users().get(userId);
    if (own != null) {
      List<Match> below = new ArrayList<>(allows);
      below.addAll(denies);
      below.sort(Comparator.comparing(Match::target));
      below.addAll(forAll);
      return new Verdict(
          own.decision() == Decision.ALLOW, Tier.USER, List.of(new Match(Tier.USER, userId, own)), below);
    }
    // Roles add up: joining one never cancels what another allows
    if (!allows.isEmpty()) {
      List<Match> below = new ArrayList<>(denies);
      below.addAll(forAll);
      return new Verdict(true, Tier.ROLE, allows, below);
    }
    if (!denies.isEmpty()) {
      return new Verdict(false, Tier.ROLE, denies, forAll);
    }
    if (all != null) {
      return new Verdict(all.decision() == Decision.ALLOW, Tier.ALL, forAll);
    }
    return new Verdict(false, null, List.of());
  }

  /** Whether the user may launch the tool at this path. */
  public Verdict decide(String toolId, ToolPath path, String userId, Set<String> roles) {
    return decide(effective(path(toolId, path)), userId, roles);
  }
}
