package com.terminalia.db;

import com.terminalia.db.Configuration.Hidden;
import com.terminalia.db.Configuration.Item;
import com.terminalia.tool.Access;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import com.terminalia.tool.Variants;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
 * @param permissions of version 8, also who may launch what; since, only what roles allow of recordings
 * @param launch the launch rules of each zone, system or tool that has its own, by the scope's id
 * @param variants of each tool that is a variant, by its id
 */
record Snapshot(
    Map<String, User> users,
    Map<String, Role> roles,
    Map<String, Scope> scopes,
    Map<String, StoredTool> tools,
    Map<String, Long> latestVersions,
    List<Permission> permissions,
    Map<String, Launch> launch,
    Map<String, Variant> variants) {

  /** Without launch rules or variants, as before version 9. */
  Snapshot(
      Map<String, User> users, Map<String, Role> roles, Map<String, Scope> scopes, Map<String, StoredTool> tools,
      Map<String, Long> latestVersions, List<Permission> permissions) {
    this(users, roles, scopes, tools, latestVersions, permissions, Map.of(), Map.of());
  }

  /** The same, with these permissions and launch rules instead. */
  Snapshot withAccess(List<Permission> permissions, Map<String, Launch> launch) {
    return new Snapshot(users, roles, scopes, tools, latestVersions, permissions, launch, variants);
  }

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

    /** What's in the history. Users by their id, as the history has them elsewhere. */
    Map<String, Object> values() {
      Map<String, Object> values = new TreeMap<>();
      put(values, "all", all);
      if (rolesReplace != 0 || !roles.isEmpty()) {
        values.put("roles", Map.of("replace", flag(rolesReplace), "rules", new TreeMap<>(roles)));
      }
      if (usersReplace != 0 || !users.isEmpty()) {
        values.put("users", Map.of("replace", flag(usersReplace), "rules", new TreeMap<>(users)));
      }
      return values;
    }
  }

  /**
   * What makes a tool a variant.
   *
   * @param of its base, which it runs exactly as
   * @param role the role it was made for from a limited grant, if it was: only to find it again, never for access
   */
  record Variant(String of, @Nullable String role) {}

  /** Who may launch what, as the gateway reads it from the database. */
  LaunchRules rules() {
    LaunchRules rules = new LaunchRules();
    launch.forEach((scope, stored) -> rules.set(scope, stored.block()));
    return rules;
  }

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

    /** Each of its settings, by what it's of: launch (of version 8), ownRecordings, othersRecordings. */
    Map<String, String> settings() {
      Map<String, String> settings = new LinkedHashMap<>();
      String launch = namedLaunch();
      if (launch != null) {
        settings.put("launch", launch);
      }
      String ownSetting = named("ownRecordings", own);
      if (ownSetting != null) {
        settings.put("ownRecordings", ownSetting);
      }
      String othersSetting = named("othersRecordings", others);
      if (othersSetting != null) {
        settings.put("othersRecordings", othersSetting);
      }
      return settings;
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

  /** Which tables and columns there are: of version 9, or of version 8, before or after the upgrade's lockout. */
  enum Layout {
    V8("launch", "limits", false, false),
    /** Its launch columns renamed to keep writers of version 8 out. Only the upgrade reads them. */
    V8_RENAMED("launch_v8", "limits_v8", false, false),
    /** Between the two renamings: an upgrade, or a roll-back, that was interrupted there. */
    V8_LAUNCH_RENAMED("launch_v8", "limits", false, false),
    V8_LIMITS_RENAMED("launch", "limits_v8", false, false),
    /** All rows of role_permissions, also any without a recording setting, which an import repairs. */
    V9(null, null, true, false),
    /**
     * Only for the upgrade's validation: rows of role_permissions without a recording setting are left out, as the
     * upgrade leaves those that only had a launch setting until it has validated what it wrote.
     */
    V9_UPGRADING(null, null, true, true);

    private final @Nullable String launch;
    private final @Nullable String limits;
    private final boolean rules;
    private final boolean onlyRecordings;

    Layout(@Nullable String launch, @Nullable String limits, boolean rules, boolean onlyRecordings) {
      this.launch = launch;
      this.limits = limits;
      this.rules = rules;
      this.onlyRecordings = onlyRecordings;
    }

    /** Of version 8, with each launch column as it's named now. */
    static Layout v8(boolean launchRenamed, boolean limitsRenamed) {
      if (launchRenamed) {
        return limitsRenamed ? V8_RENAMED : V8_LAUNCH_RENAMED;
      }
      return limitsRenamed ? V8_LIMITS_RENAMED : V8;
    }

    @Nullable String launch() {
      return launch;
    }

    @Nullable String limits() {
      return limits;
    }
  }

  /** Only after {@link Configuration#lock}: until this transaction ends, nobody else changes any of it. */
  static Future<Snapshot> read(SqlClient db) {
    return read(db, Layout.V9);
  }

  /** Of version 8, the launch settings are in role_permissions, and there are no rules or variants. */
  static Future<Snapshot> read(SqlClient db, Layout layout) {
    Map<String, User> users = new TreeMap<>();
    Map<String, Role> roles = new TreeMap<>();
    Map<String, Scope> scopes = new TreeMap<>();
    Map<String, StoredTool> tools = new TreeMap<>();
    Map<String, Long> latest = new HashMap<>();
    List<Permission> permissions = new ArrayList<>();
    Map<String, Set<String>> memberships = new HashMap<>();
    Map<String, Launch> launch = new TreeMap<>();
    Map<String, Map<String, String>> roleRules = new TreeMap<>();
    Map<String, Map<String, String>> userRules = new TreeMap<>();
    Map<String, Variant> variants = new TreeMap<>();
    String permissionColumns =
        layout.rules
            ? "role_id, scope_id, NULL, NULL, own_recordings, others_recordings FROM role_permissions"
                + (layout.onlyRecordings ? " WHERE own_recordings IS NOT NULL OR others_recordings IS NOT NULL" : "")
            : "role_id, scope_id, " + layout.launch + ", " + layout.limits + ", own_recordings, others_recordings"
                + " FROM role_permissions";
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
            db, "SELECT id, description, manage_terminals, admin FROM roles",
            row ->
                roles.put(
                    row.getString(0),
                    new Role(row.getString(0), row.getString(1), row.getInteger(2), row.getInteger(3)))))
        .compose(x -> each(
            db,
            "SELECT id, kind, parent_id, name, retired, recording_optional, own_replay"
                + (layout.rules ? ", launch_all, roles_replace, users_replace" : "") + " FROM scopes",
            row -> {
              scopes.put(
                  row.getString(0),
                  new Scope(
                      row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getInteger(4),
                      row.getInteger(5), row.getInteger(6)));
              if (layout.rules) {
                launch.put(
                    row.getString(0),
                    new Launch(row.getString(7), row.getInteger(8), Map.of(), row.getInteger(9), Map.of()));
              }
            }))
        .compose(x -> each(
            db,
            "SELECT t.id, t.scope_id, t.version, v.definition"
                + (layout.rules ? ", t.variant_of, t.variant_role" : "") + ToolStore.CURRENT,
            row -> {
              tools.put(
                  row.getString(0),
                  new StoredTool(row.getString(0), row.getString(1), row.getLong(2), row.getString(3)));
              if (layout.rules && row.getString(4) != null) {
                variants.put(row.getString(0), new Variant(row.getString(4), row.getString(5)));
              }
            }))
        .compose(x -> each(
            db, "SELECT tool_id, MAX(version) FROM tool_versions GROUP BY tool_id",
            row -> latest.put(row.getString(0), row.getLong(1))))
        .compose(x -> each(
            db, "SELECT " + permissionColumns + " ORDER BY scope_id, role_id",
            row ->
                permissions.add(
                    new Permission(
                        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5)))));
    if (layout.rules) {
      read =
          read.compose(x -> each(
                  db, "SELECT scope_id, role_id, decision FROM launch_role_rules",
                  row -> roleRules.computeIfAbsent(row.getString(0), id -> new TreeMap<>())
                      .put(row.getString(1), row.getString(2))))
              .compose(x -> each(
                  db, "SELECT scope_id, user_id, decision FROM launch_user_rules",
                  row -> userRules.computeIfAbsent(row.getString(0), id -> new TreeMap<>())
                      .put(row.getString(1), row.getString(2))));
    }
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
          return new Snapshot(users, roles, scopes, tools, latest, permissions, rules, variants);
        });
  }

  private static Future<Void> each(SqlClient db, String sql, Consumer<Row> row) {
    return db.query(sql).execute().onSuccess(rows -> rows.forEach(row)).mapEmpty();
  }

  /**
   * What it is once the file is imported, as {@link ImportPlan} has it: with the launch settings of a file of format 1
   * written as rules and variants. Whether that keeps who may launch what is for {@link ImportPlan} to check.
   */
  Snapshot imported(ImportFile file) {
    Snapshot after = replacedBy(file);
    return file.format() == 1 ? LaunchMigration.migrate(after, Set.of(), after.keptBy(file)).migrated() : after;
  }

  /**
   * The tools a file of format 1 doesn't name, once it's imported: retired, they keep the rules they have. Not variants,
   * which such a file never names, as they're made of its grants.
   */
  Set<String> keptBy(ImportFile file) {
    Set<String> kept = new TreeSet<>(tools.keySet());
    kept.removeAll(variants.keySet());
    file.tools().forEach(tool -> kept.remove(tool.id()));
    return kept;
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
      if (before != null && isSame(before.definition(), tool, file.format() >= 2)) {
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
          if (derived != null && !isSame(was.definition(), derived, false)) {
            long version = newLatest.getOrDefault(id, 0L) + 1;
            newLatest.put(id, version);
            newTools.put(id, new StoredTool(id, was.scope(), version, Json.write(derived)));
          }
        });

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
    file.variants().forEach((id, variant) -> newVariants.put(id, new Variant(variant.of(), variant.generatedFor())));
    return new Snapshot(
        newUsers, newRoles, newScopes, newTools, newLatest, newPermissions, newLaunch, newVariants);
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

  /**
   * Whether {@code stored} is that definition. Launch rules took the place of explicitLaunch, so a file with them
   * doesn't have it: then it's compared as if neither had it, and only then, so that nothing else that runs is missed.
   * A file written before them still has it, for its launch settings to be migrated by.
   */
  private static boolean isSame(String stored, Tool tool, boolean withoutExplicitLaunch) {
    try {
      Tool was = ToolStore.tool(stored);
      return withoutExplicitLaunch
          ? withoutExplicitLaunch(tool).equals(withoutExplicitLaunch(was))
          : tool.equals(was);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static Tool withoutExplicitLaunch(Tool tool) {
    return new Tool(
        tool.id(), tool.name(), tool.description(), tool.backend(), tool.host(), tool.runAs(), tool.executable(),
        tool.args(), tool.env(), tool.container(), tool.params(), tool.recording(), tool.showCommand(), false);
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
        put(values, "generatedFor", variant.role());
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
