package com.terminalia.db;

import com.terminalia.tool.Access;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Recordings of others that someone may replay or download after a change, but not before: what an import and a save in
 * the browser count, up to {@link TerminalStore#COUNTED}, and ask to be confirmed.
 */
final class Exposure {
  private Exposure() {}

  /**
   * Conditions on recordings {@code r}, for {@link TerminalStore#count}, that together find those of others that
   * someone may replay or download after, but not before: by where they were launched, as rights are. People with the
   * same roles before and after share one; it's left out if that doesn't change what they may see. Empty if nobody may
   * see more.
   *
   * @param configuredAdmin the identity the settings name as an admin, who may sign in even if disabled
   */
  static List<String> conditions(Snapshot before, Snapshot after, @Nullable String configuredAdmin) {
    // By the roles before (null if the person couldn't sign in) and after, those who may sign in
    Map<List<@Nullable Set<String>>, Set<String>> groups = new LinkedHashMap<>();
    for (Snapshot.User user : after.users().values()) {
      if (!signsIn(user, configuredAdmin)) {
        continue;
      }
      Snapshot.User old = before.users().get(user.certIdentity());
      Set<String> was = old == null || !signsIn(old, configuredAdmin) ? null : old.roles();
      List<@Nullable Set<String>> key = new ArrayList<>();
      key.add(was);
      key.add(user.roles());
      groups.computeIfAbsent(key, k -> new TreeSet<>()).add(user.id());
    }
    List<String> conditions = new ArrayList<>();
    groups.forEach(
        (key, people) -> {
          Set<String> was = key.get(0);
          Access now = after.access(Objects.requireNonNull(key.get(1)));
          Optional<Access> then = Optional.ofNullable(was).map(roles -> before.access(roles));
          for (Access.Level level : List.of(Access.Level.REPLAY, Access.Level.DOWNLOAD)) {
            String is = TerminalStore.condition(now.visible(false, level));
            String had = then.map(access -> TerminalStore.condition(access.visible(false, level))).orElse("(1 = 0)");
            if (is.equals(had) || is.equals("(1 = 0)")) {
              continue;
            }
            // Someone else's: of anyone, if there are two or more who see the same
            String others = people.size() == 1 ? " AND r.user_id NOT IN " + TerminalStore.list(people) : "";
            conditions.add("(" + is + " AND NOT " + had + others + ")");
          }
        });
    return conditions;
  }

  /** As {@link UserStore} has it: enabled, or the admin the settings name, if their user is there. */
  static boolean signsIn(Snapshot.User user, @Nullable String configuredAdmin) {
    return user.enabled() == 1 || user.certIdentity().equals(configuredAdmin);
  }
}
