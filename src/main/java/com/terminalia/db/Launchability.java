package com.terminalia.db;

import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Who may launch a tool now: the rules along its path allow them, and the tool can be used. The gateway's tool list and
 * launches go by this, and so do which recordings someone sees and what a change exposes, so that none of them can
 * count a tool nobody can run.
 */
final class Launchability {
  private static final Logger LOGGER = LogManager.getLogger(Launchability.class);

  private Launchability() {}

  /**
   * The tool as it can be run, or empty if nobody can: its definition can't be read, or is JSON null, its ids don't agree with where it
   * is, or it has {@link ToolAccess#problems}. The import refuses all of these, but the database may still have them.
   *
   * @param scopeId the tool's own scope, which must be {@code tool:<id>}
   * @param zoneId as the query found it from the parent: null, or not a zone, if the parent isn't one or in one
   * @param recordingOptional the zone's flag, null if it has none, as when the parent isn't a zone or a system. Read
   *     only once the path is known to be valid
   * @param log whether to say why in the log, as the gateway does; a preview, which looks at every tool, doesn't
   */
  static Optional<ToolAccess> usable(
      String id, long version, @Nullable String definition, String scopeId, String parentId, @Nullable String zoneId,
      String zoneName, @Nullable String systemName, @Nullable Boolean recordingOptional, boolean log) {
    Tool tool;
    try {
      tool = ToolStore.tool(java.util.Objects.requireNonNull(definition, "no definition"));
    } catch (RuntimeException e) {
      if (log) {
        // Only its kind, as the message could have values in it
        LOGGER.error(
            "Tool {} can't be used until it's corrected and imported again: its definition isn't valid ({})", id,
            e.getClass().getSimpleName());
      }
      return Optional.empty();
    }
    // Otherwise the settings found for one id would be looked up by another, and an exception could be missed
    if (!id.equals(tool.id()) || !scopeId.equals(ToolPath.toolId(id)) || zoneId == null
        || !ToolPath.isIn(parentId, zoneId)) {
      if (log) {
        LOGGER.error("Tool {} can't be used until it's corrected and imported again: its ids don't agree", id);
      }
      return Optional.empty();
    }
    // Only now: a parent that isn't a zone or a system has none
    if (recordingOptional == null) {
      if (log) {
        LOGGER.error("Tool {} can't be used until its zone is corrected and imported again: it has no recording policy", id);
      }
      return Optional.empty();
    }
    // Checked before anything can use the tool: not even an error message may have a value from such a one
    java.util.List<String> problems;
    try {
      problems = ToolAccess.problems(tool, recordingOptional.booleanValue());
    } catch (RuntimeException e) {
      problems = java.util.List.of(e.getClass().getSimpleName());
    }
    if (!problems.isEmpty()) {
      if (log) {
        LOGGER.error("Tool {} can't be used until it's corrected and imported again: {}", id, problems);
      }
      return Optional.empty();
    }
    ToolPath path = ToolPath.of(parentId, zoneName, systemName);
    return Optional.of(ToolStore.launchable(tool, version, path, recordingOptional.booleanValue()));
  }

  /**
   * Why the tool can't be used as what's stored says it is, empty if it can. A variant has limits, which suit its base,
   * and runs just what its base runs, and its base can be used itself and isn't a variant; any other tool has no limits.
   * Otherwise a variant whose limits were lost would run unlimited, and one whose base was retired would outlive it. The
   * import refuses all of these, but the database may still have them. Without values, which may be secret.
   *
   * @param variantOf its base's id as stored, null if it isn't a variant
   * @param base its base as it can be used on its own, null if it can't be, as when it's retired
   * @param baseIsVariant whether its base is stored as a variant itself
   */
  static List<String> variantProblems(Tool tool, @Nullable String variantOf, @Nullable Tool base, boolean baseIsVariant) {
    Map<String, Limit> limits = CommandResolver.limits(tool);
    if (variantOf == null) {
      return limits.isEmpty() ? List.of() : List.of("it has limits, but isn't a variant");
    }
    if (limits.isEmpty()) {
      return List.of("it's a variant, but narrows no parameter");
    }
    if (base == null) {
      return List.of("its base " + variantOf + " can't be used");
    }
    if (baseIsVariant || !CommandResolver.limits(base).isEmpty()) {
      return List.of("its base is a variant itself");
    }
    List<String> problems = new ArrayList<>();
    if (!Variants.runsAs(tool, base)) {
      problems.add("it doesn't run what its base runs");
    }
    if (!Variants.problems(base, limits).isEmpty()) {
      problems.add("its limits don't suit its base");
    }
    return problems;
  }

  /**
   * Of tools that can each be used on their own, by id, those that can also be used as what's stored says they are: see
   * {@link #variantProblems}. Their bases must be among them.
   *
   * @param variantOf each tool's base as stored, null for a tool that isn't a variant
   */
  static Map<String, ToolAccess> asStored(
      Map<String, ToolAccess> alone, Function<String, @Nullable String> variantOf, boolean log) {
    Map<String, ToolAccess> usable = new TreeMap<>();
    alone.forEach(
        (id, access) -> {
          String of = variantOf.apply(id);
          ToolAccess base = of == null ? null : alone.get(of);
          List<String> problems =
              variantProblems(access.tool(), of, base == null ? null : base.tool(), of != null && variantOf.apply(of) != null);
          if (problems.isEmpty()) {
            usable.put(id, access);
          } else if (log) {
            LOGGER.error("Tool {} can't be used until it's corrected and imported again: {}", id, problems);
          }
        });
    return usable;
  }

  /**
   * The snapshot's tools that can be used, by id: with a {@link Snapshot#path}, so active and in an active zone and
   * system, {@link #usable}, and {@link #asStored}. As the gateway's query finds them, but from what's stored or about
   * to be.
   */
  static Map<String, ToolAccess> usable(Snapshot snapshot) {
    Map<String, ToolAccess> alone = new TreeMap<>();
    snapshot.tools().keySet().forEach(id -> alone(snapshot, id).ifPresent(access -> alone.put(id, access)));
    return asStored(alone, id -> variantOf(snapshot, id), false);
  }

  /** Why the snapshot's tool can't be used as what's stored says it is: see {@link #variantProblems}. */
  static List<String> variantProblems(Snapshot snapshot, String id, Tool tool) {
    String of = variantOf(snapshot, id);
    Tool base = of == null ? null : alone(snapshot, of).map(ToolAccess::tool).orElse(null);
    return variantProblems(tool, of, base, of != null && variantOf(snapshot, of) != null);
  }

  private static @Nullable String variantOf(Snapshot snapshot, String id) {
    Snapshot.Variant variant = snapshot.variants().get(id);
    return variant == null ? null : variant.of();
  }

  /** The snapshot's tool if it's {@link #usable} on its own, with a {@link Snapshot#path}. */
  private static Optional<ToolAccess> alone(Snapshot snapshot, String id) {
    Snapshot.StoredTool stored = snapshot.tools().get(id);
    ToolPath path = snapshot.path(id);
    if (stored == null || path == null) {
      return Optional.empty();
    }
    return usable(
        id, stored.version(), stored.definition(), stored.scope(), path.parentId(), ToolPath.zoneId(path.zone()),
        path.zoneName(), path.systemName(), recordingOptional(snapshot, path), false);
  }

  /**
   * The tool's zone's recording policy as the gateway reads it: null if there is none, so the tool can't be used, true
   * for any stored value but 0.
   */
  static @Nullable Boolean recordingOptional(Snapshot snapshot, ToolPath path) {
    Snapshot.Scope zone = snapshot.scopes().get(ToolPath.zoneId(path.zone()));
    if (zone == null || zone.recordingOptional() == null) {
      return null;
    }
    return zone.recordingOptional() != 0;
  }

  /**
   * Of these tools, the ids of those the person may launch now.
   *
   * @param roles their assigned roles
   */
  static Set<String> launchable(LaunchRules rules, Map<String, ToolAccess> tools, String userId, Set<String> roles) {
    Set<String> launchable = new TreeSet<>();
    tools.forEach(
        (id, access) -> {
          if (rules.decide(id, access.path(), userId, roles).allowed()) {
            launchable.add(id);
          }
        });
    return launchable;
  }

  /**
   * Which recordings the user sees in the snapshot, as the gateway would find it from what's stored.
   *
   * @param usable the snapshot's {@link #usable} tools
   */
  static RecordingAccess recordings(Snapshot snapshot, Map<String, ToolAccess> usable, Snapshot.User user) {
    List<RecordingAccess.Role> roles = user.roles().stream()
        .map(id -> snapshot.roles().get(id))
        .filter(java.util.Objects::nonNull)
        .map(Snapshot.Role::recordings)
        .toList();
    return RecordingAccess.of(user.id(), roles, launchable(snapshot.rules(), usable, user.id(), user.roles()));
  }
}
