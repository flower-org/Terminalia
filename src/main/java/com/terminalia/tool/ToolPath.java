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
  private static final String TOOL = "tool:";

  public static String zoneId(String zone) {
    return ZONE + zone;
  }

  public static String systemId(String zone, String system) {
    return SYSTEM + zone + "/" + system;
  }

  public static String toolId(String tool) {
    return TOOL + tool;
  }

  public static boolean isToolId(String id) {
    return id.startsWith(TOOL);
  }

  /** The other way round: the id in the import file. */
  public static String toolOf(String id) {
    return id.substring(TOOL.length());
  }

  public static String parentId(String zone, @Nullable String system) {
    return system == null ? zoneId(zone) : systemId(zone, system);
  }

  /** Whether that's the id of a zone or system, as {@link #of} needs. */
  public static boolean isParentId(String id) {
    return id.startsWith(ZONE) || (id.startsWith(SYSTEM) && id.indexOf('/') > 0);
  }

  /** Whether that's the id of the zone itself, or of a system in it. */
  public static boolean isIn(String parentId, String zoneId) {
    return zoneId.startsWith(ZONE)
        && (parentId.equals(zoneId) || parentId.startsWith(systemId(zoneId.substring(ZONE.length()), "")));
  }

  /** The id of the zone that this zone or system belongs to: the zone's own, or that of the system's. */
  public static String zoneIdOf(String parentId) {
    return zoneId(of(parentId, "", null).zone());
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
