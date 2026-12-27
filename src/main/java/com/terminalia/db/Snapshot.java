package com.terminalia.db;

import com.terminalia.db.Configuration.Hidden;
import com.terminalia.db.Configuration.Item;
import com.terminalia.tool.Access;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * All users, roles, permissions, zones, systems and tools, just as they're stored, or as they will be. What's stored may
 * not be valid: that's why what is true or false is a number here. Other numbers than 1 and 0 don't mean the same to
 * every query, so they count as a change, and an import replaces them.
 *
 * @param users by the identity in their certificate
 * @param scopes by id, like roles and tools
 * @param latestVersions of each tool's definitions, the number of the last. The tool may have an earlier one
 */
record Snapshot(
    Map<String, User> users,
    Map<String, Role> roles,
    Map<String, Scope> scopes,
    Map<String, StoredTool> tools,
    Map<String, Long> latestVersions,
    List<Permission> permissions) {

  record User(String id, String certIdentity, String displayName, int enabled, Set<String> roles) {}

  record Role(String id, @Nullable String description, int manageTerminals, int admin) {
    static Role of(ImportFile.Role role) {
      return new Role(role.id(), role.description(), number(role.manageTerminals()), number(role.admin()));
    }

    /** As when its users sign in. */
    boolean isAdmin() {
      return admin != 0;
    }
  }

  /** A row of the table with that name. */
  record Scope(
      String id, String kind, @Nullable String parent, String name, int retired, @Nullable Integer recordingOptional,
      @Nullable Integer ownReplay) {
    boolean isRetired() {
      return retired != 0;
    }

    Scope asRetired() {
      return new Scope(id, kind, parent, name, 1, recordingOptional, ownReplay);
    }
  }

  /** A row of tools, with the definition of its version. */
  record StoredTool(String id, String scope, long version, String definition) {}

  /** A row of role_permissions, as it's stored: it may not be valid. */
  record Permission(
      String role, String scope, @Nullable String launch, @Nullable String limits, @Nullable String own,
      @Nullable String others) {
    static Permission of(ImportFile.Permission permission) {
      Access.Launch launch = permission.launch();
      Access.Level own = permission.ownRecordings();
      Access.Level others = permission.othersRecordings();
      return new Permission(
          permission.role(), permission.scope(), launch == null ? null : launch.allowed() ? "ALLOW" : "NONE",
          launch == null || launch.limits() == null ? null : Json.write(launch.limits()),
          own == null ? null : own.name(), others == null ? null : others.name());
    }

    /** This, but with the limits written as {@code stored} has them if they mean the same. */
    Permission like(@Nullable Permission stored) {
      if (limits == null || stored == null || stored.limits() == null) {
        return this;
      }
      try {
        return ToolStore.limits(limits).equals(ToolStore.limits(stored.limits()))
            ? new Permission(role, scope, launch, stored.limits(), own, others)
            : this;
      } catch (RuntimeException e) {
        // What's stored can't be read
        return this;
      }
    }

    /** An import never writes such a row. */
    boolean isEmpty() {
      return launch == null && limits == null && own == null && others == null;
    }

    /** What's in the history: which parameters are limited, but not to what. */
    Map<String, Object> values() {
      Map<String, Object> values = new TreeMap<>();
      put(values, "launch", launch);
      put(values, "limits", limits == null ? null : hidden(limits));
      put(values, "ownRecordings", own);
      put(values, "othersRecordings", others);
      if (values.isEmpty()) {
        // It allows nothing, but it's there
        values.put("empty", true);
      }
      return values;
    }

    private static Object hidden(String limits) {
      try {
        Map<String, Object> byParameter = new TreeMap<>();
        for (Map.Entry<String, Limit> limit : ToolStore.limits(limits).entrySet()) {
          byParameter.put(limit.getKey(), new Hidden(limit.getValue()));
        }
        return byParameter.isEmpty() ? new Hidden(limits) : byParameter;
      } catch (RuntimeException e) {
        return new Hidden(limits);
      }
    }

    /** Null if it has none of these settings. */
    private @Nullable String named(@Nullable String... settings) {
      String all = Arrays.stream(settings).filter(Objects::nonNull).collect(Collectors.joining(", "));
      return all.isEmpty() ? null : role + " on " + scope + " (" + all + ")";
    }

    private static @Nullable String named(String setting, @Nullable String value) {
      return value == null ? null : setting + ": " + value.toLowerCase(Locale.ROOT);
    }

    private @Nullable String namedLaunch() {
      return launch == null || limits == null ? named("launch", launch) : named("launch", launch) + ", with limits";
    }

    Stream<String> named() {
      return Stream.ofNullable(
          named(namedLaunch(), named("ownRecordings", own), named("othersRecordings", others)));
    }

    /** What would be inherited, or not limited any more, with {@code now} instead of this. */
    Stream<String> dropped(@Nullable Permission now) {
      boolean unlimited = limits != null && now != null && now.limits() == null && "ALLOW".equals(now.launch());
      return Stream.ofNullable(
          named(
              now == null || now.launch() == null ? namedLaunch() : unlimited ? "limits" : null,
              now == null || now.own() == null ? named("ownRecordings", own) : null,
              now == null || now.others() == null ? named("othersRecordings", others) : null));
    }
  }

  /**
   * What users with these roles may do, as the gateway reads it from the database: {@link ToolStore#permitted} for
   * launches, {@link ToolStore#recordingAccess} for recordings, with every zone and system, also those retired.
   */
  Access access(Set<String> roles) {
    Access access = new Access();
    for (Scope scope : scopes.values()) {
      if (scope.kind().equals("ZONE") || scope.kind().equals("SYSTEM")) {
        access.addPlace(scope.id());
        if (Integer.valueOf(1).equals(scope.ownReplay())) {
          access.setOwnReplay(scope.id());
        }
      }
    }
    for (Permission p : permissions) {
      if (!roles.contains(p.role())) {
        continue;
      }
      Access.Launch launch = ToolStore.launch(p.role(), p.scope(), p.launch(), p.limits());
      if (launch != null) {
        access.setLaunch(p.role(), p.scope(), launch);
      }
      if (p.own() != null || p.others() != null) {
        access.setRecordings(
            p.role(), p.scope(), ToolStore.level(p.role(), p.scope(), p.own()),
            ToolStore.level(p.role(), p.scope(), p.others()));
      }
    }
    return access;
  }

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

  static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());

  /** Only after {@link Configuration#lock}: until this transaction ends, nobody else changes any of it. */
  static Future<Snapshot> read(SqlClient db) {
    Map<String, User> users = new TreeMap<>();
    Map<String, Role> roles = new TreeMap<>();
    Map<String, Scope> scopes = new TreeMap<>();
    Map<String, StoredTool> tools = new TreeMap<>();
    Map<String, Long> latest = new HashMap<>();
    List<Permission> permissions = new ArrayList<>();
    Map<String, Set<String>> memberships = new HashMap<>();
    return each(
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
            db, "SELECT id, description, manage_terminals, admin FROM roles",
            row ->
                roles.put(
                    row.getString(0),
                    new Role(row.getString(0), row.getString(1), row.getInteger(2), row.getInteger(3)))))
        .compose(x -> each(
            db, "SELECT id, kind, parent_id, name, retired, recording_optional, own_replay FROM scopes",
            row ->
                scopes.put(
                    row.getString(0),
                    new Scope(
                        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getInteger(4),
                        row.getInteger(5), row.getInteger(6)))))
        .compose(x -> each(
            db, "SELECT t.id, t.scope_id, t.version, v.definition" + ToolStore.CURRENT,
            row ->
                tools.put(
                    row.getString(0),
                    new StoredTool(row.getString(0), row.getString(1), row.getLong(2), row.getString(3)))))
        .compose(x -> each(
            db, "SELECT tool_id, MAX(version) FROM tool_versions GROUP BY tool_id",
            row -> latest.put(row.getString(0), row.getLong(1))))
        .compose(x -> each(
            db,
            "SELECT role_id, scope_id, launch, limits, own_recordings, others_recordings FROM role_permissions"
                + " ORDER BY scope_id, role_id",
            row ->
                permissions.add(
                    new Permission(
                        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5)))))
        .map(x -> new Snapshot(users, roles, scopes, tools, latest, permissions));
  }

  private static Future<Void> each(SqlClient db, String sql, Consumer<Row> row) {
    return db.query(sql).execute().onSuccess(rows -> rows.forEach(row)).mapEmpty();
  }

  /**
   * What it is once the file is imported. Users that aren't in it are disabled, roles that aren't are gone, and scopes
   * that aren't are retired, with the permissions of roles that are still there. For a scope the file has, also as
   * retired, it has all the permissions. What means the same stays as it's stored, so that it doesn't count as a change.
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

    Set<String> namedIds = named.stream().map(Scope::id).collect(Collectors.toSet());
    Map<List<String>, Permission> stored =
        permissions.stream().collect(Collectors.toMap(p -> List.of(p.role(), p.scope()), p -> p));
    List<Permission> newPermissions = new ArrayList<>();
    file.permissions().stream()
        .map(Permission::of)
        .forEach(p -> newPermissions.add(p.like(stored.get(List.of(p.role(), p.scope())))));
    permissions.stream()
        .filter(p -> newRoles.containsKey(p.role()) && !namedIds.contains(p.scope()) && !p.isEmpty())
        .forEach(newPermissions::add);
    return new Snapshot(newUsers, newRoles, newScopes, newTools, newLatest, newPermissions);
  }

  /** All that the file has, also as retired. */
  static List<Scope> scopesOf(ImportFile file) {
    List<Scope> scopes = new ArrayList<>();
    for (ImportFile.Zone zone : file.zones()) {
      String zoneId = ToolPath.zoneId(zone.id());
      scopes.add(
          new Scope(
              zoneId, "ZONE", null, zone.name(), number(zone.retired()), number(zone.recordingOptional()),
              number(zone.ownReplay())));
      zone.systems()
          .forEach(
              s ->
                  scopes.add(
                      new Scope(
                          ToolPath.systemId(zone.id(), s.id()), "SYSTEM", zoneId, s.name(), number(s.retired()), null,
                          null)));
    }
    for (Tool tool : file.tools()) {
      String parent = Objects.requireNonNull(file.paths().get(tool.id())).parentId();
      int retired = number(file.retired().contains(tool.id()));
      scopes.add(new Scope(ToolPath.toolId(tool.id()), "TOOL", parent, tool.name(), retired, null, null));
    }
    return scopes;
  }

  /** No if the stored one can't be read: the tool gets a new version then. */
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
    Map<String, Map<String, Object>> access = new HashMap<>();
    for (Permission permission : permissions) {
      access.computeIfAbsent(permission.role(), role -> new TreeMap<>()).put(permission.scope(), permission.values());
    }
    for (Role role : roles.values()) {
      Map<String, Object> values = new TreeMap<>();
      put(values, "description", role.description());
      values.put("manageTerminals", flag(role.manageTerminals()));
      values.put("admin", flag(role.admin()));
      values.put("access", access.getOrDefault(role.id(), Map.of()));
      items.put(new Item("ROLE", role.id()), values);
    }
    for (Scope scope : scopes.values()) {
      Map<String, Object> values = new TreeMap<>();
      values.put("kind", scope.kind());
      values.put("name", scope.name());
      values.put("retired", flag(scope.retired()));
      put(values, "parent", scope.parent());
      put(values, "recordingOptional", flag(scope.recordingOptional()));
      put(values, "ownReplay", flag(scope.ownReplay()));
      items.put(item(scope.id()), values);
    }
    for (StoredTool tool : tools.values()) {
      Map<String, Object> values =
          items.computeIfAbsent(item(ToolPath.toolId(tool.id())), item -> new TreeMap<>());
      values.put("scope", tool.scope());
      values.put("version", tool.version());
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
      values.put("explicitLaunch", tool.explicitLaunch());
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
