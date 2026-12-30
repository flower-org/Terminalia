package com.terminalia.db;

import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.ToolPath;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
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

  /**
   * A role's own launch rule for a zone, system or tool.
   *
   * @param retired whether it, or what it's in, is retired. Then its launch rule does nothing
   * @param problem why it can't be read: a rule that can't denies. Without values
   */
  public record Setting(
      EffectiveAccess.Scope scope, boolean retired, LaunchRules.Decision launch, @Nullable String problem) {}

  /**
   * A role, with its users and its launch rules.
   *
   * @param reviewer its flag, which says what's left if admin is taken away: an admin role sees what a reviewer sees
   */
  public record Role(
      String id, @Nullable String description, boolean admin, boolean reviewer, boolean manageTerminals,
      List<Member> members, List<Setting> settings) {
    public RecordingAccess.Kind kind() {
      return RecordingAccess.Kind.of(admin, reviewer);
    }
  }

  /**
   * What someone who has the role loses without it, with what their other roles still give. Recordings follow launch:
   * of a tool they may no longer launch, they see none, and as a user only their own.
   *
   * @param admin whether they're no longer an admin
   * @param manageTerminals whether they no longer manage all terminals
   * @param kindBefore what they are for recordings with the role, and {@code kindAfter} without
   */
  public record Loss(
      Member member, List<String> otherRoles, boolean admin, boolean manageTerminals, RecordingAccess.Kind kindBefore,
      RecordingAccess.Kind kindAfter, List<EffectiveAccess.LaunchChange> launches) {
    public boolean isEmpty() {
      return !admin && !manageTerminals && kindBefore == kindAfter && launches.isEmpty();
    }
  }

  /** What removing a role does: its memberships and all its launch rules go, also those of what's retired. */
  public record Removal(String role, List<Member> members, List<Setting> settings, List<Loss> losses) {}

  /** Every role, by id. */
  static List<Role> roles(Snapshot snapshot, @Nullable String configuredAdmin) {
    return snapshot.roles().values().stream()
        .map(
            role ->
                new Role(
                    role.id(), role.description(), role.admin() == 1, role.reviewer() == 1,
                    role.manageTerminals() == 1, members(snapshot, role.id(), configuredAdmin),
                    settings(snapshot, role.id())))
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

  /** Its launch rules, by where they are. */
  static List<Setting> settings(Snapshot snapshot, String role) {
    Map<String, String> rules = new TreeMap<>();
    snapshot.launch().forEach((scope, launch) -> {
      String decision = launch.roles().get(role);
      if (decision != null) {
        rules.put(scope, decision);
      }
    });
    return rules.entrySet().stream()
        .map(rule -> setting(snapshot, rule.getKey(), rule.getValue()))
        .sorted(
            Comparator.comparing((Setting s) -> String.valueOf(s.scope().zone()))
                .thenComparing(s -> s.scope().kind())
                .thenComparing(s -> String.valueOf(s.scope().system()))
                .thenComparing(s -> s.scope().id()))
        .toList();
  }

  private static Setting setting(Snapshot snapshot, String scope, String rule) {
    boolean valid = rule.equals("ALLOW") || rule.equals("DENY");
    // As the gateway reads it
    return new Setting(
        EffectiveAccess.scope(snapshot, scope), retired(snapshot, scope),
        valid ? LaunchRules.Decision.valueOf(rule) : LaunchRules.Decision.DENY,
        valid ? null : "its launch rule isn't valid, so it denies");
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
   * What removing {@code role} from {@code before} changes for each of its users: what they lose, compared with what
   * their other roles still give, and for launches what they gain as well, as a Deny of the role goes.
   */
  static Removal removal(Snapshot before, Snapshot after, String role, @Nullable String configuredAdmin) {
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
              was.person().manageTerminals() && !is.person().manageTerminals(), was.person().kind(),
              is.person().kind(), EffectiveAccess.changes(before, after, member.certIdentity(), configuredAdmin)));
    }
    return new Removal(role, members, settings(before, role), losses);
  }

}
