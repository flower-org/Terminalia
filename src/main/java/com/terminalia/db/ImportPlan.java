package com.terminalia.db;

import com.terminalia.db.Configuration.Change;
import com.terminalia.db.Configuration.Item;
import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Snapshot.Permission;
import com.terminalia.tool.Access;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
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
  /** For a file of format 1: how its launch settings were written as rules and variants. */
  private final List<String> migrated;
  /** Variants whose base changed so that they may allow more. */
  private final List<String> widened;

  private ImportPlan(
      ImportFile file, Configuration.State current, Snapshot before, Snapshot after, List<Change> changes,
      List<String> problems, Verdict verdict, List<String> migrated, List<String> widened) {
    this.file = file;
    this.current = current;
    this.before = before;
    this.after = after;
    this.changes = changes;
    this.problems = problems;
    this.verdict = verdict;
    this.migrated = migrated;
    this.widened = widened;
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
    problems.addAll(variantsChanged(before, file));
    Snapshot after = before.replacedBy(file);
    List<String> migrated = List.of();
    if (file.format() == 1) {
      // Its launch settings are written as rules and variants, as the upgrade writes those of the database
      // A tool the file doesn't name is retired, and keeps the rules it had, as they're stored: checked when they were
      // written. Its settings of version 8 are long gone, so there's nothing to check them against
      Set<String> kept = after.keptBy(file);
      LaunchMigration.Result migration = LaunchMigration.migrate(after, Set.of(), kept);
      List<String> differences = LaunchMigration.differences(after, migration, kept);
      if (!differences.isEmpty()) {
        problems.add(
            "the file's launch settings can't be written as launch rules without changing who may launch what: "
                + String.join("; ", differences));
      }
      after = migration.migrated();
      migrated = migration.notes();
    }
    problems.addAll(underived(after));
    List<String> widened = widened(before, after);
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
    return new ImportPlan(file, current, before, after, changes, List.copyOf(problems), verdict, migrated, widened);
  }

  /**
   * What a tool is can't change: a variant stays the variant of its base, made for the same role or none, and a tool
   * that isn't one doesn't become one. Recordings, terminals and versions go by its id.
   */
  private static List<String> variantsChanged(Snapshot before, ImportFile file) {
    List<String> problems = new ArrayList<>();
    // One variant made for a role of each base: one that the file leaves out is kept, retired
    file.variants().forEach(
        (id, variant) -> {
          if (variant.generatedFor() == null) {
            return;
          }
          before.variants().forEach(
              (keptId, kept) -> {
                if (!keptId.equals(id) && !file.variants().containsKey(keptId) && kept.of().equals(variant.of())
                    && variant.generatedFor().equals(kept.role())) {
                  problems.add(
                      "tool " + id + ": variant " + keptId + " is already the one of " + variant.of()
                          + " made for role " + kept.role() + ". List that one instead");
                }
              });
        });
    for (Tool tool : file.tools()) {
      String id = tool.id();
      Snapshot.Variant was = before.variants().get(id);
      ImportFile.Variant is = file.variants().get(id);
      boolean existed = before.tools().containsKey(id) || before.latestVersions().containsKey(id);
      if (was != null && is == null) {
        problems.add("tool " + id + " is a variant of " + was.of() + ", and stays one. Give the other tool another id");
      } else if (was == null && is != null && existed) {
        problems.add("tool " + id + " isn't a variant, and can't become one. Give the variant another id");
      } else if (was != null && is != null && (!was.of().equals(is.of()) || !Objects.equals(was.role(), is.generatedFor()))) {
        problems.add(
            "tool " + id + " is a variant of " + was.of()
                + (was.role() == null ? "" : ", made for role " + was.role())
                + ", and that can't change. Give the variant another id");
      }
    }
    return problems;
  }

  /**
   * Variants that don't run what their base runs, with the limits they have: those the file leaves out, whose base it
   * changes so that their limits no longer suit it. They'd be stored, and exported, as what they can't be derived as.
   */
  private static List<String> underived(Snapshot after) {
    List<String> problems = new ArrayList<>();
    after.variants().forEach(
        (id, variant) -> {
          Tool tool = after.tool(id);
          Tool base = after.tool(variant.of());
          if (tool == null || base == null) {
            problems.add("variant " + id + ": it or its base " + variant.of() + " can't be read");
            return;
          }
          List<String> unsuited = Variants.problems(base, CommandResolver.limits(tool));
          if (!unsuited.isEmpty() || !Variants.runsAs(tool, base)) {
            problems.add(
                "variant " + id + " of " + variant.of() + " is left out of the file, but its limits don't suit what the"
                    + " file has of " + variant.of() + (unsuited.isEmpty() ? "" : " (" + String.join("; ", unsuited) + ")")
                    + ". List it, with limits that suit, to keep it, retired or not");
          }
        });
    return problems;
  }

  /**
   * Variants that may allow more than they did, because their base changed: what they narrow allows more, or it can't
   * be told, or the base has parameters they don't narrow that it didn't have.
   */
  private static List<String> widened(Snapshot before, Snapshot after) {
    List<String> widened = new ArrayList<>();
    after.variants().forEach(
        (id, variant) -> {
          Snapshot.StoredTool baseWas = before.tools().get(variant.of());
          Snapshot.StoredTool baseIs = after.tools().get(variant.of());
          Snapshot.Scope scope = after.scopes().get(ToolPath.toolId(id));
          if (baseWas == null || baseIs == null || baseWas.version() == baseIs.version() || scope == null
              || scope.isRetired() || !before.variants().containsKey(id)) {
            return;
          }
          Tool oldBase = before.tool(variant.of());
          Tool newBase = after.tool(variant.of());
          Tool derived = after.tool(id);
          if (oldBase == null || newBase == null || derived == null) {
            return;
          }
          List<String> how = Variants.widening(oldBase, newBase, CommandResolver.limits(derived));
          if (!how.isEmpty()) {
            widened.add(id + " (" + String.join("; ", how) + ")");
          }
        });
    return widened;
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
    List<String> dropped = dropped(before, after, active);
    Set<String> stillRetired =
        Snapshot.scopesOf(file).stream()
            .filter(Snapshot.Scope::isRetired)
            .map(Snapshot.Scope::id)
            .collect(Collectors.toSet());
    List<String> droppedRetired = dropped(before, after, stillRetired);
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
    List<String> keptNow = named(settings(after, new HashSet<>(retired)));
    return String.format(
            "%d roles, %d users, %d zones, %d tools (%d new or changed), %d permissions",
            file.roles().size(), file.users().size(), file.zones().size(), file.tools().size(), changedTools,
            file.permissions().size())
        // What the file is, before what it changes
        + (migrated.isEmpty() ? "" : ". Launch settings of format 1 written as launch rules and variants")
        + named("Roles whose users are now admins", without(admins, adminsBefore))
        + named("Roles whose users are no longer admins", without(adminsBefore, admins))
        + named("Dropped permissions of what's back, as the file doesn't have them", dropped)
        + named("Dropped permissions of what's retired, as the file doesn't have them", droppedRetired)
        + named("All users may now replay their own recordings, also earlier ones, in", ownReplay())
        + named("Retired", retired)
        + named("Back again", back)
        + named("Kept permissions of what's retired", keptNow)
        + named("Variants that may allow more, as their base changed", widened.stream().map(w -> w.substring(0, w.indexOf(' '))).toList());
  }

  /** Zones whose users may all replay their own recordings now, and couldn't before. */
  private List<String> ownReplay() {
    return file.zones().stream()
        .filter(ImportFile.Zone::ownReplay)
        .map(zone -> ToolPath.zoneId(zone.id()))
        .filter(
            id -> {
              Snapshot.Scope scope = before.scopes().get(id);
              // As Snapshot.access() has it: anything else is off, also NULL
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
   * The settings for these scopes, by whose they are and where: "support on tool:x", "user CN=sam on zone:a", "everyone
   * on zone:a". Each by what it's of: its launch rule first, then the recordings.
   */
  static Map<String, Map<String, String>> settings(Snapshot snapshot, Set<String> scopes) {
    Map<String, String> identities = new TreeMap<>();
    snapshot.users().values().forEach(u -> identities.put(u.id(), u.certIdentity()));
    Map<String, Map<String, String>> settings = new TreeMap<>();
    for (String scope : new TreeSet<>(scopes)) {
      Snapshot.Launch launch = snapshot.launch().get(scope);
      if (launch == null) {
        continue;
      }
      if (launch.all() != null) {
        setting(settings, "everyone on " + scope, "launch", "launch: " + lower(launch.all()));
      }
      if (launch.rolesReplace() != 0) {
        setting(settings, "everyone on " + scope, "roles", "roles: replace");
      }
      if (launch.usersReplace() != 0) {
        setting(settings, "everyone on " + scope, "users", "users: replace");
      }
      launch.roles().forEach((role, decision) -> setting(settings, role + " on " + scope, "launch", "launch: " + lower(decision)));
      launch.users().forEach(
          (user, decision) ->
              setting(settings, "user " + identities.getOrDefault(user, user) + " on " + scope, "launch", "launch: " + lower(decision)));
    }
    snapshot.permissions().stream()
        .filter(p -> scopes.contains(p.scope()))
        .forEach(p -> p.settings().forEach((what, setting) -> setting(settings, p.role() + " on " + p.scope(), what, setting)));
    return settings;
  }

  private static void setting(Map<String, Map<String, String>> settings, String where, String what, String setting) {
    settings.computeIfAbsent(where, w -> new LinkedHashMap<>()).put(what, setting);
  }

  private static List<String> named(Map<String, Map<String, String>> settings) {
    List<String> named = new ArrayList<>();
    settings.forEach(
        (where, each) -> {
          if (!each.isEmpty()) {
            named.add(where + " (" + String.join(", ", each.values()) + ")");
          }
        });
    return named;
  }

  /**
   * What roles, users and everyone had for scopes that were retired, but the file doesn't have though it names them:
   * it's inherited again. Of those in {@code scopes}; not of a role that's gone, which takes all of it along.
   */
  private static List<String> dropped(Snapshot before, Snapshot after, Set<String> scopes) {
    Set<String> retired =
        scopes.stream()
            .filter(id -> before.scopes().get(id) != null && Objects.requireNonNull(before.scopes().get(id)).isRetired())
            .collect(Collectors.toSet());
    Map<String, Map<String, String>> was = settings(before, retired);
    Map<String, Map<String, String>> now = settings(after, retired);
    Map<String, Map<String, String>> dropped = new TreeMap<>();
    Set<String> gone =
        before.roles().keySet().stream().filter(role -> !after.roles().containsKey(role)).collect(Collectors.toSet());
    was.forEach(
        (where, each) -> {
          if (gone.stream().anyMatch(role -> where.startsWith(role + " on "))) {
            return;
          }
          Map<String, String> left = now.getOrDefault(where, Map.of());
          each.forEach(
              (what, setting) -> {
                if (!left.containsKey(what)) {
                  setting(dropped, where, what, setting);
                }
              });
        });
    return named(dropped);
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
    put(sections, "Variants that may allow more, as their base changed", widened);
    put(sections, "The file's launch settings, as launch rules and variants", migrated);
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
    return Exposure.signsIn(user, file.admin());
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
      if (was.own() != null && (is == null || is.own() == null)) {
        dropped.add(where + "ownRecordings " + lower(was.own()) + ", now " + inheritedLevel(was.role(), was.scope(), true));
      }
      if (was.others() != null && (is == null || is.others() == null)) {
        dropped.add(
            where + "othersRecordings " + lower(was.others()) + ", now " + inheritedLevel(was.role(), was.scope(), false));
      }
    }
    // A role's launch rule, which what's around now decides for it
    before.launch().forEach(
        (scope, rules) -> {
          if (!after.scopes().containsKey(scope)) {
            return;
          }
          Snapshot.Launch rulesNow = after.launch().get(scope);
          rules.roles().forEach(
              (role, decision) -> {
                if (after.roles().containsKey(role) && (rulesNow == null || !rulesNow.roles().containsKey(role))) {
                  dropped.add(
                      role + " on " + scope + retirement(scope) + ": launch " + lower(decision) + ", now "
                          + inheritedLaunch(role, scope));
                }
              });
        });
    dropped.sort(null);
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
    put(sections, PERMISSIONS_KEPT, named(settings(after, retired)));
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

  /** What reaches the role at the scope without a rule of its own there. */
  private String inheritedLaunch(String role, String scope) {
    List<String> scopes = new ArrayList<>(containing(scope));
    java.util.Collections.reverse(scopes);
    scopes.add(scope);
    LaunchRules.Effective effective = after.rules().effective(scopes);
    LaunchRules.Rule rule = effective.roles().get(role);
    if (rule != null) {
      return lower(rule.decision().name()) + " from " + rule.scope();
    }
    LaunchRules.Rule all = effective.all();
    if (all != null) {
      return lower(all.decision().name()) + " for all from " + all.scope();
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
    Map<String, Map<String, LaunchRules.Rule>> was = launching(before);
    Map<String, Map<String, LaunchRules.Rule>> is = launching(after);
    Map<String, List<String>> gained = new TreeMap<>();
    Map<String, List<String>> lost = new TreeMap<>();
    Map<String, List<String>> otherwise = new TreeMap<>();
    is.forEach(
        (tool, roles) -> {
          Map<String, LaunchRules.Rule> old = was.getOrDefault(tool, Map.of());
          roles.forEach(
              (role, source) -> {
                LaunchRules.Rule previous = old.get(role);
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
    people(sections);
  }

  /**
   * Of each person, what they may launch now that they couldn't, and the reverse: with their own rules, and their
   * roles, also if they have none. Only of those enabled, who may launch at all.
   */
  private void people(Map<String, List<String>> sections) {
    Map<String, Set<String>> was = launchingPeople(before);
    Map<String, Set<String>> is = launchingPeople(after);
    Set<String> identities = new TreeSet<>(was.keySet());
    identities.addAll(is.keySet());
    for (String identity : identities) {
      Set<String> then = was.getOrDefault(identity, Set.of());
      Set<String> now = is.getOrDefault(identity, Set.of());
      put(sections, identity + " may now launch", now.stream().filter(t -> !then.contains(t)).toList());
      put(sections, identity + " may no longer launch",
          then.stream().filter(t -> !now.contains(t) && after.path(t) != null).toList());
    }
  }

  /**
   * Of each person who may sign in, by identity: the tools they may launch. Not those retired. As the admin pages and
   * the gateway have it.
   */
  private Map<String, Set<String>> launchingPeople(Snapshot snapshot) {
    Map<String, Set<String>> launching = new TreeMap<>();
    for (Snapshot.User user : snapshot.users().values()) {
      if (signsIn(user)) {
        launching.put(user.certIdentity(), EffectiveAccess.launchable(snapshot, user, file.admin()));
      }
    }
    return launching;
  }

  private String described(String tool, LaunchRules.Rule source) {
    String from = source.scope().equals(ToolPath.toolId(tool)) ? "its own rule" : "inherited from " + source.scope();
    Snapshot.Variant variant = after.variants().get(tool);
    return " (" + from + (variant == null ? "" : ", a variant of " + variant.of() + " with limits") + ")";
  }

  /**
   * Of each tool that can be launched, by its id: the roles that allow it, with the rule that does. A rule for all
   * allows every role. What's allowed to some people of a role, by their own rules, isn't of the role. Not of those
   * retired.
   */
  private static Map<String, Map<String, LaunchRules.Rule>> launching(Snapshot snapshot) {
    LaunchRules rules = snapshot.rules();
    Map<String, Map<String, LaunchRules.Rule>> launching = new TreeMap<>();
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      ToolPath path = snapshot.path(stored.id());
      if (path == null) {
        continue;
      }
      LaunchRules.Effective effective = rules.effective(LaunchRules.path(stored.id(), path));
      Map<String, LaunchRules.Rule> allowing = new TreeMap<>();
      for (String role : snapshot.roles().keySet()) {
        LaunchRules.Verdict verdict = LaunchRules.decide(effective, "", Set.of(role));
        if (verdict.allowed()) {
          allowing.put(role, verdict.matches().get(0).rule());
        }
      }
      launching.put(stored.id(), allowing);
    }
    return launching;
  }


  /** Null if it can't be read, as then nobody may launch it. */



  /** For {@link TerminalStore#count}: see {@link Exposure#conditions}. */
  List<String> exposure() {
    return Exposure.conditions(before, after, file.admin());
  }


}
