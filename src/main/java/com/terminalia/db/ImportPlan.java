package com.terminalia.db;

import com.terminalia.db.Configuration.Change;
import com.terminalia.db.Configuration.Item;
import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Snapshot.Permission;
import com.terminalia.tool.Access;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * What importing a file would do, worked out the same way for a preview and for the import itself: whether it may, what
 * it changes, and what that means for who may do what. It reads nothing; only {@link #exposure} needs a query.
 */
public final class ImportPlan {
  /** What the import does. */
  public enum Verdict {
    /** Nothing: it changes nothing, whatever its revision. */
    CURRENT,
    APPLY,
    /** Nothing, for the {@link #problems}. */
    REFUSED
  }

  /** Of a list of ids in the report. The rest is counted. */
  private static final int NAMED = 20;
  private static final String EXCEPTIONS_REMOVED = "Exceptions removed, so it's inherited now";
  private static final String PERMISSIONS_KEPT =
      "Permissions kept for newly retired scopes";
  /** Sections that are never cut short. */
  private static final Set<String> UNLISTED = Set.of(EXCEPTIONS_REMOVED, PERMISSIONS_KEPT);

  private static final String RECONCILE =
      " Export the configuration (export FILE), carry your changes over to that file, look at what they do with"
          + " import FILE --preview, and import it";

  private final ImportFile file;
  private final Configuration.State current;
  private final Snapshot before;
  private final Snapshot after;
  private final List<Change> changes;
  private final List<String> problems;
  private final Verdict verdict;

  private ImportPlan(
      ImportFile file, Configuration.State current, Snapshot before, Snapshot after, List<Change> changes,
      List<String> problems, Verdict verdict) {
    this.file = file;
    this.current = current;
    this.before = before;
    this.after = after;
    this.changes = changes;
    this.problems = problems;
    this.verdict = verdict;
  }

  /**
   * Checks, in this order: that the result is valid; that it changes something, or there's nothing to do, even for an
   * old file or one without a revision; that the configuration has never been changed, and takes a file from anywhere;
   * and otherwise that the file's revision is the current one, or that it has none and nothing was ever changed in the
   * browser.
   *
   * @param current the configuration's revision and flag, read with {@code before}
   * @param expected the revision the file was made for, if not the one it has
   */
  static ImportPlan of(
      Configuration.State current, Snapshot before, ImportFile file, @Nullable Revision expected) {
    List<String> problems = new ArrayList<>(movedToOtherZones(file, before.scopes()));
    // Only if it's so already: that's how an export has them
    file.disabledAdmin()
        .filter(
            admin -> {
              Snapshot.User stored = before.users().get(admin.certIdentity());
              return stored == null || stored.enabled() != 0;
            })
        .ifPresent(
            admin ->
                problems.add(
                    "user " + admin.certIdentity() + " can't be disabled, as the settings name them as an admin"
                        + " (terminalia.identity.admin). Change that first"));
    Snapshot after = before.replacedBy(file);
    List<Change> changes = Configuration.changes(before.items(), after.items());
    String revision = expected != null ? expected.toString() : file.revision();
    Verdict verdict;
    if (!problems.isEmpty()) {
      verdict = Verdict.REFUSED;
    } else if (changes.isEmpty()) {
      verdict = Verdict.CURRENT;
    } else if (current.revision().number() == 0) {
      verdict = Verdict.APPLY;
    } else if (revision != null) {
      verdict = revision.equals(current.revision().toString()) ? Verdict.APPLY : Verdict.REFUSED;
      if (verdict == Verdict.REFUSED) {
        problems.add(
            "the configuration has changed since revision " + revision + ". It's now " + current.revision()
                + ", and importing the file would undo what has changed." + RECONCILE);
      }
    } else if (current.adminEdited()) {
      verdict = Verdict.REFUSED;
      problems.add(
          "the file has no revision, and the configuration has been changed in the browser, so importing it could"
              + " undo that." + RECONCILE);
    } else {
      verdict = Verdict.APPLY;
    }
    return new ImportPlan(file, current, before, after, changes, List.copyOf(problems), verdict);
  }

  /** Against a database that has no tables yet, as an import would create them. Reads nothing. */
  public static ImportPlan ofEmpty(ImportFile file) {
    return of(new Configuration.State(new Revision(0, ""), false), Snapshot.EMPTY, file, null);
  }

  public Verdict verdict() {
    return verdict;
  }

  /** Why it's {@link Verdict#REFUSED}. */
  public List<String> problems() {
    return problems;
  }

  /** What it's compared with. */
  public Revision revision() {
    return current.revision();
  }

  Snapshot before() {
    return before;
  }

  Snapshot after() {
    return after;
  }

  List<Change> changes() {
    return changes;
  }

  /** Its recordings would then belong to two zones, whose users have different rights. */
  private static List<String> movedToOtherZones(ImportFile file, Map<String, Snapshot.Scope> stored) {
    List<String> problems = new ArrayList<>();
    file.paths()
        .forEach(
            (tool, path) -> {
              Snapshot.Scope before = stored.get(ToolPath.toolId(tool));
              if (before != null && (before.parent() == null || !ToolPath.isParentId(before.parent()))) {
                problems.add(
                    "tool " + tool + " isn't in a zone or system in the database, so its zone isn't known. Correct"
                        + " parent_id of " + ToolPath.toolId(tool) + " in scopes first");
              } else if (before != null && before.parent() != null) {
                String zone = ToolPath.of(before.parent(), "", "").zone();
                if (!zone.equals(path.zone())) {
                  String also = before.isRetired() ? ", also while it's retired" : "";
                  problems.add(
                      "tool " + tool + " belongs to zone " + zone + also + ". Give the one in zone " + path.zone()
                          + " another id");
                }
              }
            });
    return problems;
  }

  /** For the audit log: one line, what matters most first. */
  String summary() {
    Set<String> active = active(after);
    Map<List<String>, Permission> now = byRoleAndScope(after);
    List<String> dropped = dropped(before, active, now, after.roles().keySet());
    Set<String> stillRetired =
        Snapshot.scopesOf(file).stream()
            .filter(Snapshot.Scope::isRetired)
            .map(Snapshot.Scope::id)
            .collect(Collectors.toSet());
    List<String> droppedRetired = dropped(before, stillRetired, now, after.roles().keySet());
    long changedTools =
        after.tools().values().stream().filter(tool -> !tool.equals(before.tools().get(tool.id()))).count();
    Set<String> admins = admins(after);
    Set<String> adminsBefore = admins(before);
    List<String> retired = new ArrayList<>();
    List<String> back = new ArrayList<>();
    before.scopes().forEach(
        (id, scope) -> {
          if (scope.isRetired() && active.contains(id)) {
            back.add(id);
          } else if (!scope.isRetired() && !active.contains(id)) {
            retired.add(id);
          }
        });
    // Of those retired earlier, it was said then
    List<String> keptNow =
        after.permissions().stream().filter(p -> retired.contains(p.scope())).flatMap(Permission::named).toList();
    return String.format(
            "%d roles, %d users, %d zones, %d tools (%d new or changed), %d permissions",
            file.roles().size(), file.users().size(), file.zones().size(), file.tools().size(), changedTools,
            file.permissions().size())
        + named("Roles whose users are now admins", without(admins, adminsBefore))
        + named("Roles whose users are no longer admins", without(adminsBefore, admins))
        + named("Dropped permissions of what's back, as the file doesn't have them", dropped)
        + named("Dropped permissions of what's retired, as the file doesn't have them", droppedRetired)
        + named("All users may now replay their own recordings, also earlier ones, in", ownReplay())
        + named("Retired", retired)
        + named("Back again", back)
        + named("Kept permissions of what's retired", keptNow);
  }

  /** Zones whose users may all replay their own recordings now, and couldn't before. */
  private List<String> ownReplay() {
    return file.zones().stream()
        .filter(ImportFile.Zone::ownReplay)
        .map(zone -> ToolPath.zoneId(zone.id()))
        .filter(
            id -> {
              Snapshot.Scope scope = before.scopes().get(id);
              // As recordingAccess() has it: anything else is off, also NULL
              return scope != null && !Integer.valueOf(1).equals(scope.ownReplay());
            })
        .toList();
  }

  private static Set<String> active(Snapshot snapshot) {
    return snapshot.scopes().values().stream()
        .filter(scope -> !scope.isRetired())
        .map(Snapshot.Scope::id)
        .collect(Collectors.toSet());
  }

  private static Map<List<String>, Permission> byRoleAndScope(Snapshot snapshot) {
    return snapshot.permissions().stream()
        .collect(Collectors.toMap(p -> List.of(p.role(), p.scope()), Function.identity(), (a, b) -> a));
  }

  /**
   * What roles had for scopes that were retired, but the file doesn't have though it names them: it's inherited again.
   * Of those in {@code scopes}.
   */
  private static List<String> dropped(
      Snapshot before, Set<String> scopes, Map<List<String>, Permission> now, Set<String> roles) {
    return before.permissions().stream()
        .filter(p -> roles.contains(p.role()) && scopes.contains(p.scope()))
        .filter(p -> Objects.requireNonNull(before.scopes().get(p.scope())).isRetired())
        .flatMap(p -> p.dropped(now.get(List.of(p.role(), p.scope()))))
        .toList();
  }

  private static Set<String> admins(Snapshot snapshot) {
    return snapshot.roles().values().stream()
        .filter(Snapshot.Role::isAdmin)
        .map(Snapshot.Role::id)
        .collect(Collectors.toSet());
  }

  private static List<String> without(Collection<String> ids, Collection<String> others) {
    return ids.stream().filter(id -> !others.contains(id)).sorted().toList();
  }

  private static String named(String what, List<String> ids) {
    return ids.isEmpty() ? "" : ". " + what + ": " + String.join(", ", ids);
  }

  /**
   * For the person importing: a line for each kind of change, with names and ids, never values of definitions.
   *
   * @param exposure what {@link #exposure} counted, or -1 if it wasn't
   */
  public String report(int exposure) {
    List<String> lines = new ArrayList<>();
    lines.add(
        String.format(
            "The file has %d roles, %d users, %d zones, %d tools and %d permissions", file.roles().size(),
            file.users().size(), file.zones().size(), file.tools().size(), file.permissions().size()));
    Map<String, List<String>> sections = new LinkedHashMap<>();
    changed(sections);
    admins(sections);
    exceptions(sections);
    kept(sections);
    launches(sections);
    put(sections, "All users may now replay their own recordings, also earlier ones, in", ownReplay());
    // Each of these in full: what a role is left with
    sections.forEach(
        (what, ids) ->
            lines.add(what + ": " + (UNLISTED.contains(what) ? String.join(", ", ids) : listed(ids))));
    if (exposure > 0) {
      lines.add(
          "Recordings of others that someone may now replay or download, and couldn't before: "
              + (exposure >= TerminalStore.COUNTED ? "more than " + (TerminalStore.COUNTED - 1) : exposure)
              + ". Some may have had access already through someone else");
    } else if (exposure == 0) {
      lines.add("Recordings of others that someone may now replay or download, and couldn't before: none");
    }
    if (changes.isEmpty()) {
      lines.add("Nothing would change");
    }
    return String.join("\n", lines);
  }

  private static String listed(List<String> ids) {
    return ids.size() <= NAMED
        ? String.join(", ", ids)
        : String.join(", ", ids.subList(0, NAMED)) + " and " + (ids.size() - NAMED) + " more";
  }

  private static void put(Map<String, List<String>> sections, String what, List<String> ids) {
    if (!ids.isEmpty()) {
      sections.computeIfAbsent(what, key -> new ArrayList<>()).addAll(ids);
    }
  }

  /** By kind: what's added, removed, retired, back, moved, or otherwise changed, with which fields. */
  private void changed(Map<String, List<String>> sections) {
    Map<Item, Map<String, Object>> was = before.items();
    Map<Item, Map<String, Object>> is = after.items();
    Map<String, String> identities = new TreeMap<>();
    before.users().values().forEach(user -> identities.put(user.id(), user.certIdentity()));
    after.users().values().forEach(user -> identities.put(user.id(), user.certIdentity()));
    for (Change change : changes) {
      Item item = change.item();
      Map<String, Object> old = was.get(item);
      Map<String, Object> now = is.get(item);
      String kind = item.kind().toLowerCase(Locale.ROOT);
      String id = item.kind().equals("USER") ? identities.getOrDefault(item.id(), item.id()) : item.id();
      String plural = kind.equals("user") ? "People" : kind.substring(0, 1).toUpperCase(Locale.ROOT) + kind.substring(1) + "s";
      if (old == null) {
        put(sections, plural + " added", List.of(id));
        continue;
      }
      if (now == null) {
        put(sections, plural + (kind.equals("role") ? " deleted, with all their permissions" : " removed"), List.of(id));
        continue;
      }
      Set<String> fields = new TreeSet<>();
      Set<String> names = new HashSet<>(old.keySet());
      names.addAll(now.keySet());
      for (String name : names) {
        if (!Objects.equals(old.get(name), now.get(name))) {
          fields.add(name);
        }
      }
      if (fields.remove("enabled")) {
        put(sections, Boolean.TRUE.equals(now.get("enabled")) ? "People enabled again" : "People disabled", List.of(id));
      }
      if (fields.remove("retired")) {
        put(sections, Boolean.TRUE.equals(now.get("retired")) ? plural + " retired" : plural + " back again", List.of(id));
      }
      if (fields.remove("parent")) {
        put(sections, plural + " moved", List.of(id + " to " + now.get("parent")));
      }
      // Follows from what's above: the import has its own way of writing them
      fields.remove("scope");
      fields.remove("version");
      if (!fields.isEmpty()) {
        put(sections, plural + " changed", List.of(id + " (" + String.join(", ", fields) + ")"));
      }
    }
  }

  /** Roles that give or take admin rights, and the people who gain or lose them. */
  private void admins(Map<String, List<String>> sections) {
    Set<String> admins = admins(after);
    Set<String> adminsBefore = admins(before);
    put(sections, "Roles whose users are now admins", without(admins, adminsBefore));
    put(sections, "Roles whose users are no longer admins", without(adminsBefore, admins));
    Set<String> people = adminPeople(after, admins);
    Set<String> peopleBefore = adminPeople(before, adminsBefore);
    put(sections, "People who are now admins", without(people, peopleBefore));
    put(sections, "People who are no longer admins", without(peopleBefore, people));
  }

  /** Those who may sign in, with a role that's an admin's, or named in the settings: as the gateway has it. */
  private Set<String> adminPeople(Snapshot snapshot, Set<String> admins) {
    return snapshot.users().values().stream()
        .filter(this::signsIn)
        .filter(user -> isConfiguredAdmin(user) || user.roles().stream().anyMatch(admins::contains))
        .map(Snapshot.User::certIdentity)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /**
   * Whether they may sign in, as {@link UserStore} has it: enabled, or the admin the settings name, even if disabled. Only
   * with a user in the database: without, nobody signs in.
   */
  private boolean signsIn(Snapshot.User user) {
    return user.enabled() == 1 || isConfiguredAdmin(user);
  }

  private boolean isConfiguredAdmin(Snapshot.User user) {
    return user.certIdentity().equals(file.admin());
  }

  /**
   * Each setting a role had for a zone, system or tool that it doesn't have now, though both are still there, and what
   * takes its place: what the role has for what that's in, or nothing.
   */
  private void exceptions(Map<String, List<String>> sections) {
    Map<List<String>, Permission> now = byRoleAndScope(after);
    List<String> dropped = new ArrayList<>();
    for (Permission was : before.permissions()) {
      if (!after.roles().containsKey(was.role()) || !after.scopes().containsKey(was.scope())) {
        continue;
      }
      Permission is = now.get(List.of(was.role(), was.scope()));
      String where = was.role() + " on " + was.scope() + retirement(was.scope()) + ": ";
      if (was.launch() != null && (is == null || is.launch() == null)) {
        dropped.add(where + "launch " + launch(was) + ", now " + inheritedLaunch(was.role(), was.scope()));
      } else if (was.limits() != null && is != null && is.limits() == null && "ALLOW".equals(is.launch())) {
        dropped.add(where + "launch allow with limits, now without limits");
      }
      if (was.own() != null && (is == null || is.own() == null)) {
        dropped.add(where + "ownRecordings " + lower(was.own()) + ", now " + inheritedLevel(was.role(), was.scope(), true));
      }
      if (was.others() != null && (is == null || is.others() == null)) {
        dropped.add(
            where + "othersRecordings " + lower(was.others()) + ", now " + inheritedLevel(was.role(), was.scope(), false));
      }
    }
    put(sections, EXCEPTIONS_REMOVED, dropped);
  }

  /** For a scope retired with this import, or back again with it: what the people importing should know. */
  private String retirement(String scope) {
    Snapshot.Scope was = before.scopes().get(scope);
    Snapshot.Scope is = after.scopes().get(scope);
    if (was == null || is == null || was.isRetired() == is.isRetired()) {
      return "";
    }
    return is.isRetired() ? ", retired now" : ", back again";
  }

  /**
   * Settings roles keep for what's retired with this import, as the file names the role, though not what's retired.
   * Should it come back, the file that brings it back says what applies. Of those retired earlier, it was said then.
   */
  private void kept(Map<String, List<String>> sections) {
    Set<String> retired =
        before.scopes().values().stream()
            .filter(scope -> !scope.isRetired())
            .map(Snapshot.Scope::id)
            .filter(id -> {
              Snapshot.Scope is = after.scopes().get(id);
              return is != null && is.isRetired();
            })
            .collect(Collectors.toSet());
    put(
        sections, PERMISSIONS_KEPT,
        after.permissions().stream().filter(p -> retired.contains(p.scope())).flatMap(Permission::named).toList());
  }

  private static String launch(Permission permission) {
    return lower(Objects.requireNonNull(permission.launch())) + (permission.limits() == null ? "" : " with limits");
  }

  private static String lower(String value) {
    return value.toLowerCase(Locale.ROOT);
  }

  /** The zone and system a scope is in, nearest first: none for a zone. */
  private List<String> containing(String scope) {
    List<String> containing = new ArrayList<>();
    Snapshot.Scope stored = after.scopes().get(scope);
    String parent = stored == null ? null : stored.parent();
    while (parent != null && containing.size() < 2) {
      containing.add(parent);
      Snapshot.Scope next = after.scopes().get(parent);
      parent = next == null ? null : next.parent();
    }
    return containing;
  }

  private String inheritedLaunch(String role, String scope) {
    if (ToolPath.isToolId(scope)) {
      Tool tool = tool(after, ToolPath.toolOf(scope));
      if (tool != null && tool.needsExplicitLaunch()) {
        return "not allowed: it needs a permission of its own";
      }
    }
    Map<List<String>, Permission> now = byRoleAndScope(after);
    for (String parent : containing(scope)) {
      Permission p = now.get(List.of(role, parent));
      if (p != null && p.launch() != null) {
        return launch(p) + " from " + parent;
      }
    }
    return "not allowed: nothing is inherited";
  }

  private String inheritedLevel(String role, String scope, boolean own) {
    Map<List<String>, Permission> now = byRoleAndScope(after);
    for (String parent : containing(scope)) {
      Permission p = now.get(List.of(role, parent));
      String level = p == null ? null : own ? p.own() : p.others();
      if (level != null) {
        return lower(level) + " from " + parent;
      }
    }
    return "none, as nothing is inherited";
  }

  /**
   * By role, the tools it may launch now and couldn't, or could and can't, or with another permission: of its own or
   * inherited, with or without limits. Of tools that can be launched before and after; those retired or back again are
   * said above.
   */
  private void launches(Map<String, List<String>> sections) {
    Map<String, Map<String, Access.Source>> was = launching(before);
    Map<String, Map<String, Access.Source>> is = launching(after);
    Map<String, List<String>> gained = new TreeMap<>();
    Map<String, List<String>> lost = new TreeMap<>();
    Map<String, List<String>> otherwise = new TreeMap<>();
    is.forEach(
        (tool, roles) -> {
          Map<String, Access.Source> old = was.getOrDefault(tool, Map.of());
          roles.forEach(
              (role, source) -> {
                Access.Source previous = old.get(role);
                if (previous == null) {
                  gained.computeIfAbsent(role, r -> new ArrayList<>()).add(tool + described(tool, source));
                } else if (!previous.equals(source)) {
                  otherwise.computeIfAbsent(role, r -> new ArrayList<>()).add(tool + described(tool, source));
                }
              });
        });
    was.forEach(
        (tool, roles) -> {
          if (!is.containsKey(tool)) {
            return;
          }
          roles.keySet().stream()
              .filter(role -> !is.get(tool).containsKey(role) && after.roles().containsKey(role))
              .forEach(role -> lost.computeIfAbsent(role, r -> new ArrayList<>()).add(tool));
        });
    gained.forEach((role, tools) -> put(sections, "Role " + role + " may now launch", tools));
    otherwise.forEach((role, tools) -> put(sections, "Role " + role + " may still launch, but now", tools));
    lost.forEach((role, tools) -> put(sections, "Role " + role + " may no longer launch", tools));
  }

  private static String described(String tool, Access.Source source) {
    String from = source.scope().equals(ToolPath.toolId(tool)) ? "its own permission" : "inherited from " + source.scope();
    return " (" + from + (source.limited() ? ", with limits" : "") + ")";
  }

  /** Of each tool that can be launched, by its id: the roles that allow it. Not of those retired. */
  private static Map<String, Map<String, Access.Source>> launching(Snapshot snapshot) {
    Access access = new Access();
    for (Permission p : snapshot.permissions()) {
      Access.Launch launch = ToolStore.launch(p.role(), p.scope(), p.launch(), p.limits());
      if (launch != null) {
        access.setLaunch(p.role(), p.scope(), launch);
      }
    }
    Map<String, Map<String, Access.Source>> launching = new TreeMap<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      Tool tool = tool(snapshot, stored.id());
      ToolPath path = path(snapshot, stored.id());
      if (tool != null && path != null) {
        launching.put(stored.id(), access.allowing(tool, path));
      }
    }
    return launching;
  }

  /** Null if it can't be read, as then nobody may launch it. */
  private static @Nullable Tool tool(Snapshot snapshot, String id) {
    Snapshot.StoredTool stored = snapshot.tools().get(id);
    if (stored == null) {
      return null;
    }
    try {
      return ToolStore.tool(stored.definition());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Where it is, if it and what it's in aren't retired. Only in a zone, or in a system that's in its zone: anything else
   * stored, such as a scope that's its own parent, can't be launched, and nothing follows it further.
   */
  private static @Nullable ToolPath path(Snapshot snapshot, String id) {
    Snapshot.Scope scope = snapshot.scopes().get(ToolPath.toolId(id));
    if (scope == null || scope.isRetired() || scope.parent() == null || !ToolPath.isParentId(scope.parent())) {
      return null;
    }
    String parent = scope.parent();
    String zone = ToolPath.zoneIdOf(parent);
    boolean placed =
        active(snapshot, zone, "ZONE", null) && (parent.equals(zone) || active(snapshot, parent, "SYSTEM", zone));
    return placed ? ToolPath.of(parent, "", "") : null;
  }

  private static boolean active(Snapshot snapshot, String id, String kind, @Nullable String parent) {
    Snapshot.Scope scope = snapshot.scopes().get(id);
    return scope != null && !scope.isRetired() && scope.kind().equals(kind) && Objects.equals(scope.parent(), parent);
  }

  /**
   * Conditions on recordings {@code r}, for {@link TerminalStore#count}, that together find those of others that
   * someone may replay or download once this is imported, but not now: by where they were launched, as rights are.
   * People with the same roles before and after share one; it's left out if that doesn't change what they may see.
   * Empty if nobody may see more.
   */
  List<String> exposure() {
    // By the roles before (null if the person couldn't sign in) and after, those who may sign in
    Map<List<@Nullable Set<String>>, Set<String>> groups = new LinkedHashMap<>();
    for (Snapshot.User user : after.users().values()) {
      if (!signsIn(user)) {
        continue;
      }
      Snapshot.User old = before.users().get(user.certIdentity());
      Set<String> was = old == null || !signsIn(old) ? null : old.roles();
      List<@Nullable Set<String>> key = new ArrayList<>();
      key.add(was);
      key.add(user.roles());
      groups.computeIfAbsent(key, k -> new TreeSet<>()).add(user.id());
    }
    List<String> conditions = new ArrayList<>();
    groups.forEach(
        (key, people) -> {
          Set<String> was = key.get(0);
          Access now = recordingAccess(after, Objects.requireNonNull(key.get(1)));
          Optional<Access> then = Optional.ofNullable(was).map(roles -> recordingAccess(before, roles));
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

  /** Of someone with these roles, as {@link ToolStore#recordingAccess} reads it. */
  private static Access recordingAccess(Snapshot snapshot, Set<String> roles) {
    Access access = new Access();
    for (Snapshot.Scope scope : snapshot.scopes().values()) {
      if (scope.kind().equals("ZONE") || scope.kind().equals("SYSTEM")) {
        access.addPlace(scope.id());
        if (Integer.valueOf(1).equals(scope.ownReplay())) {
          access.setOwnReplay(scope.id());
        }
      }
    }
    for (Permission p : snapshot.permissions()) {
      if (roles.contains(p.role()) && (p.own() != null || p.others() != null)) {
        access.setRecordings(
            p.role(), p.scope(), ToolStore.level(p.role(), p.scope(), p.own()),
            ToolStore.level(p.role(), p.scope(), p.others()));
      }
    }
    return access;
  }
}
