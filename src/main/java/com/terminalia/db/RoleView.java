package com.terminalia.db;

import com.terminalia.tool.Access;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Roles, for admins: who has each, and what it allows, as stored; and what removing one takes away from those who have
 * it, as {@link EffectiveAccess} works it out with and without it. Never with a definition, nor a value of a sensitive
 * parameter.
 */
public final class RoleView {
  private RoleView() {}

  /** Someone who has a role. */
  public record Member(String id, String certIdentity, String displayName, boolean signsIn) {}

  /** A role's launch setting, as stored. */
  public enum Launch {
    ALLOW,
    NONE
  }

  /**
   * A role's own settings for a zone, system or tool. Null is inherited.
   *
   * @param retired whether it, or what it's in, is retired. Then its launch setting does nothing, but its settings for
   *     recordings still count for those launched before
   * @param limits null if it has none
   * @param problem why some of it can't be read, so that it allows nothing. Without values
   */
  public record Setting(
      EffectiveAccess.Scope scope, boolean retired, @Nullable Launch launch,
      @Nullable List<EffectiveAccess.ShownLimit> limits, Access.@Nullable Level own, Access.@Nullable Level others,
      @Nullable String problem) {}

  /** A role, with its users and its settings. */
  public record Role(
      String id, @Nullable String description, boolean admin, boolean manageTerminals, List<Member> members,
      List<Setting> settings) {}

  /**
   * A tool someone can't launch any more, or only within narrower limits.
   *
   * @param path where it is now
   * @param all whether they can't launch it at all then
   * @param limits the removed role's, which may have allowed more than what's left: null if it had none
   * @param remaining what still allows it, with those limits
   */
  public record LostLaunch(
      EffectiveAccess.Scope tool, ToolPath path, boolean all, @Nullable List<EffectiveAccess.ShownLimit> limits,
      List<EffectiveAccess.LaunchSource> remaining) {}

  /**
   * Recordings that someone may see less of: of the tools of a zone or system that have no exception, or of a tool
   * launched in one.
   *
   * @param path the zone or system: for a tool, where those recordings were launched, which may not be where it is now
   */
  public record LostRecordings(
      EffectiveAccess.Scope scope, @Nullable ToolPath path, Access.Level ownBefore, Access.Level ownAfter,
      Access.Level othersBefore, Access.Level othersAfter) {}

  /**
   * What someone who has the role loses without it, with what their other roles still give.
   *
   * @param admin whether they're no longer an admin
   * @param manageTerminals whether they no longer manage all terminals
   */
  public record Loss(
      Member member, List<String> otherRoles, boolean admin, boolean manageTerminals, List<LostLaunch> launches,
      List<LostRecordings> recordings) {
    public boolean isEmpty() {
      return !admin && !manageTerminals && launches.isEmpty() && recordings.isEmpty();
    }
  }

  /** What removing a role does: its memberships and all its settings go, also those kept for what's retired. */
  public record Removal(String role, List<Member> members, List<Setting> settings, List<Loss> losses) {}

  /** Every role, by id. */
  static List<Role> roles(Snapshot snapshot, @Nullable String configuredAdmin) {
    return snapshot.roles().values().stream()
        .map(
            role ->
                new Role(
                    role.id(), role.description(), role.admin() == 1, role.manageTerminals() == 1,
                    members(snapshot, role.id(), configuredAdmin), settings(snapshot, role.id())))
        .toList();
  }

  private static List<Member> members(Snapshot snapshot, String role, @Nullable String configuredAdmin) {
    return snapshot.users().values().stream()
        .filter(user -> user.roles().contains(role))
        .map(user -> member(user, configuredAdmin))
        .sorted(Comparator.comparing(Member::displayName).thenComparing(Member::certIdentity))
        .toList();
  }

  private static Member member(Snapshot.User user, @Nullable String configuredAdmin) {
    return new Member(user.id(), user.certIdentity(), user.displayName(), Exposure.signsIn(user, configuredAdmin));
  }

  static List<Setting> settings(Snapshot snapshot, String role) {
    return snapshot.permissions().stream()
        .filter(p -> p.role().equals(role))
        .map(p -> setting(snapshot, p))
        .sorted(
            Comparator.comparing((Setting s) -> String.valueOf(s.scope().zone()))
                .thenComparing(s -> s.scope().kind())
                .thenComparing(s -> String.valueOf(s.scope().system()))
                .thenComparing(s -> s.scope().id()))
        .toList();
  }

  private static Setting setting(Snapshot snapshot, Snapshot.Permission p) {
    List<String> problems = new ArrayList<>();
    Launch launch = null;
    if (p.launch() != null) {
      try {
        launch = Launch.valueOf(p.launch());
      } catch (IllegalArgumentException e) {
        problems.add("its launch setting isn't valid");
      }
    }
    List<EffectiveAccess.ShownLimit> limits = null;
    if (p.limits() != null) {
      try {
        Tool tool = ToolPath.isToolId(p.scope()) ? snapshot.tool(ToolPath.toolOf(p.scope())) : null;
        limits = EffectiveAccess.shown(tool, ToolStore.limits(p.limits()));
      } catch (RuntimeException e) {
        // Without the reason, which could have a value in it
        problems.add("its limits can't be read");
      }
    }
    Access.Level own = level(p.own(), problems);
    Access.Level others = level(p.others(), problems);
    return new Setting(
        EffectiveAccess.scope(snapshot, p.scope()), retired(snapshot, p.scope()), launch, limits, own, others,
        problems.isEmpty() ? null : String.join(", ", problems));
  }

  private static Access.@Nullable Level level(@Nullable String stored, List<String> problems) {
    if (stored == null) {
      return null;
    }
    try {
      return Access.Level.valueOf(stored);
    } catch (IllegalArgumentException e) {
      if (!problems.contains("a recording setting isn't valid")) {
        problems.add("a recording setting isn't valid");
      }
      return Access.Level.NONE;
    }
  }

  /** Whether it, or what it's in, is retired, or isn't there. */
  private static boolean retired(Snapshot snapshot, String scopeId) {
    Set<String> seen = new HashSet<>();
    for (String id = scopeId; id != null && seen.add(id); ) {
      Snapshot.Scope scope = snapshot.scopes().get(id);
      if (scope == null || scope.isRetired()) {
        return true;
      }
      id = scope.parent();
    }
    return false;
  }

  /**
   * What removing {@code role} from {@code before} takes away: from each of its users, compared with what their other
   * roles still give, also where another role allows a tool only within narrower limits.
   *
   * @param launchPaths each tool and where it was launched, as in its recordings: those are compared as the gateway
   *     would check them, also of a tool that has moved since
   */
  static Removal removal(
      Snapshot before, Snapshot after, String role, @Nullable String configuredAdmin, Set<List<String>> launchPaths) {
    List<Member> members = members(before, role, configuredAdmin);
    List<Loss> losses = new ArrayList<>();
    for (Member member : members) {
      EffectiveAccess.Details was = EffectiveAccess.of(before, member.id(), configuredAdmin).orElseThrow();
      EffectiveAccess.Details is = EffectiveAccess.of(after, member.id(), configuredAdmin).orElseThrow();
      Snapshot.User user = Objects.requireNonNull(before.users().get(member.certIdentity()));
      Set<String> others = new java.util.TreeSet<>(user.roles());
      others.remove(role);
      losses.add(
          new Loss(
              member, List.copyOf(others), was.person().admin() && !is.person().admin(),
              was.person().manageTerminals() && !is.person().manageTerminals(),
              launches(before, after, user, role, was, is), recordings(before, after, user, role, launchPaths)));
    }
    return new Removal(role, members, settings(before, role), losses);
  }

  private static List<LostLaunch> launches(
      Snapshot before, Snapshot after, Snapshot.User user, String role, EffectiveAccess.Details was,
      EffectiveAccess.Details is) {
    Map<String, EffectiveAccess.Launch> now = new TreeMap<>();
    is.launches().forEach(l -> now.put(l.tool().id(), l));
    Set<String> others = new HashSet<>(user.roles());
    others.remove(role);
    Access withRole = before.access(user.roles());
    Access without = after.access(others);
    List<LostLaunch> lost = new ArrayList<>();
    for (EffectiveAccess.Launch launch : was.launches()) {
      if (!launch.allowed()) {
        continue;
      }
      EffectiveAccess.Launch then = now.get(launch.tool().id());
      Tool tool = before.tool(launch.tool().id());
      if (then == null || !then.allowed()) {
        lost.add(new LostLaunch(launch.tool(), launch.path(), true, limits(launch, role), then == null ? List.of() : then.sources()));
        continue;
      }
      if (tool == null) {
        continue;
      }
      Access.Explanation removed = withRole.explain(tool, launch.path()).get(role);
      if (removed == null || removed.outcome() != Access.Outcome.ALLOWED) {
        continue;
      }
      boolean covered =
          without.explain(tool, launch.path()).values().stream()
              .anyMatch(e -> e.outcome() == Access.Outcome.ALLOWED && covers(e.limits(), removed.limits()));
      if (!covered) {
        lost.add(
            new LostLaunch(
                launch.tool(), launch.path(), false, limits(launch, role),
                then.sources().stream().filter(s -> s.outcome() == Access.Outcome.ALLOWED).toList()));
      }
    }
    return lost;
  }

  /** The removed role's, as shown. */
  private static @Nullable List<EffectiveAccess.ShownLimit> limits(EffectiveAccess.Launch launch, String role) {
    return launch.sources().stream()
        .filter(s -> s.role().equals(role) && s.outcome() == Access.Outcome.ALLOWED)
        .findFirst()
        .map(EffectiveAccess.LaunchSource::limits)
        .orElse(null);
  }

  /**
   * Whether limits {@code wider} allow all that {@code narrower} do, as far as that can be told for each parameter on
   * its own. Where it can't, they don't: what may be lost is shown rather than left out.
   */
  static boolean covers(@Nullable Map<String, Limit> wider, @Nullable Map<String, Limit> narrower) {
    if (wider == null) {
      return true;
    }
    if (narrower == null) {
      return false;
    }
    for (Map.Entry<String, Limit> entry : wider.entrySet()) {
      Limit narrow = narrower.get(entry.getKey());
      if (narrow == null || !within(narrow, entry.getValue())) {
        return false;
      }
    }
    return true;
  }

  private static boolean within(Limit narrow, Limit wide) {
    return (wide.values() == null || (narrow.values() != null && wide.values().containsAll(narrow.values())))
        && (wide.min() == null || (narrow.min() != null && atLeast(narrow.min(), wide.min())))
        && (wide.max() == null || (narrow.max() != null && atLeast(wide.max(), narrow.max())));
  }

  private static boolean atLeast(BigDecimal a, BigDecimal b) {
    return a.compareTo(b) >= 0;
  }

  /**
   * Where they may see less, of their own recordings or of others', as {@link Access#recordings} decides for each
   * recording by its tool and where it was launched: for each zone and system, also retired, what it gives its tools that
   * have no exception; and for each tool one of their roles has an exception for, wherever its recordings were launched,
   * and where it is now.
   */
  private static List<LostRecordings> recordings(
      Snapshot before, Snapshot after, Snapshot.User user, String role, Set<List<String>> launchPaths) {
    Set<String> others = new HashSet<>(user.roles());
    others.remove(role);
    Access then = before.access(user.roles());
    Access now = after.access(others);
    List<LostRecordings> lost = new ArrayList<>();
    for (Snapshot.Scope scope : before.scopes().values()) {
      boolean place = scope.kind().equals("ZONE") || scope.kind().equals("SYSTEM");
      if (place && ToolPath.isParentId(scope.id())) {
        compare(before, then, now, null, scope.id()).ifPresent(lost::add);
      }
    }
    Set<String> excepted = new java.util.TreeSet<>();
    for (Snapshot.Permission p : before.permissions()) {
      if (user.roles().contains(p.role()) && ToolPath.isToolId(p.scope()) && (p.own() != null || p.others() != null)) {
        excepted.add(ToolPath.toolOf(p.scope()));
      }
    }
    for (String tool : excepted) {
      Set<String> parents = new java.util.TreeSet<>();
      launchPaths.stream().filter(path -> path.get(0).equals(tool)).forEach(path -> parents.add(path.get(1)));
      Snapshot.Scope scope = before.scopes().get(ToolPath.toolId(tool));
      if (scope != null && scope.parent() != null) {
        parents.add(scope.parent());
      }
      for (String parent : parents) {
        if (ToolPath.isParentId(parent)) {
          compare(before, then, now, tool, parent).ifPresent(lost::add);
        }
      }
    }
    return lost;
  }

  /** For a tool launched there, or with none for what a zone or system gives its tools that have no exception. */
  private static java.util.Optional<LostRecordings> compare(
      Snapshot snapshot, Access then, Access now, @Nullable String tool, String parent) {
    Access.Level ownBefore = level(then, true, tool, parent);
    Access.Level ownAfter = level(now, true, tool, parent);
    Access.Level othersBefore = level(then, false, tool, parent);
    Access.Level othersAfter = level(now, false, tool, parent);
    if (ownAfter.compareTo(ownBefore) >= 0 && othersAfter.compareTo(othersBefore) >= 0) {
      return java.util.Optional.empty();
    }
    String zone = ToolPath.zoneIdOf(parent);
    ToolPath path = ToolPath.of(parent, name(snapshot, zone), parent.equals(zone) ? null : name(snapshot, parent));
    EffectiveAccess.Scope scope = EffectiveAccess.scope(snapshot, tool == null ? parent : ToolPath.toolId(tool));
    return java.util.Optional.of(new LostRecordings(scope, path, ownBefore, ownAfter, othersBefore, othersAfter));
  }

  private static Access.Level level(Access access, boolean own, @Nullable String tool, String parent) {
    return access.explainRecordings(own, tool, parent).stream()
        .map(Access.RecordingSource::level)
        .max(Comparator.naturalOrder())
        .orElse(Access.Level.NONE);
  }

  private static String name(Snapshot snapshot, String id) {
    Snapshot.Scope scope = snapshot.scopes().get(id);
    return scope == null ? id : scope.name();
  }
}
