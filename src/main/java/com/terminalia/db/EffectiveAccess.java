package com.terminalia.db;

import com.terminalia.tool.Access;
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
   * What a role's settings do for a tool.
   *
   * @param limits null if it has none
   * @param overrides for DENIED, what it takes the place of
   * @param problem for BROKEN_LIMITS, why they don't suit the tool
   */
  public record LaunchSource(
      String role, Access.Outcome outcome, Scope scope, @Nullable List<ShownLimit> limits, @Nullable Scope overrides,
      @Nullable String problem) {}

  /** Why a tool needs a permission of its own: inherited ones don't count. */
  public enum OwnPermission {
    EXPLICIT_LAUNCH,
    PODMAN
  }

  /**
   * A tool the person may launch, or that one of their roles says something about.
   *
   * @param allowed whether they may launch it
   * @param ownPermission null if what's inherited counts
   * @param problems why nobody may launch it, whatever their roles say. Without values
   * @param sources by role
   */
  public record Launch(
      Scope tool, ToolPath path, boolean allowed, @Nullable OwnPermission ownPermission, List<String> problems,
      List<LaunchSource> sources) {
    /** Whether a role allows it without limits, so that those of others don't narrow anything. */
    public boolean unlimited() {
      return sources.stream().anyMatch(s -> s.outcome() == Access.Outcome.ALLOWED && s.limits() == null);
    }
  }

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
                  person(snapshot, user, configuredAdmin), launches(snapshot, access), recordings(snapshot, user.roles(), access));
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

  /** Of tools that can be launched now, those that a role of theirs says something about. */
  private static List<Launch> launches(Snapshot snapshot, Access access) {
    List<Launch> launches = new ArrayList<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      String toolId = ToolPath.toolId(stored.id());
      // Nothing to explain where no role of theirs says anything
      if (path == null || !access.hasLaunches(ToolPath.zoneIdOf(path.parentId()), path.parentId(), toolId)) {
        continue;
      }
      Scope scope = scope(snapshot, toolId);
      try {
        launch(snapshot, access, stored, scope, path).ifPresent(launches::add);
      } catch (RuntimeException e) {
        // Only its kind, as the message could have a value in it. The others are still explained
        LOGGER.error("Tool {} can't be explained: {}", stored.id(), e.getClass().getSimpleName());
        launches.add(unreadable(scope, path));
      }
    }
    launches.sort(Comparator.comparing((Launch l) -> l.tool().name()).thenComparing(l -> l.tool().id()));
    return launches;
  }

  private static Launch unreadable(Scope scope, ToolPath path) {
    return new Launch(scope, path, false, null, List.of(UNREADABLE), List.of());
  }

  /** As the gateway checks it, in that order: whether it can be read, then whether it's complete, then the roles. */
  private static Optional<Launch> launch(
      Snapshot snapshot, Access access, Snapshot.StoredTool stored, Scope scope, ToolPath path) {
    Tool tool = snapshot.tool(stored.id());
    if (tool == null || !stored.id().equals(tool.id())) {
      return Optional.of(unreadable(scope, path));
    }
    Snapshot.Scope zone = snapshot.scopes().get(ToolPath.zoneIdOf(path.parentId()));
    List<String> problems =
        ToolAccess.problems(tool, zone != null && Integer.valueOf(1).equals(zone.recordingOptional()));
    if (ToolAccess.isIncomplete(tool)) {
      // Nothing else can be said of it: what's missing would be read
      return Optional.of(new Launch(scope, path, false, null, problems, List.of()));
    }
    Map<String, Access.Explanation> explained = access.explain(tool, path);
    if (explained.isEmpty()) {
      return Optional.empty();
    }
    List<LaunchSource> sources =
        explained.values().stream()
            .map(
                e ->
                    new LaunchSource(
                        e.role(), e.outcome(), scope(snapshot, e.scope()), shown(tool, e.limits()),
                        e.overrides() == null ? null : scope(snapshot, e.overrides()), e.problem()))
            .toList();
    boolean allowed = problems.isEmpty() && sources.stream().anyMatch(s -> s.outcome() == Access.Outcome.ALLOWED);
    OwnPermission own =
        tool.backend() == Tool.Backend.PODMAN
            ? OwnPermission.PODMAN
            : tool.needsExplicitLaunch() ? OwnPermission.EXPLICIT_LAUNCH : null;
    return Optional.of(new Launch(scope, path, allowed, own, problems, sources));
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
