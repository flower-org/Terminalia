package com.terminalia.db;

import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.ToolAccess;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Earlier recordings of others that someone may see after a change, but not before: what an import and a save in the
 * browser count, up to {@link TerminalStore#COUNTED}, and ask to be confirmed. Any change that can do so is found the
 * same way, by comparing who may launch what, and who sees others' recordings, before and after.
 */
final class Exposure {
  private Exposure() {}

  /**
   * Conditions on recordings {@code r}, for {@link TerminalStore#count}, that together find those of others that
   * someone may see after, but not before. Each person is resolved on their own, as a direct rule can make two people
   * with the same roles differ. Those who see others' recordings of the same tools newly share a condition. Empty if
   * nobody sees more.
   *
   * <p>A recording goes by the tool it's of, with the tool's rules now, as the gateway has it. Own recordings that
   * someone sees newly aren't counted: they're theirs.
   *
   * @param configuredAdmin the identity the settings name as an admin, who may sign in even if disabled
   */
  static List<String> conditions(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    return groups(before, after, configuredAdmin).stream().map(Group::condition).toList();
  }

  /**
   * Who newly sees others' recordings that meet the condition: by user id. Each person is in one group only.
   *
   * @param condition on recordings {@code r}, as {@link #conditions} has it
   */
  record Group(String condition, Set<String> people) {}

  /** As {@link #conditions}, with who each is for: for the people a change exposes recordings to. */
  static List<Group> groups(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    Map<String, ToolAccess> usableBefore = Launchability.usable(before);
    Map<String, ToolAccess> usableAfter = Launchability.usable(after);
    // By the tools whose others' recordings they see newly, those who do
    Map<Set<String>, Set<String>> groups = new LinkedHashMap<>();
    for (Snapshot.User user : after.users().values()) {
      if (!signsIn(user, configuredAdmin)) {
        continue;
      }
      RecordingAccess now = Launchability.recordings(after, usableAfter, user);
      if (!now.kind().seesOthers() || now.tools().isEmpty()) {
        continue;
      }
      Set<String> newly = new TreeSet<>(now.tools());
      Snapshot.User old = before.users().get(user.certIdentity());
      if (old != null && signsIn(old, configuredAdmin)) {
        RecordingAccess then = Launchability.recordings(before, usableBefore, old);
        if (then.kind().seesOthers()) {
          newly.removeAll(then.tools());
        }
      }
      if (!newly.isEmpty()) {
        groups.computeIfAbsent(newly, k -> new TreeSet<>()).add(user.id());
      }
    }
    List<Group> found = new ArrayList<>();
    groups.forEach(
        (tools, people) -> {
          // Someone else's: of anyone, if there are two or more who see the same
          String others = people.size() == 1 ? " AND r.user_id NOT IN " + TerminalStore.list(people) : "";
          found.add(new Group("(" + TerminalStore.condition(tools) + others + ")", Set.copyOf(people)));
        });
    return found;
  }

  /** As {@link UserStore} has it: enabled, or the admin the settings name, if their user is there. */
  static boolean signsIn(Snapshot.User user, @Nullable String configuredAdmin) {
    return user.enabled() == 1 || user.certIdentity().equals(configuredAdmin);
  }
}
