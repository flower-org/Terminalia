package com.terminalia.tool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * What a user's roles let them do. In each role, the setting nearest to a tool counts: its own, then that of its system,
 * then that of its zone. Roles add up, and none can take away what another gives.
 */
public final class Access {
  /** A role's launch setting for a zone, system or tool. The limits are null if there are none; only a tool has them. */
  public record Launch(boolean allowed, @Nullable Map<String, Limit> limits) {
    public static final Launch NONE = new Launch(false, null);
    public static final Launch ALLOW = new Launch(true, null);
  }

  /**
   * The limits of each role that allows a tool, empty if it has none: a launch must fit one of them in full.
   *
   * @param problems why roles that seem to allow the tool don't
   */
  public record Launches(List<Map<String, Limit>> permissions, List<String> problems) {}

  /** What may be done with a recording. Each includes those before it. */
  public enum Level {
    NONE,
    REPLAY,
    DOWNLOAD
  }

  /** A role's settings for the user's own recordings and for others'. Null is inherited, each on its own. */
  private record Levels(@Nullable Level own, @Nullable Level others) {}

  /** By role, and then by the scope's id. What isn't there is inherited. */
  private final Map<String, Map<String, Launch>> launches = new TreeMap<>();

  private final Map<String, Map<String, Levels>> recordings = new TreeMap<>();

  /** Zones where all users may replay their own recordings, whatever their roles say. */
  private final Set<String> ownReplay = new HashSet<>();

  public void setLaunch(String role, String scope, Launch launch) {
    launches.computeIfAbsent(role, id -> new TreeMap<>()).put(scope, launch);
  }

  public void setRecordings(String role, String scope, @Nullable Level own, @Nullable Level others) {
    recordings.computeIfAbsent(role, id -> new TreeMap<>()).put(scope, new Levels(own, others));
  }

  public void setOwnReplay(String zoneId) {
    ownReplay.add(zoneId);
  }

  /**
   * The highest level a role gives, for the user's own recordings or those of others.
   *
   * @param parentId where the tool was when it was launched, as in {@link ToolPath#parentId()}. It may have moved since
   */
  public Level recordings(boolean own, String toolId, String parentId) {
    if (!ToolPath.isParentId(parentId)) {
      // Damaged in the database. It mustn't keep the user from the others
      return Level.NONE;
    }
    String zoneId = ToolPath.zoneIdOf(parentId);
    Level highest = own && ownReplay.contains(zoneId) ? Level.REPLAY : Level.NONE;
    for (Map<String, Levels> settings : recordings.values()) {
      Level nearest =
          Stream.of(ToolPath.toolId(toolId), parentId, zoneId)
              .map(settings::get)
              .filter(Objects::nonNull)
              .map(levels -> own ? levels.own() : levels.others())
              .filter(Objects::nonNull)
              .findFirst()
              .orElse(Level.NONE);
      highest = nearest.compareTo(highest) > 0 ? nearest : highest;
    }
    return highest;
  }

  /** Only for a tool that has no {@link ToolAccess#problems}. */
  public Launches launches(Tool tool, ToolPath path) {
    List<Map<String, Limit>> permissions = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    launches.forEach(
        (role, settings) -> {
          Launch own = settings.get(ToolPath.toolId(tool.id()));
          Launch found = own == null && !tool.needsExplicitLaunch() ? inherited(settings, path) : own;
          if (found == null || !found.allowed()) {
            return;
          }
          // One that's broken allows nothing. What it narrowed doesn't take its place
          String problem = found.limits() == null ? null : problem(tool, found.limits(), own != null);
          if (problem == null) {
            permissions.add(found.limits() == null ? Map.of() : found.limits());
          } else {
            problems.add("role " + role + " doesn't allow it, as its limits don't suit it: " + problem);
          }
        });
    return new Launches(permissions, problems);
  }

  private static @Nullable Launch inherited(Map<String, Launch> settings, ToolPath path) {
    Launch parent = settings.get(path.parentId());
    return parent == null ? settings.get(ToolPath.zoneId(path.zone())) : parent;
  }

  private static @Nullable String problem(Tool tool, Map<String, Limit> limits, boolean own) {
    if (!own || limits.isEmpty()) {
      return own ? "there are none" : "only a tool can have them";
    }
    for (Map.Entry<String, Limit> entry : limits.entrySet()) {
      Tool.Param param =
          tool.params().stream().filter(p -> p.name().equals(entry.getKey())).findFirst().orElse(null);
      String problem = param == null ? "the tool has no such parameter" : entry.getValue().problem(param);
      if (problem != null) {
        return entry.getKey() + ": " + problem;
      }
    }
    return null;
  }
}
