package com.terminalia.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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

  /** By role, and then by the scope's id. What isn't there is inherited. */
  private final Map<String, Map<String, Launch>> launches = new TreeMap<>();

  public void setLaunch(String role, String scope, Launch launch) {
    launches.computeIfAbsent(role, id -> new TreeMap<>()).put(scope, launch);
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
