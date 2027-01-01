package com.terminalia.db;

import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * What a person may do, and why, for admins: worked out by {@link Access}, from what the gateway reads, so that it can't
 * say otherwise. Never with a definition, nor a value of a sensitive parameter.
 */
public final class EffectiveAccess {
  private static final Logger LOGGER = LogManager.getLogger(EffectiveAccess.class);
  private static final String UNREADABLE = "its definition can't be read";
  private static final String NO_RECORDING_POLICY = "its zone has no recording policy";

  private EffectiveAccess() {}

  /**
   * Someone, and what makes them an admin, a reviewer or lets them manage all terminals.
   *
   * @param signsIn whether they may sign in: enabled, or the admin the settings name, whose user is there
   * @param recoveryAdmin whether the settings name them as the admin, who always is one and may always sign in, but
   *     sees others' recordings only if a role says so
   * @param adminRoles their roles that make them an admin
   * @param reviewerRoles their roles that make them a reviewer and no more
   * @param manageRoles their roles that let them manage all terminals, which being an admin doesn't
   */
  public record Person(
      String id, String certIdentity, String displayName, boolean enabled, List<String> roles, boolean signsIn,
      boolean recoveryAdmin, List<String> adminRoles, List<String> reviewerRoles, List<String> manageRoles) {
    public boolean admin() {
      return recoveryAdmin || !adminRoles.isEmpty();
    }

    /** What their roles make them for recordings: they see their own, or everyone's, of the tools they may launch. */
    public RecordingAccess.Kind kind() {
      return !adminRoles.isEmpty()
          ? RecordingAccess.Kind.ADMIN
          : !reviewerRoles.isEmpty() ? RecordingAccess.Kind.REVIEWER : RecordingAccess.Kind.USER;
    }

    /** The roles that give them their {@link #kind}: none for a user. */
    public List<String> kindRoles() {
      return switch (kind()) {
        case ADMIN -> adminRoles;
        case REVIEWER -> reviewerRoles;
        case USER -> List.of();
      };
    }

    public boolean manageTerminals() {
      return !manageRoles.isEmpty();
    }
  }

  /** A zone, system or tool, as the file names it. */
  public enum Kind {
    ZONE,
    SYSTEM,
    TOOL
  }

  /**
   * Where a setting is.
   *
   * @param id as in the file: of the zone, the system in it, or the tool
   * @param zone the zone it's in, or is; null if that isn't known, for a tool whose place is damaged
   */
  public record Scope(Kind kind, String id, @Nullable String zone, @Nullable String system, String name, boolean retired) {}

  /**
   * A role's limit for a parameter.
   *
   * @param hidden whether it isn't shown, as the parameter is sensitive or the tool doesn't have it any more
   */
  public record ShownLimit(
      String parameter, boolean hidden, @Nullable List<String> values, @Nullable BigDecimal min, @Nullable BigDecimal max) {}

  /**
   * A launch rule for the person: one that decided, or one that was overridden.
   *
   * @param role for a role's rule, its id; null for the person's own, or for all
   * @param scope the zone, system or tool that has it
   * @param inherited whether that's further out than the tool
   */
  public record LaunchSource(
      LaunchRules.Tier tier, @Nullable String role, LaunchRules.Decision decision, Scope scope, boolean inherited) {}

  /** A variant's base, and what it narrows the base's parameters to. */
  public record Variant(Scope base, List<ShownLimit> limits) {}

  /** What kind of denial decided, when the rules deny a tool. */
  public enum Denial {
    /** A Deny of their own or of a role, and one of those that decided is on the tool itself */
    EXPLICIT,
    /** A Deny of their own or of a role, and all of those that decided are on its system or zone */
    INHERITED,
    /** The rule for all, wherever it is */
    ALL,
    /** No rule is for them */
    DEFAULT
  }

  /**
   * A tool that can be launched now, and whether the person may: every one of them, also those that only the rule for
   * all, or no rule, keeps from them.
   *
   * @param allowed whether they may launch it: the rules allow it, and nothing keeps everyone from it
   * @param decidedBy the tier whose rules decided; null if none had one for them, so that it's denied
   * @param denial null unless the rules deny it. Not for {@code problems}: a tool the rules allow but that can't be used
   *     has none
   * @param problems why nobody may launch it, whatever the rules say. Without values
   * @param sources the rules that decided: their own, or each of their roles' that did, or the one for all
   * @param overridden the rules for them that didn't decide, apart from {@code sources}: those of the tiers below, and
   *     the roles' Denies that a role's Allow wins over
   * @param variant null unless it's a variant
   */
  public record Launch(
      Scope tool, ToolPath path, boolean allowed, LaunchRules.@Nullable Tier decidedBy, @Nullable Denial denial,
      List<String> problems, List<LaunchSource> sources, List<LaunchSource> overridden, @Nullable Variant variant) {}

  /** Why what someone may launch changes. */
  public enum Because {
    /** The rules that decide for them, which are its sources */
    RULES,
    /** A gain: they can sign in again, and the rules, its sources, allow it */
    ENABLED,
    /** A loss: they can't sign in, whatever the rules allow */
    DISABLED,
    /** A loss: they're gone */
    REMOVED,
    /** A loss: the tool is retired */
    RETIRED,
    /** A loss: the rules allow it, but it can't be used as it's stored */
    UNUSABLE
  }

  /**
   * A tool someone may launch now and couldn't before, or the other way round.
   *
   * @param allowed whether they may launch it now
   * @param sources the rules that decide now, none if it's denied as no rule is for them, or the change isn't for the
   *     rules: then {@code because} says why
   */
  public record LaunchChange(
      Scope tool, ToolPath path, boolean allowed, Because because, List<LaunchSource> sources) {}

  /** What changes for someone, by the certificate identity. */
  public record PersonLaunches(String certIdentity, List<LaunchChange> changes) {}

  /** Of someone in the snapshot. */
  public record Details(Person person, List<Launch> launches) {}

  /** Everyone, by display name. */
  static List<Person> people(Snapshot snapshot, @Nullable String configuredAdmin) {
    return snapshot.users().values().stream()
        .map(user -> person(snapshot, user, configuredAdmin))
        .sorted(Comparator.comparing(Person::displayName).thenComparing(Person::certIdentity))
        .toList();
  }

  static Optional<Details> of(Snapshot snapshot, String userId, @Nullable String configuredAdmin) {
    return snapshot.users().values().stream()
        .filter(user -> user.id().equals(userId))
        .findFirst()
        .map(
            user -> new Details(person(snapshot, user, configuredAdmin), launches(snapshot, user)));
  }

  /** As {@link UserStore#byIdentity} has it. */
  private static Person person(Snapshot snapshot, Snapshot.User user, @Nullable String configuredAdmin) {
    boolean recovery = user.certIdentity().equals(configuredAdmin);
    List<String> roles = user.roles().stream().sorted().toList();
    return new Person(
        user.id(), user.certIdentity(), user.displayName(), user.enabled() == 1, roles, user.enabled() == 1 || recovery,
        recovery,
        roles.stream().filter(id -> role(snapshot, id).map(r -> r.admin() == 1).orElse(false)).toList(),
        roles.stream()
            .filter(id -> role(snapshot, id).map(r -> r.kind() == RecordingAccess.Kind.REVIEWER).orElse(false))
            .toList(),
        roles.stream().filter(id -> role(snapshot, id).map(r -> r.manageTerminals() == 1).orElse(false)).toList());
  }

  private static Optional<Snapshot.Role> role(Snapshot snapshot, String id) {
    return Optional.ofNullable(snapshot.roles().get(id));
  }

  /** Every tool that can be launched now, with whether they may and why: not those retired, or in a retired place. */
  private static List<Launch> launches(Snapshot snapshot, Snapshot.User user) {
    LaunchRules rules = snapshot.rules();
    Set<String> roles = roles(snapshot, user);
    List<Launch> launches = new ArrayList<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      if (path == null) {
        continue;
      }
      launches.add(explain(snapshot, rules, user, roles, stored, path));
    }
    launches.sort(Comparator.comparing((Launch l) -> l.tool().name()).thenComparing(l -> l.tool().id()));
    return launches;
  }

  /** Whether they may launch one tool that can be launched now, and why. {@code roles} as {@link #roles} has them. */
  static Launch explain(
      Snapshot snapshot, LaunchRules rules, Snapshot.User user, Set<String> roles, Snapshot.StoredTool stored,
      ToolPath path) {
    LaunchRules.Verdict verdict = rules.decide(stored.id(), path, user.id(), roles);
    Scope scope = scope(snapshot, ToolPath.toolId(stored.id()));
    try {
      return launch(snapshot, stored, scope, path, verdict);
    } catch (RuntimeException e) {
      // Only its kind, as the message could have a value in it. The others are still explained
      LOGGER.error("Tool {} can't be explained: {}", stored.id(), e.getClass().getSimpleName());
      return unreadable(scope, path, verdict, snapshot);
    }
  }

  /** Their roles, as the gateway finds them: only those that are there. */
  static Set<String> roles(Snapshot snapshot, Snapshot.User user) {
    Set<String> roles = new TreeSet<>(user.roles());
    roles.retainAll(snapshot.roles().keySet());
    return roles;
  }

  private static Launch unreadable(Scope scope, ToolPath path, LaunchRules.Verdict verdict, Snapshot snapshot) {
    return new Launch(
        scope, path, false, verdict.tier(), denial(scope, verdict), List.of(UNREADABLE),
        sources(snapshot, scope, verdict.matches()), sources(snapshot, scope, verdict.overridden()), null);
  }

  /** From the rules alone, which is why a tool that can't be used but that they allow has none. */
  static @Nullable Denial denial(Scope tool, LaunchRules.Verdict verdict) {
    if (verdict.allowed()) {
      return null;
    }
    if (verdict.tier() == null) {
      return Denial.DEFAULT;
    }
    if (verdict.tier() == LaunchRules.Tier.ALL) {
      return Denial.ALL;
    }
    String own = ToolPath.toolId(tool.id());
    return verdict.matches().stream().anyMatch(match -> match.rule().scope().equals(own))
        ? Denial.EXPLICIT
        : Denial.INHERITED;
  }

  private static List<LaunchSource> sources(Snapshot snapshot, Scope tool, List<LaunchRules.Match> matches) {
    return matches.stream()
        .map(match -> new LaunchSource(
            match.tier(), match.tier() == LaunchRules.Tier.ROLE ? match.target() : null, match.rule().decision(),
            scope(snapshot, match.rule().scope()), !match.rule().scope().equals(ToolPath.toolId(tool.id()))))
        .toList();
  }

  /** As the gateway checks it, in that order: whether it can be read, then whether it's complete, then the rules. */
  private static Launch launch(
      Snapshot snapshot, Snapshot.StoredTool stored, Scope scope, ToolPath path, LaunchRules.Verdict verdict) {
    Tool tool = snapshot.tool(stored.id());
    if (tool == null || !stored.id().equals(tool.id())) {
      return unreadable(scope, path, verdict, snapshot);
    }
    List<String> problems = problems(snapshot, tool, path);
    Snapshot.Variant variant = snapshot.variants().get(stored.id());
    Variant shown =
        variant == null
            ? null
            : new Variant(scope(snapshot, ToolPath.toolId(variant.of())),
                Objects.requireNonNull(shown(tool, CommandResolver.limits(tool))));
    return new Launch(
        scope, path, problems.isEmpty() && verdict.allowed(), verdict.tier(), denial(scope, verdict), problems,
        sources(snapshot, scope, verdict.matches()), sources(snapshot, scope, verdict.overridden()), shown);
  }

  private static List<String> problems(Snapshot snapshot, Tool tool, ToolPath path) {
    Boolean recordingOptional = Launchability.recordingOptional(snapshot, path);
    if (recordingOptional == null) {
      return List.of(NO_RECORDING_POLICY);
    }
    List<String> problems = ToolAccess.problems(tool, recordingOptional);
    return problems.isEmpty() ? Launchability.variantProblems(snapshot, tool.id(), tool) : problems;
  }

  /**
   * The tools the gateway lets them launch, by id: the rules allow it, and it can be used, as {@code ToolStore} checks.
   * None if they may not sign in. What ImportPlan and the previews compare.
   */
  static Set<String> launchable(Snapshot snapshot, Snapshot.User user, @Nullable String configuredAdmin) {
    Set<String> tools = new TreeSet<>();
    if (!Exposure.signsIn(user, configuredAdmin)) {
      return tools;
    }
    LaunchRules rules = snapshot.rules();
    Set<String> roles = roles(snapshot, user);
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      if (path != null && rules.decide(stored.id(), path, user.id(), roles).allowed() && usable(snapshot, stored, path)) {
        tools.add(stored.id());
      }
    }
    return tools;
  }

  static boolean usable(Snapshot snapshot, Snapshot.StoredTool stored, ToolPath path) {
    try {
      Tool tool = snapshot.tool(stored.id());
      return tool != null && stored.id().equals(tool.id()) && problems(snapshot, tool, path).isEmpty();
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * What each person, by certificate identity, may launch after the change and couldn't before, or the other way
   * round: their own rules and their roles', inherited or not, and whether they may sign in. Only those it changes for.
   */
  static List<PersonLaunches> changes(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    Set<String> identities = new TreeSet<>(before.users().keySet());
    identities.addAll(after.users().keySet());
    List<PersonLaunches> changes = new ArrayList<>();
    for (String identity : identities) {
      List<LaunchChange> changed = changes(before, after, identity, configuredAdmin);
      if (!changed.isEmpty()) {
        changes.add(new PersonLaunches(identity, changed));
      }
    }
    return changes;
  }

  static List<LaunchChange> changes(
      Snapshot before, Snapshot after, String identity, @Nullable String configuredAdmin) {
    Snapshot.User was = before.users().get(identity);
    Snapshot.User is = after.users().get(identity);
    Set<String> then = was == null ? Set.of() : launchable(before, was, configuredAdmin);
    Set<String> now = is == null ? Set.of() : launchable(after, is, configuredAdmin);
    Set<String> tools = new TreeSet<>(then);
    tools.addAll(now);
    List<LaunchChange> changes = new ArrayList<>();
    for (String tool : tools) {
      if (then.contains(tool) == now.contains(tool)) {
        continue;
      }
      Snapshot snapshot = now.contains(tool) || before.path(tool) == null ? after : before;
      ToolPath path = Objects.requireNonNull(snapshot.path(tool));
      Scope scope = scope(snapshot, ToolPath.toolId(tool));
      // Why it's so now: denied by default has no rule to show, and what isn't for the rules has none
      ToolPath at = after.path(tool);
      LaunchRules.@Nullable Verdict decided =
          is == null || at == null ? null : after.rules().decide(tool, at, is.id(), roles(after, is));
      Because because;
      if (now.contains(tool)) {
        because = was != null && !Exposure.signsIn(was, configuredAdmin) ? Because.ENABLED : Because.RULES;
      } else if (is == null) {
        because = Because.REMOVED;
      } else if (!Exposure.signsIn(is, configuredAdmin)) {
        because = Because.DISABLED;
      } else if (at == null) {
        because = Because.RETIRED;
      } else if (decided != null && decided.allowed()) {
        because = Because.UNUSABLE;
      } else {
        because = Because.RULES;
      }
      List<LaunchSource> sources =
          decided == null || (because != Because.RULES && because != Because.ENABLED)
              ? List.of()
              : sources(after, scope, decided.matches());
      changes.add(new LaunchChange(scope, path, now.contains(tool), because, sources));
    }
    changes.sort(Comparator.comparing((LaunchChange c) -> c.tool().name()).thenComparing(c -> c.tool().id()));
    return changes;
  }

  /** Values only of parameters the tool has, and that aren't sensitive: none if its definition can't be read. */
  static @Nullable List<ShownLimit> shown(@Nullable Tool tool, @Nullable Map<String, Limit> limits) {
    if (limits == null) {
      return null;
    }
    return limits.entrySet().stream()
        .map(
            entry -> {
              Tool.Param param =
                  tool == null
                      ? null
                      : tool.params().stream().filter(p -> p.name().equals(entry.getKey())).findFirst().orElse(null);
              Limit limit = entry.getValue();
              return param == null || param.sensitive()
                  ? new ShownLimit(entry.getKey(), true, null, null, null)
                  : new ShownLimit(entry.getKey(), false, limit.values(), limit.min(), limit.max());
            })
        .sorted(Comparator.comparing(ShownLimit::parameter))
        .toList();
  }

  /** From the id in the database. */
  static Scope scope(Snapshot snapshot, String id) {
    Snapshot.Scope stored = snapshot.scopes().get(id);
    String name = stored == null ? id : stored.name();
    boolean retired = stored != null && stored.isRetired();
    if (ToolPath.isToolId(id)) {
      String parent = stored == null ? null : stored.parent();
      ToolPath path = parent != null && ToolPath.isParentId(parent) ? ToolPath.of(parent, "", null) : null;
      return new Scope(
          Kind.TOOL, ToolPath.toolOf(id), path == null ? null : path.zone(), path == null ? null : path.system(), name,
          retired);
    }
    if (!ToolPath.isParentId(id)) {
      // Damaged
      return new Scope(Kind.ZONE, id, null, null, name, retired);
    }
    ToolPath path = ToolPath.of(id, "", null);
    return path.system() == null
        ? new Scope(Kind.ZONE, path.zone(), path.zone(), null, name, retired)
        : new Scope(Kind.SYSTEM, Objects.requireNonNull(path.system()), path.zone(), path.system(), name, retired);
  }
}
