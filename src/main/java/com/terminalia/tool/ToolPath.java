package com.terminalia.tool;

import org.jspecify.annotations.Nullable;

/**
 * Where a tool is: in a zone, and perhaps in a system there. The ids are those in the import file; {@link #parentId} and
 * the static methods give the ones in the database, which say what they are.
 */
public record ToolPath(String zone, String zoneName, @Nullable String system, @Nullable String systemName) {
  /** The zone of tools that don't have another one. It always exists. */
  public static final String GENERAL = "general";

  private static final String ZONE = "zone:";
  private static final String SYSTEM = "system:";

  public static String zoneId(String zone) {
    return ZONE + zone;
  }

  public static String systemId(String zone, String system) {
    return SYSTEM + zone + "/" + system;
  }

  public static String toolId(String tool) {
    return "tool:" + tool;
  }

  public static String parentId(String zone, @Nullable String system) {
    return system == null ? zoneId(zone) : systemId(zone, system);
  }

  /** What the tool is directly in. */
  public String parentId() {
    return parentId(zone, system);
  }

  /** The path with this {@link #parentId}. */
  public static ToolPath of(String parentId, String zoneName, @Nullable String systemName) {
    if (parentId.startsWith(ZONE)) {
      return new ToolPath(parentId.substring(ZONE.length()), zoneName, null, null);
    }
    String[] ids = parentId.substring(SYSTEM.length()).split("/", 2);
    return new ToolPath(ids[0], zoneName, ids[1], systemName);
  }
}
