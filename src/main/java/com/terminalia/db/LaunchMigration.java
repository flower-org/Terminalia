package com.terminalia.db;

import com.terminalia.tool.Access;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.LaunchRules.Decision;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * From who may launch what in version 8, roles' launch settings with their limits, to launch rules and variants, as in
 * docs/PERMISSION-RULES.md#migration-from-todays-model. Each person may launch exactly what they could, with the same
 * arguments: {@link #differences} checks that, and anything it finds stops the migration.
 *
 * <p>Recordings stay as they are: what roles allow of them is kept, and copied to each variant from its base.
 */
final class LaunchMigration {
  private LaunchMigration() {}

  /** A tool's id can't be longer. */
  static final int MAX_ID = 64;

  /** Nor its name. */
  static final int MAX_NAME = 255;

  /**
   * A variant made from a role's limited grant, or found again.
   *
   * @param limits what the grant narrowed, which the variant narrows now
   * @param reused whether it was there already, from an earlier migration of the same grant
   */
  record Made(String id, String base, String role, Map<String, Limit> limits, boolean reused) {}

  /**
   * @param notes what changed in how it's written, and why each change keeps what may be launched: no values of limits
   */
  record Result(Snapshot migrated, List<Made> variants, List<String> notes) {}

  /**
   * Who may launch what in {@code before}, as rules and variants. Launch rules {@code before} has already, for scopes
   * without version 8 settings, stay. A variant of an earlier migration of the same tool and role is used again.
   *
   * @param taken ids no new variant may have, besides those {@code before} has or had: those of a file's tools
   */
  static Result migrate(Snapshot before, Set<String> taken) {
    return migrate(before, taken, Set.of());
  }

  /**
   * As {@link #migrate(Snapshot, Set)}, but the tools in {@code retained}, which a file of format 1 doesn't name, keep their
   * rules as they're stored: none are written for them because they needed their own grants. The file can't have
   * settings for them, so nothing else is written for them either. Not their variants, made again from the grants.
   */
  static Result migrate(Snapshot before, Set<String> taken, Set<String> retained) {
    List<String> notes = new ArrayList<>();
    // Of each scope with version 8 settings, by role
    Map<String, Map<String, Access.Launch>> settings = new TreeMap<>();
    for (Snapshot.Permission p : before.permissions()) {
      Access.Launch launch = ToolStore.launch(p.role(), p.scope(), p.launch(), p.limits());
      if (launch != null) {
        settings.computeIfAbsent(p.scope(), scope -> new TreeMap<>()).put(p.role(), launch);
      }
    }

    Map<String, Builder> blocks = new TreeMap<>();
    List<Request> requests = new ArrayList<>();
    settings.forEach(
        (scope, byRole) -> {
          Builder block = blocks.computeIfAbsent(scope, id -> new Builder());
          Tool tool = ToolPath.isToolId(scope) ? before.tool(ToolPath.toolOf(scope)) : null;
          byRole.forEach(
              (role, launch) -> {
                if (!launch.allowed()) {
                  block.roles.put(role, Decision.DENY);
                } else if (launch.limits() == null) {
                  block.roles.put(role, Decision.ALLOW);
                } else {
                  // The role may launch the tool only within its limits: never otherwise, also not by what's inherited
                  block.roles.put(role, Decision.DENY);
                  List<String> problems =
                      tool == null
                          ? List.of(ToolPath.isToolId(scope) ? "the tool's definition can't be read" : "only a tool can have them")
                          : Variants.problems(tool, launch.limits());
                  if (problems.isEmpty()) {
                    requests.add(new Request(ToolPath.toolOf(scope), role, launch.limits()));
                  } else {
                    // As before, they allowed nothing
                    notes.add(
                        "Role " + role + " on " + scope + " had limits that allowed nothing, so it's denied there now: "
                            + String.join("; ", problems.stream().map(LaunchMigration::withoutValues).toList()));
                  }
                }
              });
        });

    // Only a tool's own grants count for one that needed them: what's inherited is kept out
    for (String id : before.tools().keySet()) {
      Tool tool = before.tool(id);
      if (tool == null) {
        if (!before.variants().containsKey(id)) {
          notes.add("Tool " + id + ": its definition can't be read, so it can't be launched, as before");
        }
        continue;
      }
      if (tool.needsExplicitLaunch() && !before.variants().containsKey(id) && !retained.contains(id)) {
        Builder block = blocks.computeIfAbsent(ToolPath.toolId(id), scope -> new Builder());
        block.all = Decision.DENY;
        block.rolesReplace = true;
        block.usersReplace = true;
        notes.add(
            "Tool " + id + ": only its own grants count, as before"
                + (tool.backend() == Tool.Backend.PODMAN ? " for a Podman tool" : "")
                + ". Its rules deny all, and replace those inherited for roles and users");
      }
    }

    Map<String, Snapshot.Scope> scopes = new TreeMap<>(before.scopes());
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(before.tools());
    Map<String, Long> latest = new HashMap<>(before.latestVersions());
    Map<String, Snapshot.Variant> variants = new TreeMap<>(before.variants());
    Map<List<String>, String> existing = new HashMap<>();
    before.variants().forEach(
        (id, variant) -> {
          if (variant.role() != null) {
            existing.put(List.of(variant.of(), variant.role()), id);
          }
        });
    Set<String> used = new HashSet<>(taken);
    used.addAll(before.tools().keySet());
    used.addAll(before.latestVersions().keySet());
    before.scopes().keySet().stream().filter(ToolPath::isToolId).map(ToolPath::toolOf).forEach(used::add);

    List<Made> made = new ArrayList<>();
    Set<String> kept = new HashSet<>();
    List<Snapshot.Permission> copies = new ArrayList<>();
    requests.sort(Comparator.comparing(Request::base).thenComparing(Request::role));
    for (Request request : requests) {
      Tool base = Objects.requireNonNull(before.tool(request.base()));
      String found = existing.get(List.of(request.base(), request.role()));
      String id = found != null ? found : variantId(request.base(), request.role(), used);
      used.add(id);
      kept.add(id);
      Tool variant = Variants.derive(base, id, name(base.name(), request.role()), base.description(), request.limits());
      Snapshot.StoredTool stored = before.tools().get(id);
      String scope = ToolPath.toolId(id);
      if (stored == null || !variant.equals(readable(stored))) {
        long version = latest.getOrDefault(id, 0L) + 1;
        latest.put(id, version);
        stored = new Snapshot.StoredTool(id, scope, version, Json.write(variant));
      }
      tools.put(id, stored);
      Snapshot.Scope place = Objects.requireNonNull(before.scopes().get(ToolPath.toolId(request.base())));
      scopes.put(scope, new Snapshot.Scope(scope, "TOOL", place.parent(), variant.name(), place.retired(), null, null));
      variants.put(id, new Snapshot.Variant(request.base(), request.role()));
      Builder block = new Builder();
      block.all = Decision.DENY;
      block.rolesReplace = true;
      block.roles.put(request.role(), Decision.ALLOW);
      block.usersReplace = true;
      blocks.put(scope, block);
      // Until recordings follow launch, those of the variant are seen as those of its base
      for (Snapshot.Permission p : before.permissions()) {
        if (p.scope().equals(ToolPath.toolId(request.base())) && (p.own() != null || p.others() != null)) {
          copies.add(new Snapshot.Permission(p.role(), scope, null, null, p.own(), p.others()));
        }
      }
      made.add(new Made(id, request.base(), request.role(), request.limits(), found != null));
      notes.add(
          (found != null ? "Variant " + id + " of " + request.base() + " is used again" : "Variant " + id + " of " + request.base() + " is made")
              + " for role " + request.role() + ", narrowing " + String.join(", ", new TreeSet<>(request.limits().keySet()))
              + ". The role may launch the tool itself no longer, only the variant");
    }
    // One whose grant has gone is kept, retired, with its history
    existing.values().stream()
        .filter(id -> !kept.contains(id))
        .sorted()
        .forEach(
            id -> {
              Snapshot.Scope scope = scopes.get(ToolPath.toolId(id));
              if (scope != null && !scope.isRetired()) {
                scopes.put(scope.id(), scope.asRetired());
                notes.add("Variant " + id + " is retired: the grant it was made for has gone");
              }
            });

    // A variant made now has its base's, also if that's none: what it had from an earlier migration goes
    Set<String> regenerated = new HashSet<>();
    made.forEach(m -> regenerated.add(ToolPath.toolId(m.id())));
    List<Snapshot.Permission> permissions = new ArrayList<>();
    for (Snapshot.Permission p : before.permissions()) {
      if (regenerated.contains(p.scope())) {
        continue;
      }
      if (p.own() != null || p.others() != null) {
        permissions.add(new Snapshot.Permission(p.role(), p.scope(), null, null, p.own(), p.others()));
      }
    }
    permissions.addAll(copies);

    Map<String, Snapshot.Launch> launch = new TreeMap<>(before.launch());
    blocks.forEach(
        (scope, block) -> {
          LaunchRules.Block rules = block.block();
          if (rules.inherits()) {
            launch.remove(scope);
          } else {
            launch.put(scope, Snapshot.Launch.of(rules));
          }
        });
    Snapshot migrated =
        new Snapshot(before.users(), before.roles(), scopes, tools, latest, permissions, launch, variants);
    return new Result(migrated, List.copyOf(made), List.copyOf(notes));
  }

  /** A role's limited grant of a tool, which becomes a variant. */
  private record Request(String base, String role, Map<String, Limit> limits) {}

  /** A launch block being made. */
  private static final class Builder {
    private @Nullable Decision all;
    private boolean rolesReplace;
    private final Map<String, Decision> roles = new TreeMap<>();
    private boolean usersReplace;

    LaunchRules.Block block() {
      return new LaunchRules.Block(all, rolesReplace, roles, usersReplace, Map.of());
    }
  }

  private static @Nullable Tool readable(Snapshot.StoredTool stored) {
    try {
      return ToolStore.tool(stored.definition());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** A problem without what follows its parameter's name, where a value could be. */
  private static String withoutValues(String problem) {
    int colon = problem.indexOf(':');
    return colon < 0 ? problem : problem.substring(0, colon) + ": doesn't suit it";
  }

  /**
   * The id for the variant of {@code base} made for {@code role}: {@code base-role}, and if that's too long, both cut and
   * a hash of the two, so that it's the same each time; if it's taken, with -2, -3 and so on.
   */
  static String variantId(String base, String role, Set<String> taken) {
    String stem = base + "-" + role;
    if (stem.length() > MAX_ID) {
      String hash = hash(base + "\n" + role);
      String rolePart = role.substring(0, Math.min(role.length(), 24));
      String basePart = base.substring(0, Math.min(base.length(), MAX_ID - rolePart.length() - hash.length() - 2));
      stem = basePart + "-" + rolePart + "-" + hash;
    }
    if (!taken.contains(stem)) {
      return stem;
    }
    for (int n = 2; ; n++) {
      String suffix = "-" + n;
      String id = stem.length() + suffix.length() <= MAX_ID ? stem + suffix : stem.substring(0, MAX_ID - suffix.length()) + suffix;
      if (!taken.contains(id)) {
        return id;
      }
    }
  }

  private static String hash(String text) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, 6);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The base's name with the role's, cut to what a name may be. */
  static String name(String base, String role) {
    String name = base + " (" + role + ")";
    if (name.codePointCount(0, name.length()) <= MAX_NAME) {
      return name;
    }
    return name.substring(0, name.offsetByCodePoints(0, MAX_NAME));
  }

  /** Someone whose launches are compared: a user, or one made up to stand for a role. */
  private record Person(String id, String name, Set<String> roles) {}

  /**
   * Where each person may launch differently with {@code result} than with {@code before}, empty if nowhere. Every user
   * counts, also those who can't sign in, and someone with no role and someone with only one, for each role. Every tool
   * counts, also those retired, as if they weren't.
   *
   * <p>For each tool, the launches the old settings allowed must be those that the tool and its variants allow now: the
   * same sets of limits, or none. Each variant must run exactly what its base runs, narrow exactly what the role's grant
   * did, and be allowed to exactly that role's members.
   */
  static List<String> differences(Snapshot before, Result result) {
    return differences(before, result, Set.of());
  }

  /**
   * As {@link #differences(Snapshot, Result)}, but not of the tools in {@code kept}: retired ones a file of format 1
   * doesn't name, whose rules stay as they're stored, without settings of version 8 to compare them with.
   */
  static List<String> differences(Snapshot before, Result result, Set<String> kept) {
    Snapshot after = result.migrated();
    LaunchRules rules = after.rules();
    List<Person> people = new ArrayList<>();
    before.users().values().forEach(u -> people.add(new Person(u.id(), "user " + u.certIdentity(), u.roles())));
    people.add(new Person("(nobody)", "someone with no role", Set.of()));
    Set<String> roles = new TreeSet<>(before.roles().keySet());
    before.permissions().forEach(p -> roles.add(p.role()));
    roles.forEach(role -> people.add(new Person("(only " + role + ")", "someone with only role " + role, Set.of(role))));

    // Only the variants of grants there are now: one retired since its grant went is history, and allows nothing
    Map<String, List<String>> variantsOf = new TreeMap<>();
    result.variants().forEach(m -> variantsOf.computeIfAbsent(m.base(), base -> new ArrayList<>()).add(m.id()));

    List<String> differences = new ArrayList<>();
    for (String id : before.tools().keySet()) {
      if (before.variants().containsKey(id) || kept.contains(id)) {
        continue;
      }
      Tool tool = before.tool(id);
      ToolPath path = place(before, id);
      if (tool == null || path == null) {
        // Nobody could launch it, and nobody can
        continue;
      }
      for (Person person : people) {
        Set<Map<String, Limit>> was =
            normalized(before.access(person.roles()).launches(tool, path).permissions());
        List<Map<String, Limit>> now = new ArrayList<>();
        if (rules.decide(id, path, person.id(), person.roles()).allowed()) {
          now.add(Map.of());
        }
        for (String variant : variantsOf.getOrDefault(id, List.of())) {
          Tool derived = after.tool(variant);
          ToolPath at = place(after, variant);
          if (derived != null && at != null && rules.decide(variant, at, person.id(), person.roles()).allowed()) {
            now.add(CommandResolver.limits(derived));
          }
        }
        if (!was.equals(normalized(now))) {
          differences.add(
              "Tool " + id + ": " + person.name() + " may launch it " + describe(normalized(now)) + " now, but "
                  + describe(was) + " before");
        }
      }
    }

    // Their replacements must keep out what isn't there yet, too: not only what would reach them now
    for (String id : before.tools().keySet()) {
      Tool tool = before.tool(id);
      if (tool == null || !tool.needsExplicitLaunch() || before.variants().containsKey(id) || kept.contains(id)) {
        continue;
      }
      Map<String, String> own = new TreeMap<>();
      for (Snapshot.Permission p : before.permissions()) {
        if (p.scope().equals(ToolPath.toolId(id)) && p.launch() != null) {
          own.put(p.role(), "ALLOW".equals(p.launch()) && p.limits() == null ? "ALLOW" : "DENY");
        }
      }
      if (!new Snapshot.Launch("DENY", 1, own, 1, Map.of()).equals(after.launch().get(ToolPath.toolId(id)))) {
        differences.add(
            "Tool " + id + " needed its own grants, but its rules don't deny all, and replace those of roles with its own"
                + " and those of users with none");
      }
    }
    for (Made made : result.variants()) {
      if (!new Snapshot.Launch("DENY", 1, Map.of(made.role(), "ALLOW"), 1, Map.of())
          .equals(after.launch().get(ToolPath.toolId(made.id())))) {
        differences.add(
            "Variant " + made.id() + ": its rules don't deny all, and replace those of roles with an Allow for "
                + made.role() + " only and those of users with none");
      }
    }
    for (Made made : result.variants()) {
      Tool base = before.tool(made.base());
      Tool variant = after.tool(made.id());
      if (base == null || variant == null) {
        differences.add("Variant " + made.id() + ": it or its base " + made.base() + " can't be read");
        continue;
      }
      if (!Variants.runsAs(variant, base)) {
        differences.add("Variant " + made.id() + " doesn't run what its base " + made.base() + " runs");
      }
      Map<String, Limit> granted = granted(before, made.base(), made.role());
      if (!CommandResolver.limits(variant).equals(granted)) {
        differences.add(
            "Variant " + made.id() + " doesn't narrow what role " + made.role() + "'s grant of " + made.base() + " did");
      }
      Snapshot.Scope scope = after.scopes().get(ToolPath.toolId(made.id()));
      Snapshot.Scope baseScope = before.scopes().get(ToolPath.toolId(made.base()));
      if (scope == null || baseScope == null || !Objects.equals(scope.parent(), baseScope.parent())
          || scope.retired() != baseScope.retired()) {
        differences.add("Variant " + made.id() + " isn't where its base " + made.base() + " is, or as retired");
      }
      ToolPath at = place(after, made.id());
      for (Person person : people) {
        boolean allowed = at != null && rules.decide(made.id(), at, person.id(), person.roles()).allowed();
        if (allowed != person.roles().contains(made.role())) {
          differences.add(
              "Variant " + made.id() + ": " + person.name() + (allowed ? " may launch it" : " may not launch it")
                  + ", but it's for exactly the members of role " + made.role());
        }
      }
    }
    return differences;
  }

  /** What the role's grant of the tool limited, as stored before. */
  private static Map<String, Limit> granted(Snapshot before, String tool, String role) {
    for (Snapshot.Permission p : before.permissions()) {
      if (p.role().equals(role) && p.scope().equals(ToolPath.toolId(tool)) && p.limits() != null) {
        try {
          return ToolStore.limits(p.limits());
        } catch (RuntimeException e) {
          return Map.of();
        }
      }
    }
    return Map.of();
  }

  /** None at all, or all, or only within these limits. */
  private static Set<Map<String, Limit>> normalized(List<Map<String, Limit>> limits) {
    if (limits.stream().anyMatch(Map::isEmpty)) {
      return Set.of(Map.of());
    }
    return Set.copyOf(limits);
  }

  /** Without values, which may not be shown: only which parameters are limited. */
  private static String describe(Set<Map<String, Limit>> limits) {
    if (limits.isEmpty()) {
      return "never";
    }
    if (limits.contains(Map.of())) {
      return "with any arguments";
    }
    List<String> each = new ArrayList<>();
    limits.forEach(l -> each.add(String.join(", ", new TreeSet<>(l.keySet()))));
    each.sort(null);
    return "only with limits on " + String.join("; or ", each);
  }

  /**
   * Where the tool is, also if it or what it's in is retired, so that what may be launched there is compared as if it
   * weren't. Null if that can't be told.
   */
  static @Nullable ToolPath place(Snapshot snapshot, String id) {
    Snapshot.Scope scope = snapshot.scopes().get(ToolPath.toolId(id));
    if (scope == null || scope.parent() == null || !ToolPath.isParentId(scope.parent())) {
      return null;
    }
    String parent = scope.parent();
    String zone = ToolPath.zoneIdOf(parent);
    Snapshot.Scope zoneScope = snapshot.scopes().get(zone);
    Snapshot.Scope systemScope = snapshot.scopes().get(parent);
    if (zoneScope == null || systemScope == null) {
      return null;
    }
    return ToolPath.of(parent, zoneScope.name(), parent.equals(zone) ? null : systemScope.name());
  }
}
