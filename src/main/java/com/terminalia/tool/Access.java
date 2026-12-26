package com.terminalia.tool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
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

  /** By the scope's id, and then by role, so that a tool needs only a few lookups. What isn't there is inherited. */
  private final Map<String, Map<String, Launch>> launches = new HashMap<>();

  /** By role, and then by the scope's id. */
  private final Map<String, Map<String, Levels>> recordings = new TreeMap<>();

  private final Set<String> places = new TreeSet<>();

  /** Zones where all users may replay their own recordings, whatever their roles say. */
  private final Set<String> ownReplay = new HashSet<>();

  public void setLaunch(String role, String scope, Launch launch) {
    launches.computeIfAbsent(scope, id -> new HashMap<>()).put(role, launch);
  }

  public void setRecordings(String role, String scope, @Nullable Level own, @Nullable Level others) {
    recordings.computeIfAbsent(role, id -> new TreeMap<>()).put(scope, new Levels(own, others));
  }

  /** The id of a zone or system. Only recordings from these are in {@link #visible}, but {@link #recordings} needs none. */
  public void addPlace(String parentId) {
    if (ToolPath.isParentId(parentId)) {
      places.add(parentId);
    }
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
      Level level = nearest(settings, own, ToolPath.toolId(toolId), parentId, zoneId);
      highest = level.compareTo(highest) > 0 ? level : highest;
    }
    return highest;
  }

  private static Level nearest(Map<String, Levels> settings, boolean own, String... scopes) {
    return Arrays.stream(scopes)
        .map(settings::get)
        .filter(Objects::nonNull)
        .map(levels -> own ? levels.own() : levels.others())
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(Level.NONE);
  }

  /**
   * Which recordings may be replayed at least: what {@link #recordings} says of each, as conditions for a query. There
   * are as many as the roles have settings, however many recordings there are.
   *
   * @param tools those of these tools, wherever they were launched
   * @param places and those from these zones and systems, by the tools that are hidden there
   */
  public record Visible(Set<String> tools, Map<Set<String>, Set<String>> places) {}

  public Visible visible(boolean own) {
    Set<String> shown = new TreeSet<>();
    // Of each role, the tools that it takes away from what it gives for their zone or system
    Map<String, Set<String>> hidden = new HashMap<>();
    recordings.forEach(
        (role, settings) ->
            settings.keySet().stream()
                .filter(ToolPath::isToolId)
                .forEach(
                    scope -> {
                      Levels levels = Objects.requireNonNull(settings.get(scope));
                      Level level = own ? levels.own() : levels.others();
                      if (level == Level.NONE) {
                        hidden.computeIfAbsent(role, id -> new TreeSet<>()).add(ToolPath.toolOf(scope));
                      } else if (level != null) {
                        shown.add(ToolPath.toolOf(scope));
                      }
                    }));
    Map<Set<String>, Set<String>> visible = new HashMap<>();
    for (String place : places) {
      String zoneId = ToolPath.zoneIdOf(place);
      // Hidden there is only what each role that gives something for the place hides
      Set<String> hiddenHere = own && ownReplay.contains(zoneId) ? new TreeSet<>() : null;
      for (Map.Entry<String, Map<String, Levels>> role : recordings.entrySet()) {
        if (nearest(role.getValue(), own, place, zoneId) != Level.NONE) {
          Set<String> hides = hidden.getOrDefault(role.getKey(), Set.of());
          if (hiddenHere == null) {
            hiddenHere = new TreeSet<>(hides);
          } else {
            hiddenHere.removeIf(tool -> !hides.contains(tool));
          }
        }
      }
      if (hiddenHere != null) {
        hiddenHere.removeAll(shown);
        visible.computeIfAbsent(hiddenHere, tools -> new TreeSet<>()).add(place);
      }
    }
    return new Visible(shown, visible);
  }

  /** Whether a role says anything about launches for one of these, also that it's not allowed. */
  public boolean hasLaunches(String... scopes) {
    return Arrays.stream(scopes).anyMatch(launches::containsKey);
  }

  /** Only for a tool that has no {@link ToolAccess#problems}. */
  public Launches launches(Tool tool, ToolPath path) {
    List<Map<String, Limit>> permissions = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    Map<String, Launch> own = launches.getOrDefault(ToolPath.toolId(tool.id()), Map.of());
    // Each role's nearest one: what's nearer takes the place of what isn't. By role, so that it's always the same order
    Map<String, Launch> nearest = new TreeMap<>();
    if (!tool.needsExplicitLaunch()) {
      nearest.putAll(launches.getOrDefault(ToolPath.zoneId(path.zone()), Map.of()));
      nearest.putAll(launches.getOrDefault(path.parentId(), Map.of()));
    }
    nearest.putAll(own);
    nearest.forEach(
        (role, found) -> {
          if (!found.allowed()) {
            return;
          }
          // One that's broken allows nothing. What it narrowed doesn't take its place
          String problem = found.limits() == null ? null : problem(tool, found.limits(), own.containsKey(role));
          if (problem == null) {
            permissions.add(found.limits() == null ? Map.of() : found.limits());
          } else {
            problems.add("role " + role + " doesn't allow it, as its limits don't suit it: " + problem);
          }
        });
    return new Launches(permissions, problems);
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
