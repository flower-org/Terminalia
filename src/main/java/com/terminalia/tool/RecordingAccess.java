package com.terminalia.tool;

import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Which recordings a person may see: recordings follow launch. On a tool they may launch now, a user sees their own
 * recordings of it, and a reviewer or admin everyone's, earlier ones included. On any other tool, retired or unusable
 * ones included, nobody sees any, owners and admins included. Seeing is the metadata, replay and both downloads.
 *
 * <p>Deleting recordings is an admin capability apart from this: it never lets anyone see one.
 */
public final class RecordingAccess {
  /** What a role makes its members, for recordings. Each sees what those before it see. */
  public enum Kind {
    USER,
    REVIEWER,
    ADMIN;

    /** A role's kind, by its two flags: admin sees what a reviewer sees, whatever its reviewer flag says. */
    public static Kind of(boolean admin, boolean reviewer) {
      return admin ? ADMIN : reviewer ? REVIEWER : USER;
    }

    /** Whether it sees others' recordings, on the tools its members may launch. */
    public boolean seesOthers() {
      return this != USER;
    }
  }

  /** One of the person's roles, as stored: its two flags. */
  public record Role(String id, boolean admin, boolean reviewer) {
    public Kind kind() {
      return Kind.of(admin, reviewer);
    }
  }

  private final String userId;
  private final Kind kind;
  private final @Nullable String kindRole;
  private final Set<String> tools;

  private RecordingAccess(String userId, Kind kind, @Nullable String kindRole, Set<String> tools) {
    this.userId = userId;
    this.kind = kind;
    this.kindRole = kindRole;
    this.tools = tools;
  }

  /**
   * What the person sees.
   *
   * @param roles their assigned roles: only these make them a reviewer or admin, never the admin the settings name
   * @param launchable the ids of the tools they may launch now, as {@code Launchability} finds them
   */
  public static RecordingAccess of(String userId, Collection<Role> roles, Collection<String> launchable) {
    // The highest kind, and of the roles that give it, the first by id, so that it's always the same one
    Role highest = roles.stream()
        .max(Comparator.comparing(Role::kind).thenComparing(Role::id, Comparator.reverseOrder()))
        .orElse(null);
    Kind kind = highest == null ? Kind.USER : highest.kind();
    String kindRole = highest == null || kind == Kind.USER ? null : highest.id();
    return new RecordingAccess(userId, kind, kindRole, Set.copyOf(new TreeSet<>(launchable)));
  }

  public String userId() {
    return userId;
  }

  public Kind kind() {
    return kind;
  }

  /** The role that makes the person a reviewer or admin, null for a user. */
  public @Nullable String kindRole() {
    return kindRole;
  }

  /** The tools they may launch now, whose recordings they see: their own, or everyone's. */
  public Set<String> tools() {
    return tools;
  }

  /** Whether they may see a recording of {@code toolId} that {@code ownerId} made. */
  public boolean sees(String ownerId, String toolId) {
    return tools.contains(toolId) && (kind.seesOthers() || Objects.equals(ownerId, userId));
  }
}
