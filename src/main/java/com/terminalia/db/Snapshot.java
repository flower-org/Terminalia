package com.terminalia.db;

import com.terminalia.db.Configuration.Hidden;
import com.terminalia.db.Configuration.Item;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * All users, roles, zones, systems and tools, with their launch rules, just as they're stored, or as they will be. What's stored may
 * not be valid: that's why what is true or false is a number here. Other numbers than 1 and 0 don't mean the same to
 * every query, so they count as a change, and an import replaces them.
 *
 * @param users by the identity in their certificate
 * @param scopes by id, like roles and tools
 * @param latestVersions of each tool's definitions, the number of the last. The tool may have an earlier one
 * @param launch the launch rules of each zone, system or tool that has its own, by the scope's id
 * @param variants of each tool that is a variant, by its id
 */
record Snapshot(
    Map<String, User> users,
    Map<String, Role> roles,
    Map<String, Scope> scopes,
    Map<String, StoredTool> tools,
    Map<String, Long> latestVersions,
    Map<String, Launch> launch,
    Map<String, Variant> variants) {

  /**
   * A zone's, system's or tool's own launch rules, as stored: they may not be valid.
   *
   * @param all ALLOW or DENY, null to inherit it
   * @param rolesReplace 1 if the roles' rules start empty here instead of with those inherited
   * @param roles ALLOW or DENY, by role id
   * @param users ALLOW or DENY, by the user's id, not their identity
   */
  record Launch(
      @Nullable String all, int rolesReplace, Map<String, String> roles, int usersReplace, Map<String, String> users) {
    Launch {
      roles = Map.copyOf(roles);
      users = Map.copyOf(users);
    }

    static Launch of(LaunchRules.Block block) {
      Map<String, String> roles = new TreeMap<>();
      block.roles().forEach((role, decision) -> roles.put(role, decision.name()));
      Map<String, String> users = new TreeMap<>();
      block.users().forEach((user, decision) -> users.put(user, decision.name()));
      return new Launch(
          block.all() == null ? null : block.all().name(), number(block.rolesReplace()), roles,
          number(block.usersReplace()), users);
    }

    /** As the gateway reads it. What can't be understood denies, and any number but 0 replaces. */
    LaunchRules.Block block() {
      Map<String, LaunchRules.Decision> roleRules = new TreeMap<>();
      roles.forEach((role, decision) -> roleRules.put(role, decision(decision)));
      Map<String, LaunchRules.Decision> userRules = new TreeMap<>();
      users.forEach((user, decision) -> userRules.put(user, decision(decision)));
      return new LaunchRules.Block(
          all == null ? null : decision(all), rolesReplace != 0, roleRules, usersReplace != 0, userRules);
    }

    private static LaunchRules.Decision decision(String stored) {
      return "ALLOW".equals(stored) ? LaunchRules.Decision.ALLOW : LaunchRules.Decision.DENY;
    }

    /**
     * What's in the history. Users by their id, as the history has them elsewhere. A damaged decision or mode is only
     * said to have changed, never what's stored.
     */
    Map<String, Object> values() {
      Map<String, Object> values = new TreeMap<>();
      if (all != null) {
        values.put("all", shown(all));
      }
      if (rolesReplace != 0 || !roles.isEmpty()) {
        values.put("roles", Map.of("replace", mode(rolesReplace), "rules", shown(roles)));
      }
      if (usersReplace != 0 || !users.isEmpty()) {
        values.put("users", Map.of("replace", mode(usersReplace), "rules", shown(users)));
      }
      return values;
    }

    private static Object shown(String decision) {
      return "ALLOW".equals(decision) || "DENY".equals(decision) ? decision : new Hidden(decision);
    }

    private static Map<String, Object> shown(Map<String, String> rules) {
      Map<String, Object> shown = new TreeMap<>();
      rules.forEach((target, decision) -> shown.put(target, shown(decision)));
      return shown;
    }

    private static Object mode(int stored) {
      return stored == 0 || stored == 1 ? stored == 1 : new Hidden(stored);
    }
  }

  /**
   * What makes a tool a variant.
   *
   * @param of its base, which it runs exactly as
   */
  record Variant(String of) {}

  /** Who may launch what, as the gateway reads it from the database. */
  LaunchRules rules() {
    LaunchRules rules = new LaunchRules();
    launch.forEach((scope, stored) -> rules.set(scope, stored.block()));
    return rules;
  }

  record User(String id, String certIdentity, String displayName, int enabled, Set<String> roles) {}

  /**
   * A row of roles. For admin and manageTerminals any number but 0 is on, as the gateway reads them; reviewer is on only
   * if it's 1, so that a damaged flag shows nobody else's recordings.
   */
  record Role(String id, @Nullable String description, int manageTerminals, int admin, int reviewer) {
    static Role of(ImportFile.Role role) {
      return new Role(
          role.id(), role.description(), number(role.manageTerminals()), number(role.admin()),
          number(role.reviewer()));
    }

    /** As when its users sign in. */
    boolean isAdmin() {
      return admin != 0;
    }

    /** For which recordings its users see. */
    RecordingAccess.Role recordings() {
      return new RecordingAccess.Role(id, admin != 0, ToolStore.reviewer(reviewer));
    }

    RecordingAccess.Kind kind() {
      return recordings().kind();
    }
  }

  /** A row of the table with that name. */
  record Scope(
      String id, String kind, @Nullable String parent, String name, int retired, @Nullable Integer recordingOptional) {
    boolean isRetired() {
      return retired != 0;
    }

    Scope asRetired() {
      return new Scope(id, kind, parent, name, 1, recordingOptional);
    }
  }

  /** A row of tools, with the definition of its version. */
  record StoredTool(String id, String scope, long version, String definition) {}

  /** Its current definition, or null if it has none that can be read. */
  @Nullable Tool tool(String id) {
    StoredTool stored = tools.get(id);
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
   * Where it is, with the names, if it and what it's in aren't retired. Only in a zone, or in a system that's in its
   * zone: anything else stored, such as a scope that's its own parent, can't be launched, and nothing follows it further.
   */
  @Nullable ToolPath path(String id) {
    StoredTool stored = tools.get(id);
    Scope scope = scopes.get(ToolPath.toolId(id));
    // The gateway checks that the tool is in its own scope as well
    if (stored == null || !stored.scope().equals(ToolPath.toolId(id)) || scope == null || scope.isRetired() || scope.parent() == null || !ToolPath.isParentId(scope.parent())) {
      return null;
    }
    String parent = scope.parent();
    String zone = ToolPath.zoneIdOf(parent);
    if (!active(zone, "ZONE", null) || (!parent.equals(zone) && !active(parent, "SYSTEM", zone))) {
      return null;
    }
    String zoneName = Objects.requireNonNull(scopes.get(zone)).name();
    return ToolPath.of(parent, zoneName, parent.equals(zone) ? null : Objects.requireNonNull(scopes.get(parent)).name());
  }

  private boolean active(String id, String kind, @Nullable String parent) {
    Scope scope = scopes.get(id);
    return scope != null && !scope.isRetired() && scope.kind().equals(kind) && Objects.equals(scope.parent(), parent);
  }

  static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

  /** Only after {@link Configuration#lock}: until this transaction ends, nobody else changes any of it. */
  static Future<Snapshot> read(SqlClient db) {
    Map<String, User> users = new TreeMap<>();
    Map<String, Role> roles = new TreeMap<>();
    Map<String, Scope> scopes = new TreeMap<>();
    Map<String, StoredTool> tools = new TreeMap<>();
    Map<String, Long> latest = new HashMap<>();
    Map<String, Set<String>> memberships = new HashMap<>();
    Map<String, Launch> launch = new TreeMap<>();
    Map<String, Map<String, String>> roleRules = new TreeMap<>();
    Map<String, Map<String, String>> userRules = new TreeMap<>();
    Map<String, Variant> variants = new TreeMap<>();
    Future<Void> read =
        each(
            db, "SELECT user_id, role_id FROM user_roles",
            row -> memberships.computeIfAbsent(row.getString(0), id -> new TreeSet<>()).add(row.getString(1)))
        .compose(x -> each(
            db, "SELECT id, cert_identity, display_name, enabled FROM users",
            row -> {
              Set<String> own = memberships.getOrDefault(row.getString(0), Set.of());
              users.put(
                  row.getString(1),
                  new User(row.getString(0), row.getString(1), row.getString(2), row.getInteger(3), own));
            }))
        .compose(x -> each(
            db, "SELECT id, description, manage_terminals, admin, reviewer FROM roles",
            row ->
                roles.put(
                    row.getString(0),
                    new Role(
                        row.getString(0), row.getString(1), row.getInteger(2), row.getInteger(3),
                        row.getInteger(4)))))
        .compose(x -> each(
            db,
            "SELECT id, kind, parent_id, name, retired, recording_optional, launch_all, roles_replace, users_replace"
                + " FROM scopes",
            row -> {
              scopes.put(
                  row.getString(0),
                  new Scope(
                      row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getInteger(4),
                      row.getInteger(5)));
              launch.put(
                  row.getString(0),
                  new Launch(row.getString(6), row.getInteger(7), Map.of(), row.getInteger(8), Map.of()));
            }))
        .compose(x -> each(
            db, "SELECT t.id, t.scope_id, t.version, v.definition, t.variant_of" + ToolStore.CURRENT,
            row -> {
              tools.put(
                  row.getString(0),
                  new StoredTool(row.getString(0), row.getString(1), row.getLong(2), row.getString(3)));
              if (row.getString(4) != null) {
                variants.put(row.getString(0), new Variant(row.getString(4)));
              }
            }))
        .compose(x -> each(
            db, "SELECT tool_id, MAX(version) FROM tool_versions GROUP BY tool_id",
            row -> latest.put(row.getString(0), row.getLong(1))))
        .compose(x -> each(
            db, "SELECT scope_id, role_id, decision FROM launch_role_rules",
            row -> roleRules.computeIfAbsent(row.getString(0), id -> new TreeMap<>())
                .put(row.getString(1), row.getString(2))))
        .compose(x -> each(
            db, "SELECT scope_id, user_id, decision FROM launch_user_rules",
            row -> userRules.computeIfAbsent(row.getString(0), id -> new TreeMap<>())
                .put(row.getString(1), row.getString(2))));
    return read.map(
        x -> {
          Map<String, Launch> rules = new TreeMap<>();
          Set<String> withRules = new TreeSet<>(launch.keySet());
          withRules.addAll(roleRules.keySet());
          withRules.addAll(userRules.keySet());
          for (String scope : withRules) {
            Launch flags = launch.getOrDefault(scope, new Launch(null, 0, Map.of(), 0, Map.of()));
            Launch rule =
                new Launch(
                    flags.all(), flags.rolesReplace(), roleRules.getOrDefault(scope, Map.of()), flags.usersReplace(),
                    userRules.getOrDefault(scope, Map.of()));
            // As it's written: a scope without rules has none of these
            if (rule.all() != null || rule.rolesReplace() != 0 || rule.usersReplace() != 0 || !rule.roles().isEmpty()
                || !rule.users().isEmpty()) {
              rules.put(scope, rule);
            }
          }
          return new Snapshot(users, roles, scopes, tools, latest, rules, variants);
        });
  }

  private static Future<Void> each(SqlClient db, String sql, Consumer<Row> row) {
    return db.query(sql).execute().onSuccess(rows -> rows.forEach(row)).mapEmpty();
  }

  /**
   * What it is once the file is imported. Users that aren't in it are disabled, roles that aren't are gone, and scopes
   * that aren't are retired, with the launch rules they have, less those of roles that are gone. For a scope the file
   * has, also as retired, it has all the rules. What means the same stays as it's stored, so that it doesn't count as a
   * change.
   */
  Snapshot replacedBy(ImportFile file) {
    Map<String, User> newUsers = new TreeMap<>();
    users.forEach(
        (identity, u) -> newUsers.put(identity, new User(u.id(), identity, u.displayName(), 0, Set.of())));
    for (ImportFile.User user : file.users()) {
      User before = users.get(user.certIdentity());
      newUsers.put(
          user.certIdentity(),
          new User(
              before == null ? UUID.randomUUID().toString() : before.id(), user.certIdentity(), user.displayName(),
              number(user.enabled()), new TreeSet<>(user.roles())));
    }

    Map<String, Role> newRoles = new TreeMap<>();
    file.roles().forEach(role -> newRoles.put(role.id(), Role.of(role)));

    Map<String, Scope> newScopes = new TreeMap<>();
    scopes.forEach((id, scope) -> newScopes.put(id, scope.asRetired()));
    List<Scope> named = scopesOf(file);
    named.forEach(scope -> newScopes.put(scope.id(), scope));

    Map<String, StoredTool> newTools = new TreeMap<>(tools);
    Map<String, Long> newLatest = new HashMap<>(latestVersions);
    for (Tool tool : file.tools()) {
      StoredTool before = tools.get(tool.id());
      String scope = ToolPath.toolId(tool.id());
      if (before != null && isSame(before.definition(), tool)) {
        newTools.put(tool.id(), new StoredTool(tool.id(), scope, before.version(), before.definition()));
      } else {
        // After the latest there ever was: none is overwritten
        long version = latestVersions.getOrDefault(tool.id(), 0L) + 1;
        newLatest.put(tool.id(), version);
        newTools.put(tool.id(), new StoredTool(tool.id(), scope, version, Json.write(tool)));
      }
    }

    // A variant the file leaves out runs what its base runs as well: derived again from a base the file changed. If its
    // limits no longer suit that base, it stays as it was, and the import is refused (ImportPlan.underived)
    Set<String> inFile = file.tools().stream().map(Tool::id).collect(Collectors.toSet());
    variants.forEach(
        (id, variant) -> {
          StoredTool was = tools.get(id);
          StoredTool base = newTools.get(variant.of());
          if (inFile.contains(id) || was == null || base == null || base.equals(tools.get(variant.of()))) {
            return;
          }
          Tool derived = derived(was.definition(), base.definition());
          if (derived != null && !isSame(was.definition(), derived)) {
            long version = newLatest.getOrDefault(id, 0L) + 1;
            newLatest.put(id, version);
            newTools.put(id, new StoredTool(id, was.scope(), version, Json.write(derived)));
          }
        });

    Set<String> namedIds = named.stream().map(Scope::id).collect(Collectors.toSet());

    // The file has all rules of what it names, and none of a role it doesn't have. Those of what it doesn't name stay
    Map<String, Launch> newLaunch = new TreeMap<>();
    launch.forEach(
        (scope, rules) -> {
          if (!namedIds.contains(scope)) {
            Map<String, String> roles = new TreeMap<>(rules.roles());
            roles.keySet().retainAll(newRoles.keySet());
            Launch kept = new Launch(rules.all(), rules.rolesReplace(), roles, rules.usersReplace(), rules.users());
            if (!kept.block().inherits()) {
              newLaunch.put(scope, kept);
            }
          }
        });
    file.launch()
        .forEach(
            (scope, block) -> {
              Map<String, LaunchRules.Decision> byId = new TreeMap<>();
              // The file names only its own users, so each is there
              block.users().forEach(
                  (identity, decision) -> byId.put(Objects.requireNonNull(newUsers.get(identity)).id(), decision));
              newLaunch.put(
                  scope,
                  Launch.of(
                      new LaunchRules.Block(
                          block.all(), block.rolesReplace(), block.roles(), block.usersReplace(), byId)));
            });
    Map<String, Variant> newVariants = new TreeMap<>(variants);
    file.tools().forEach(tool -> newVariants.remove(tool.id()));
    file.variants().forEach((id, variant) -> newVariants.put(id, new Variant(variant.of())));
    return new Snapshot(newUsers, newRoles, newScopes, newTools, newLatest, newLaunch, newVariants);
  }

  /** All that the file has, also as retired. */
  static List<Scope> scopesOf(ImportFile file) {
    List<Scope> scopes = new ArrayList<>();
    for (ImportFile.Zone zone : file.zones()) {
      String zoneId = ToolPath.zoneId(zone.id());
      scopes.add(
          new Scope(zoneId, "ZONE", null, zone.name(), number(zone.retired()), number(zone.recordingOptional())));
      zone.systems()
          .forEach(
              s ->
                  scopes.add(
                      new Scope(
                          ToolPath.systemId(zone.id(), s.id()), "SYSTEM", zoneId, s.name(), number(s.retired()),
                          null)));
    }
    for (Tool tool : file.tools()) {
      String parent = Objects.requireNonNull(file.paths().get(tool.id())).parentId();
      int retired = number(file.retired().contains(tool.id()));
      scopes.add(new Scope(ToolPath.toolId(tool.id()), "TOOL", parent, tool.name(), retired, null));
    }
    return scopes;
  }

  /** The variant stored as {@code variant} derived from {@code base}, or null if its limits don't suit it. */
  private static @Nullable Tool derived(String variant, String base) {
    try {
      Tool was = ToolStore.tool(variant);
      Tool newBase = ToolStore.tool(base);
      Map<String, Limit> limits = CommandResolver.limits(was);
      return Variants.problems(newBase, limits).isEmpty()
          ? Variants.derive(newBase, was.id(), was.name(), was.description(), limits)
          : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Whether {@code stored} is that definition. No if it can't be read: the tool gets a new version then. */
  private static boolean isSame(String stored, Tool tool) {
    try {
      return tool.equals(ToolStore.tool(stored));
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** Every value that's stored, by the item it belongs to, for {@link Configuration#changes}. */
  Map<Item, Map<String, Object>> items() {
    Map<Item, Map<String, Object>> items = new TreeMap<>();
    for (User user : users.values()) {
      Map<String, Object> values = new TreeMap<>();
      values.put("certIdentity", user.certIdentity());
      values.put("displayName", user.displayName());
      values.put("enabled", flag(user.enabled()));
      values.put("roles", List.copyOf(user.roles()));
      items.put(new Item("USER", user.id()), values);
    }
    for (Role role : roles.values()) {
      Map<String, Object> values = new TreeMap<>();
      put(values, "description", role.description());
      values.put("manageTerminals", flag(role.manageTerminals()));
      values.put("admin", flag(role.admin()));
      values.put("reviewer", flag(role.reviewer()));
      items.put(new Item("ROLE", role.id()), values);
    }
    for (Scope scope : scopes.values()) {
      Map<String, Object> values = new TreeMap<>();
      values.put("kind", scope.kind());
      values.put("name", scope.name());
      values.put("retired", flag(scope.retired()));
      put(values, "parent", scope.parent());
      put(values, "recordingOptional", flag(scope.recordingOptional()));
      Launch rules = launch.get(scope.id());
      if (rules != null) {
        values.put("launch", rules.values());
      }
      items.put(item(scope.id()), values);
    }
    for (StoredTool tool : tools.values()) {
      Map<String, Object> values =
          items.computeIfAbsent(item(ToolPath.toolId(tool.id())), item -> new TreeMap<>());
      values.put("scope", tool.scope());
      values.put("version", tool.version());
      Variant variant = variants.get(tool.id());
      if (variant != null) {
        values.put("variantOf", variant.of());
      }
      values.putAll(definition(tool.definition()));
    }
    return items;
  }

  /** By its id, which can't be wrong as its kind could. */
  private static Item item(String scope) {
    return new Item(scope.substring(0, Math.max(0, scope.indexOf(':'))).toUpperCase(Locale.ROOT), scope);
  }

  /** What may be shown of a definition. The values of arguments, variables and parameters may be secret. */
  private static Map<String, Object> definition(String stored) {
    try {
      Tool tool = ToolStore.tool(stored);
      Map<String, Object> values = new TreeMap<>();
      put(values, "description", tool.description());
      values.put("backend", tool.backend().name());
      put(values, "host", tool.host());
      put(values, "runAs", tool.runAs());
      put(values, "executable", tool.executable());
      values.put("args", new Hidden(tool.args()));
      Map<String, Object> env = new TreeMap<>();
      tool.env().forEach((name, value) -> env.put(name, new Hidden(value)));
      values.put("env", env);
      put(values, "container", tool.container());
      Map<String, Object> params = new TreeMap<>();
      tool.params().forEach(param -> params.put(param.name(), new Hidden(param)));
      values.put("params", params);
      // That of the form
      values.put("paramOrder", tool.params().stream().map(Tool.Param::name).toList());
      values.put("recording", tool.recording().name());
      values.put("showCommand", tool.showCommand());
      return values;
    } catch (RuntimeException e) {
      return Map.of("definition", new Hidden(stored));
    }
  }

  private static int number(boolean value) {
    return value ? 1 : 0;
  }

  /** True or false, or the number if it's neither. */
  private static @Nullable Object flag(@Nullable Integer stored) {
    return stored == null || (stored != 0 && stored != 1) ? stored : (Object) (stored == 1);
  }

  private static void put(Map<String, Object> values, String name, @Nullable Object value) {
    if (value != null) {
      values.put(name, value);
    }
  }
}
