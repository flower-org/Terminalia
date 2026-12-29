package com.terminalia.db;

import com.terminalia.tool.Access;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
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

  private EffectiveAccess() {}

  /**
   * Someone, and what makes them an admin or lets them manage all terminals.
   *
   * @param signsIn whether they may sign in: enabled, or the admin the settings name, whose user is there
   * @param recoveryAdmin whether the settings name them as the admin, who always is one and may always sign in
   * @param adminRoles their roles that make them an admin
   * @param manageRoles their roles that let them manage all terminals, which being an admin doesn't
   */
  public record Person(
      String id, String certIdentity, String displayName, boolean enabled, List<String> roles, boolean signsIn,
      boolean recoveryAdmin, List<String> adminRoles, List<String> manageRoles) {
    public boolean admin() {
      return recoveryAdmin || !adminRoles.isEmpty();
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
   * A launch rule that decided for the person.
   *
   * @param role for a role's rule, its id; null for the person's own, or for all
   * @param scope the zone, system or tool that has it
   * @param inherited whether that's further out than the tool
   */
  public record LaunchSource(
      LaunchRules.Tier tier, @Nullable String role, LaunchRules.Decision decision, Scope scope, boolean inherited) {}

  /** A variant's base, and what it narrows the base's parameters to. */
  public record Variant(Scope base, List<ShownLimit> limits) {}

  /**
   * A tool the person may launch, or that their own rule or one of their roles' denies them.
   *
   * @param allowed whether they may launch it: the rules allow it, and nothing keeps everyone from it
   * @param decidedBy the tier whose rules decided; null if none had one for them, so that it's denied
   * @param problems why nobody may launch it, whatever the rules say. Without values
   * @param sources the rules that decided: their own, or each of their roles' that did, or the one for all
   * @param variant null unless it's a variant
   */
  public record Launch(
      Scope tool, ToolPath path, boolean allowed, LaunchRules.@Nullable Tier decidedBy, List<String> problems,
      List<LaunchSource> sources, @Nullable Variant variant) {}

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

  /** What gives a level for recordings, or takes it away. A role of null is the zone's default for one's own. */
  public record RecordingSource(@Nullable String role, Scope scope, Access.Level level, @Nullable Scope overrides) {}

  /** A role's own setting for a tool's recordings. Null is inherited. */
  public record ToolSetting(String role, Access.@Nullable Level own, Access.@Nullable Level others) {}

  /**
   * Recordings of a zone, system or tool: the person's own, and others'.
   *
   * @param path for a tool, where it is now. The levels are of recordings launched there: its settings count wherever
   *     one was launched, but what it inherits goes by that place. Null if it's damaged
   * @param settings for a tool, its roles' settings for it, which stay while it's retired
   */
  public record Recordings(
      Scope scope, @Nullable ToolPath path, Access.Level own, Access.Level others, List<RecordingSource> ownSources,
      List<RecordingSource> othersSources, List<ToolSetting> settings) {}

  /** Of someone in the snapshot. */
  public record Details(Person person, List<Launch> launches, List<Recordings> recordings) {}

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
            user -> {
              Access access = snapshot.access(user.roles());
              return new Details(
                  person(snapshot, user, configuredAdmin), launches(snapshot, user),
                  recordings(snapshot, user.roles(), access));
            });
  }

  /** As {@link UserStore#byIdentity} has it. */
  private static Person person(Snapshot snapshot, Snapshot.User user, @Nullable String configuredAdmin) {
    boolean recovery = user.certIdentity().equals(configuredAdmin);
    List<String> roles = user.roles().stream().sorted().toList();
    return new Person(
        user.id(), user.certIdentity(), user.displayName(), user.enabled() == 1, roles, user.enabled() == 1 || recovery,
        recovery,
        roles.stream().filter(id -> role(snapshot, id).map(r -> r.admin() == 1).orElse(false)).toList(),
        roles.stream().filter(id -> role(snapshot, id).map(r -> r.manageTerminals() == 1).orElse(false)).toList());
  }

  private static Optional<Snapshot.Role> role(Snapshot snapshot, String id) {
    return Optional.ofNullable(snapshot.roles().get(id));
  }

  /**
   * Of tools that can be launched now, those they may launch, and those their own rule or their roles' deny them. Not
   * those that only the rule for all, or no rule, keeps from them: that's the same for everyone.
   */
  private static List<Launch> launches(Snapshot snapshot, Snapshot.User user) {
    LaunchRules rules = snapshot.rules();
    Set<String> roles = roles(snapshot, user);
    List<Launch> launches = new ArrayList<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      if (path == null) {
        continue;
      }
      LaunchRules.Verdict verdict = rules.decide(stored.id(), path, user.id(), roles);
      if (!verdict.allowed() && (verdict.tier() == null || verdict.tier() == LaunchRules.Tier.ALL)) {
        continue;
      }
      Scope scope = scope(snapshot, ToolPath.toolId(stored.id()));
      try {
        launches.add(launch(snapshot, stored, scope, path, verdict));
      } catch (RuntimeException e) {
        // Only its kind, as the message could have a value in it. The others are still explained
        LOGGER.error("Tool {} can't be explained: {}", stored.id(), e.getClass().getSimpleName());
        launches.add(unreadable(scope, path, verdict, snapshot));
      }
    }
    launches.sort(Comparator.comparing((Launch l) -> l.tool().name()).thenComparing(l -> l.tool().id()));
    return launches;
  }

  /** Their roles, as the gateway finds them: only those that are there. */
  private static Set<String> roles(Snapshot snapshot, Snapshot.User user) {
    Set<String> roles = new TreeSet<>(user.roles());
    roles.retainAll(snapshot.roles().keySet());
    return roles;
  }

  private static Launch unreadable(Scope scope, ToolPath path, LaunchRules.Verdict verdict, Snapshot snapshot) {
    return new Launch(scope, path, false, verdict.tier(), List.of(UNREADABLE), sources(snapshot, scope, verdict), null);
  }

  private static List<LaunchSource> sources(Snapshot snapshot, Scope tool, LaunchRules.Verdict verdict) {
    return verdict.matches().stream()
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
        scope, path, problems.isEmpty() && verdict.allowed(), verdict.tier(), problems,
        sources(snapshot, scope, verdict), shown);
  }

  private static List<String> problems(Snapshot snapshot, Tool tool, ToolPath path) {
    Snapshot.Scope zone = snapshot.scopes().get(ToolPath.zoneIdOf(path.parentId()));
    return ToolAccess.problems(tool, zone != null && Integer.valueOf(1).equals(zone.recordingOptional()));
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

  private static boolean usable(Snapshot snapshot, Snapshot.StoredTool stored, ToolPath path) {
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
              : sources(after, scope, decided);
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

  /**
   * Each zone and system, also retired, where something gives a level, or takes it away; and each tool, also retired, that
   * one of their roles has a setting for, as it's the tool's setting that counts wherever it was launched.
   */
  private static List<Recordings> recordings(Snapshot snapshot, Set<String> roles, Access access) {
    List<Recordings> recordings = new ArrayList<>();
    for (Snapshot.Scope scope : snapshot.scopes().values()) {
      boolean place = scope.kind().equals("ZONE") || scope.kind().equals("SYSTEM");
      if (place && ToolPath.isParentId(scope.id())) {
        add(recordings, snapshot, access, scope(snapshot, scope.id()), null, null, scope.id());
      } else if (scope.kind().equals("TOOL") && ToolPath.isToolId(scope.id())) {
        List<ToolSetting> settings = settings(snapshot, roles, scope.id());
        if (settings.isEmpty()) {
          continue;
        }
        String parent = scope.parent();
        if (parent != null && ToolPath.isParentId(parent)) {
          String zone = ToolPath.zoneIdOf(parent);
          ToolPath path =
              ToolPath.of(parent, name(snapshot, zone), parent.equals(zone) ? null : name(snapshot, parent));
          add(recordings, snapshot, access, scope(snapshot, scope.id()), path, ToolPath.toolOf(scope.id()), parent, settings);
        } else {
          // Damaged: its settings still count, wherever it was launched
          recordings.add(
              new Recordings(
                  scope(snapshot, scope.id()), null, Access.Level.NONE, Access.Level.NONE, List.of(), List.of(),
                  settings));
        }
      }
    }
    recordings.sort(
        Comparator.comparing((Recordings r) -> String.valueOf(r.scope().zone()))
            .thenComparing(r -> r.scope().kind())
            .thenComparing(r -> String.valueOf(r.scope().system()))
            .thenComparing(r -> r.scope().id()));
    return recordings;
  }

  private static void add(
      List<Recordings> recordings, Snapshot snapshot, Access access, Scope scope, @Nullable ToolPath path,
      @Nullable String toolId, String parentId) {
    add(recordings, snapshot, access, scope, path, toolId, parentId, List.of());
  }

  private static void add(
      List<Recordings> recordings, Snapshot snapshot, Access access, Scope scope, @Nullable ToolPath path,
      @Nullable String toolId, String parentId, List<ToolSetting> settings) {
    List<RecordingSource> own = sources(snapshot, access.explainRecordings(true, toolId, parentId));
    List<RecordingSource> others = sources(snapshot, access.explainRecordings(false, toolId, parentId));
    if (own.isEmpty() && others.isEmpty() && settings.isEmpty()) {
      return;
    }
    recordings.add(new Recordings(scope, path, highest(own), highest(others), own, others, settings));
  }

  private static List<RecordingSource> sources(Snapshot snapshot, List<Access.RecordingSource> sources) {
    return sources.stream()
        .map(
            s ->
                new RecordingSource(
                    s.role(), scope(snapshot, s.scope()), s.level(),
                    s.overrides() == null ? null : scope(snapshot, s.overrides())))
        .toList();
  }

  private static Access.Level highest(List<RecordingSource> sources) {
    return sources.stream().map(RecordingSource::level).max(Comparator.naturalOrder()).orElse(Access.Level.NONE);
  }

  private static List<ToolSetting> settings(Snapshot snapshot, Set<String> roles, String scope) {
    return snapshot.permissions().stream()
        .filter(p -> p.scope().equals(scope) && roles.contains(p.role()) && (p.own() != null || p.others() != null))
        .map(
            p ->
                new ToolSetting(
                    p.role(), ToolStore.level(p.role(), scope, p.own()), ToolStore.level(p.role(), scope, p.others())))
        .sorted(Comparator.comparing(ToolSetting::role))
        .toList();
  }

  private static String name(Snapshot snapshot, String id) {
    Snapshot.Scope scope = snapshot.scopes().get(id);
    return scope == null ? id : scope.name();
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
