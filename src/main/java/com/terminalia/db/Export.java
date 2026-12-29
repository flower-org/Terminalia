package com.terminalia.db;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.Snapshot.Permission;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.snakeyaml.engine.v2.scanner.StreamReader;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;
import tools.jackson.dataformat.yaml.util.StringQuotingChecker;

/**
 * The configuration as an import file, at one revision. It's all there or nothing is: what's left out would be retired
 * by the next import of the file. Secrets are written as they're referred to, never resolved.
 */
public final class Export {
  private static final YAMLMapper YAML =
      YAMLMapper.builder(YAMLFactory.builder().stringQuotingChecker(new Quoting()).build())
          .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
          .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
          // Otherwise "5" would be read back as a number, which a name mustn't be
          .enable(YAMLWriteFeature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
          .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
          .build();

  /**
   * Also quotes, in double quotes where they're escaped, what YAML would read otherwise unquoted: the line breaks it has
   * besides those of Java, and what isn't printable.
   */
  private static final class Quoting extends StringQuotingChecker.Default {
    private static final long serialVersionUID = 1;

    @Override
    public boolean needToQuoteValue(String value) {
      return super.needToQuoteValue(value)
          || value
              .codePoints()
              .anyMatch(c -> c == 0x85 || c == 0x2028 || c == 0x2029 || c == 0xFEFF || !StreamReader.isPrintable(c));
    }
  }

  /** Zones, then systems, then tools. */
  private static final List<String> KINDS = List.of("ZONE", "SYSTEM", "TOOL");

  private Export() {}

  /** What can't be exported, as it can't be written so that an import would store it as it is. Nothing was written. */
  public static final class DamagedException extends RuntimeException {
    DamagedException(List<String> problems) {
      super(String.join("\n", problems));
    }
  }

  /** Changed while it was read, as only on Galera it can be. */
  private static final class ChangedException extends RuntimeException {
    ChangedException() {
      super("The configuration changed while it was read");
    }
  }

  /** As it's stored now. Fails with a DamagedException if something can't be exported. */
  public static CompletableFuture<String> of(Database database) {
    return attempt(database, 3);
  }

  private static CompletableFuture<String> attempt(Database database, int tries) {
    return database
        .transaction(Export::read)
        .exceptionallyCompose(
            error -> {
              Throwable cause = error instanceof CompletionException ? error.getCause() : error;
              return cause instanceof ChangedException && tries > 1
                  ? attempt(database, tries - 1)
                  : CompletableFuture.failedFuture(cause);
            });
  }

  /**
   * Its revision before and after everything else, read as committed: if it's the same, so is what's between. Writers
   * wait for the lock until this ends, but on another Galera node, which doesn't know of it.
   */
  private static Future<String> read(SqlClient db) {
    return revision(db)
        .compose(
            first ->
                Snapshot.read(db)
                    .compose(
                        snapshot ->
                            revision(db)
                                .compose(
                                    last ->
                                        last.equals(first)
                                            ? Future.succeededFuture(yaml(snapshot, first))
                                            : Future.failedFuture(new ChangedException()))));
  }

  private static Future<Revision> revision(SqlClient db) {
    return db.query("SELECT revision, revision_id FROM configuration WHERE id = 1 LOCK IN SHARE MODE")
        .execute()
        .map(
            rows -> {
              if (rows.size() != 1) {
                throw new IllegalStateException("The table configuration has no row");
              }
              Row row = rows.iterator().next();
              return new Revision(row.getLong(0), row.getString(1));
            });
  }

  /** The file, once it's known that importing it changes nothing. */
  static String yaml(Snapshot snapshot, Revision revision) {
    if (revision.number() == 0) {
      throw new DamagedException(List.of("nothing has been imported yet, so there's nothing to export"));
    }
    // Before anything reads the ids by their kind
    List<String> problems = identities(snapshot);
    if (!problems.isEmpty()) {
      throw new DamagedException(problems);
    }
    Map<String, Object> file = new LinkedHashMap<>();
    file.put("format", ImportFile.FORMAT);
    file.put("revision", revision.toString());
    file.put("zones", zones(snapshot, problems));
    file.put("tools", tools(snapshot, problems));
    file.put("roles", roles(snapshot, problems));
    file.put("users", users(snapshot, problems));
    if (!problems.isEmpty()) {
      throw new DamagedException(problems);
    }
    String yaml = YAML.writeValueAsString(file);
    check(snapshot, yaml);
    return yaml;
  }

  /** What every zone, system and tool must be: of one of those kinds, with an id that says so. */
  private static List<String> identities(Snapshot snapshot) {
    List<String> problems = new ArrayList<>();
    for (Snapshot.Scope scope : snapshot.scopes().values()) {
      String id = scope.id();
      boolean valid =
          switch (scope.kind()) {
            case "ZONE" -> id.startsWith(ToolPath.zoneId("")) && scope.parent() == null;
            case "SYSTEM" -> ToolPath.isParentId(id) && !id.startsWith(ToolPath.zoneId(""));
            case "TOOL" -> ToolPath.isToolId(id);
            default -> false;
          };
      if (!KINDS.contains(scope.kind())) {
        problems.add(id + " is of the kind " + scope.kind() + ", which isn't a zone, a system or a tool");
      } else if (!valid) {
        problems.add(id + " isn't the id of a " + scope.kind().toLowerCase(Locale.ROOT) + " at the top of what it's in");
      }
    }
    return problems;
  }

  /**
   * Read with the import's own parser, it must have all that's stored and nothing else, and importing it must change
   * nothing. What the import says is wrong isn't repeated, as it may quote values of the definitions.
   */
  private static void check(Snapshot snapshot, String yaml) {
    ImportFile file;
    try {
      file = ImportFile.parse(yaml);
    } catch (ImportFile.InvalidFileException e) {
      List<String> where =
          e.locations().isEmpty()
              ? List.of(ImportFile.Location.FILE.toString())
              : e.locations().stream().map(ImportFile.Location::toString).toList();
      throw new DamagedException(
          List.of(
              "an import would refuse these as they're stored: " + String.join(", ", where)
                  + ". Why isn't shown, as it could have values of their definitions in it"));
    } catch (RuntimeException e) {
      throw new DamagedException(
          List.of("what would be written can't be read back (" + e.getClass().getSimpleName() + ")"));
    }
    List<String> problems = new ArrayList<>();
    Map<String, String> written = new TreeMap<>();
    Snapshot.scopesOf(file).forEach(scope -> written.put(scope.id(), scope.kind()));
    Map<String, String> stored = new TreeMap<>();
    snapshot.scopes().values().forEach(scope -> stored.put(scope.id(), scope.kind()));
    compare("", stored.keySet(), written.keySet(), id -> id, problems);
    stored.forEach(
        (id, kind) -> {
          String other = written.get(id);
          if (other != null && !other.equals(kind)) {
            problems.add(id + " would be written as a " + other.toLowerCase(Locale.ROOT) + ", not as a "
                + kind.toLowerCase(Locale.ROOT));
          }
        });
    compare("tool ", snapshot.tools().keySet(), file.tools().stream().map(Tool::id).toList(), id -> id, problems);
    compare("role ", snapshot.roles().keySet(), file.roles().stream().map(ImportFile.Role::id).toList(), id -> id,
        problems);
    compare("user ", snapshot.users().keySet(), file.users().stream().map(ImportFile.User::certIdentity).toList(),
        id -> id, problems);
    compare(
        "role ",
        snapshot.permissions().stream().map(p -> List.of(p.role(), p.scope())).toList(),
        file.permissions().stream().map(p -> List.of(p.role(), p.scope())).toList(),
        pair -> pair.get(0) + ": access to " + pair.get(1),
        problems);
    if (!problems.isEmpty()) {
      throw new DamagedException(problems);
    }
    Snapshot again = snapshot.replacedBy(file);
    List<String> changed =
        Configuration.changes(snapshot.items(), again.items()).stream()
            .map(change -> change.item().kind().toLowerCase(Locale.ROOT) + " " + change.item().id())
            .toList();
    if (!changed.isEmpty()) {
      throw new DamagedException(
          List.of(
              "an import would change what's stored of these, so they aren't as an import writes them: "
                  + String.join(", ", changed)));
    }
  }

  /** Each that's stored must be written, and the other way round, once each. */
  private static <T> void compare(
      String what, Collection<T> stored, Collection<T> written, Function<T, String> name, List<String> problems) {
    Set<T> storedSet = new HashSet<>(stored);
    Set<T> writtenSet = new HashSet<>();
    for (T item : written) {
      if (!writtenSet.add(item)) {
        problems.add(what + name.apply(item) + " would be written twice");
      }
    }
    stored.stream()
        .filter(item -> !writtenSet.contains(item))
        .forEach(item -> problems.add(what + name.apply(item) + " is stored, but wouldn't be written"));
    written.stream()
        .filter(item -> !storedSet.contains(item))
        .distinct()
        .forEach(item -> problems.add(what + name.apply(item) + " would be written, but isn't stored"));
  }

  private static boolean flag(@Nullable Integer stored, String what, List<String> problems) {
    if (stored == null || (stored != 0 && stored != 1)) {
      problems.add(what + " is " + stored + ", which is neither true nor false");
      return false;
    }
    return stored == 1;
  }

  private static Map<String, Object> zones(Snapshot snapshot, List<String> problems) {
    Map<String, Object> zones = new LinkedHashMap<>();
    for (Snapshot.Scope zone : scopes(snapshot, "ZONE")) {
      String where = "zone " + zone.id();
      Map<String, Object> values = new LinkedHashMap<>();
      values.put("name", zone.name());
      values.put("recordingOptional", flag(zone.recordingOptional(), where + ": recordingOptional", problems));
      values.put("ownReplay", flag(zone.ownReplay(), where + ": ownReplay", problems));
      retired(values, zone, where, problems);
      launch(snapshot, values, zone.id(), where, problems);
      Map<String, Object> systems = new LinkedHashMap<>();
      for (Snapshot.Scope system : scopes(snapshot, "SYSTEM")) {
        if (zone.id().equals(system.parent())) {
          Map<String, Object> systemValues = new LinkedHashMap<>();
          systemValues.put("name", system.name());
          retired(systemValues, system, "system " + system.id(), problems);
          launch(snapshot, systemValues, system.id(), "system " + system.id(), problems);
          systems.put(ToolPath.of(system.id(), "", "").system(), systemValues);
        }
      }
      if (!systems.isEmpty()) {
        values.put("systems", systems);
      }
      zones.put(ToolPath.of(zone.id(), "", "").zone(), values);
    }
    for (Snapshot.Scope system : scopes(snapshot, "SYSTEM")) {
      Snapshot.Scope parent = system.parent() == null ? null : snapshot.scopes().get(system.parent());
      if (parent == null || !parent.kind().equals("ZONE") || !ToolPath.isIn(system.id(), parent.id())) {
        problems.add("system " + system.id() + " isn't in its zone, but in " + system.parent());
      }
    }
    return zones;
  }

  private static void retired(Map<String, Object> values, Snapshot.Scope scope, String where, List<String> problems) {
    if (scope.retired() != 0 && flag(scope.retired(), where + ": retired", problems)) {
      values.put("retired", true);
    }
  }

  /** Of that kind, by id. Their ids are those of the file, with the kind before them. */
  private static List<Snapshot.Scope> scopes(Snapshot snapshot, String kind) {
    return snapshot.scopes().values().stream().filter(scope -> scope.kind().equals(kind)).toList();
  }

  private static List<Object> tools(Snapshot snapshot, List<String> problems) {
    List<Object> tools = new ArrayList<>();
    for (Snapshot.Scope scope : scopes(snapshot, "TOOL")) {
      if (!snapshot.tools().containsKey(ToolPath.toolOf(scope.id()))) {
        problems.add(scope.id() + " has no tool");
      }
    }
    for (Snapshot.StoredTool stored : snapshot.tools().values()) {
      String where = "tool " + stored.id();
      Tool tool;
      try {
        tool = complete(ToolStore.strictTool(stored.definition()));
      } catch (RuntimeException e) {
        // Not the message: it could have the definition's values in it
        problems.add(where + ": its definition can't be read (" + e.getClass().getSimpleName() + ")");
        continue;
      }
      Snapshot.Scope scope = snapshot.scopes().get(ToolPath.toolId(stored.id()));
      if (scope == null || scope.parent() == null || !ToolPath.isParentId(scope.parent())) {
        problems.add(where + ": it isn't in a zone or a system");
        continue;
      }
      try {
        Snapshot.Variant variant = snapshot.variants().get(stored.id());
        Map<String, Object> values =
            variant == null
                ? tool(tool, ToolPath.of(scope.parent(), "", ""), scope, problems)
                : variant(snapshot, tool, variant, ToolPath.of(scope.parent(), "", ""), scope, problems);
        launch(snapshot, values, scope.id(), where, problems);
        tools.add(values);
      } catch (RuntimeException e) {
        problems.add(where + ": its definition is incomplete (" + e.getClass().getSimpleName() + ")");
      }
    }
    return tools;
  }

  /** What every definition has had: missing, it would be read as null, and written so. */
  private static Tool complete(Tool tool) {
    Stream.of(tool.id(), tool.name(), tool.backend(), tool.runAs(), tool.args(), tool.env(), tool.params(), tool.recording())
        .forEach(Objects::requireNonNull);
    tool.args().forEach(arg -> Objects.requireNonNull(arg.kind()));
    tool.params().forEach(param -> Stream.of(param.name(), param.type(), param.values()).forEach(Objects::requireNonNull));
    Tool.Container container = tool.container();
    if (container != null) {
      Stream.of(container.image(), container.network(), container.mounts()).forEach(Objects::requireNonNull);
      container.mounts().forEach(mount -> Stream.of(mount.source(), mount.target()).forEach(Objects::requireNonNull));
    }
    return tool;
  }

  private static Map<String, Object> tool(Tool tool, ToolPath path, Snapshot.Scope scope, List<String> problems) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("id", tool.id());
    values.put("name", tool.name());
    put(values, "description", tool.description());
    values.put("zone", path.zone());
    put(values, "system", path.system());
    retired(values, scope, "tool " + tool.id(), problems);
    values.put("backend", lower(tool.backend()));
    put(values, "host", tool.host());
    values.put(tool.backend() == Tool.Backend.SSH ? "remoteUser" : "runAs", tool.runAs());
    put(values, "executable", tool.executable());
    if (!tool.args().isEmpty()) {
      values.put("args", tool.args().stream().map(Export::arg).toList());
    }
    if (!tool.env().isEmpty()) {
      values.put("env", new TreeMap<>(tool.env()));
    }
    if (tool.container() != null) {
      values.put("container", container(tool.container()));
    }
    if (!tool.params().isEmpty()) {
      Map<String, Object> params = new LinkedHashMap<>();
      tool.params().forEach(param -> params.put(param.name(), param(param)));
      values.put("params", params);
    }
    values.put("recording", lower(tool.recording()));
    if (tool.showCommand()) {
      values.put("showCommand", true);
    }
    // Launch rules took the place of explicitLaunch: a definition stored before may still have it
    return values;
  }

  /** Only what's its own: all else it has of its base, which must be there to derive it from. */
  private static Map<String, Object> variant(
      Snapshot snapshot, Tool tool, Snapshot.Variant variant, ToolPath path, Snapshot.Scope scope,
      List<String> problems) {
    String where = "tool " + tool.id();
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("id", tool.id());
    values.put("name", tool.name());
    put(values, "description", tool.description());
    values.put("zone", path.zone());
    put(values, "system", path.system());
    retired(values, scope, where, problems);
    values.put("variantOf", variant.of());
    put(values, "generatedFor", variant.role());
    Map<String, Limit> own = CommandResolver.limits(tool);
    if (!snapshot.tools().containsKey(variant.of()) || snapshot.variants().containsKey(variant.of())) {
      problems.add(where + ": its base " + variant.of() + " isn't a tool that's stored, or is a variant itself");
    }
    if (own.isEmpty()) {
      problems.add(where + ": it's a variant, but narrows no parameter");
    }
    Map<String, Object> limits = new LinkedHashMap<>();
    own.forEach((name, limit) -> limits.put(name, limit(tool, name, limit)));
    values.put("limits", limits);
    return values;
  }

  /** The scope's launch rules, as a file has them: users by their identity. */
  private static void launch(
      Snapshot snapshot, Map<String, Object> values, String scope, String where, List<String> problems) {
    Snapshot.Launch rules = snapshot.launch().get(scope);
    if (rules == null) {
      return;
    }
    Map<String, String> identities = new TreeMap<>();
    snapshot.users().values().forEach(user -> identities.put(user.id(), user.certIdentity()));
    Map<String, Object> launch = new LinkedHashMap<>();
    if (rules.all() != null) {
      launch.put("all", setting(rules.all(), List.of("ALLOW", "DENY"), where + ": launch: all", problems));
    }
    tier(launch, "roles", rules.rolesReplace(), rules.roles(), id -> snapshot.roles().containsKey(id) ? id : null,
        where + ": launch: roles", problems);
    tier(launch, "users", rules.usersReplace(), rules.users(), identities::get, where + ": launch: users", problems);
    if (launch.isEmpty()) {
      problems.add(where + ": its launch rules change nothing, which an import never stores");
    }
    values.put("launch", launch);
  }

  private static void tier(
      Map<String, Object> launch, String name, int replace, Map<String, String> rules,
      Function<String, @Nullable String> target, String where, List<String> problems) {
    boolean replaced = flag(replace, where + ": replace", problems);
    if (!replaced && rules.isEmpty()) {
      return;
    }
    Map<String, Object> tier = new LinkedHashMap<>();
    if (replaced) {
      tier.put("mode", "replace");
    }
    if (!rules.isEmpty()) {
      Map<String, Object> written = new TreeMap<>();
      rules.forEach(
          (id, decision) -> {
            String as = target.apply(id);
            if (as == null) {
              problems.add(where + ": " + id + " isn't stored");
            } else {
              written.put(as, setting(decision, List.of("ALLOW", "DENY"), where + ": " + as, problems));
            }
          });
      tier.put("rules", written);
    }
    launch.put(name, tier);
  }

  private static Object arg(Tool.Arg arg) {
    if (arg.kind() == Tool.Arg.Kind.TEXT && !arg.hidden()) {
      return Objects.requireNonNull(arg.text());
    }
    Map<String, Object> values = new LinkedHashMap<>();
    switch (arg.kind()) {
      case TEXT -> values.put("constant", Objects.requireNonNull(arg.text()));
      case FLAG -> values.put("flag", Objects.requireNonNull(arg.text()));
      case OPTION, JOINED -> values.put("option", Objects.requireNonNull(arg.text()));
      case PARAM -> {}
    }
    if (arg.kind() != Tool.Arg.Kind.TEXT) {
      values.put("param", Objects.requireNonNull(arg.param()));
    }
    if (arg.kind() == Tool.Arg.Kind.JOINED) {
      values.put("joined", true);
    }
    if (arg.hidden()) {
      values.put("hidden", true);
    }
    return values;
  }

  private static Map<String, Object> container(Tool.Container container) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("image", container.image());
    values.put("network", container.network());
    if (!container.mounts().isEmpty()) {
      List<Object> mounts = new ArrayList<>();
      for (Tool.Mount mount : container.mounts()) {
        Map<String, Object> each = new LinkedHashMap<>();
        each.put("source", mount.source());
        each.put("target", mount.target());
        if (mount.writable()) {
          each.put("writable", true);
        }
        mounts.add(each);
      }
      values.put("mounts", mounts);
    }
    put(values, "memory", container.memory());
    put(values, "pids", container.pids());
    if (container.writable()) {
      values.put("writable", true);
    }
    return values;
  }

  private static Map<String, Object> param(Tool.Param param) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("type", lower(param.type()));
    put(values, "label", param.label());
    put(values, "description", param.description());
    // What it would be without the setting
    if (!param.optional() && param.required() != (param.defaultValue() == null)) {
      values.put("required", param.required());
    }
    if (param.sensitive()) {
      values.put("sensitive", true);
    }
    put(values, "default", param.defaultValue() == null ? null : value(param.type(), param.defaultValue()));
    put(values, "min", number(param.type(), param.min()));
    put(values, "max", number(param.type(), param.max()));
    put(values, "maxLength", param.maxLength());
    put(values, "pattern", param.pattern());
    if (!param.values().isEmpty()) {
      values.put("values", param.values());
    }
    if (param.allowLeadingDash()) {
      values.put("allowLeadingDash", true);
    }
    if (param.optional()) {
      values.put("optional", true);
      if (!param.startsOmitted()) {
        values.put("included", true);
      }
    }
    if (!param.suggestions().isEmpty()) {
      values.put("suggestions", param.suggestions().stream().map(value -> value(param.type(), value)).toList());
    }
    return values;
  }

  /** As the import reads it: a number or true or false for those types, not text. */
  private static Object value(Tool.Type type, String text) {
    return switch (type) {
      case STRING, ENUM -> text;
      case BOOLEAN -> {
        if (!text.equals("true") && !text.equals("false")) {
          throw new IllegalArgumentException("Not a boolean");
        }
        yield Boolean.valueOf(text);
      }
      case INTEGER -> new BigInteger(text);
      case NUMBER -> new BigDecimal(text);
    };
  }

  private static @Nullable Object number(Tool.Type type, @Nullable BigDecimal number) {
    if (number == null) {
      return null;
    }
    return type == Tool.Type.INTEGER ? number.toBigIntegerExact() : number;
  }

  private static Map<String, Object> roles(Snapshot snapshot, List<String> problems) {
    Map<String, List<Permission>> access = new TreeMap<>();
    snapshot.permissions().forEach(p -> access.computeIfAbsent(p.role(), role -> new ArrayList<>()).add(p));
    Map<String, Object> roles = new LinkedHashMap<>();
    for (Snapshot.Role role : snapshot.roles().values()) {
      String where = "role " + role.id();
      Map<String, Object> values = new LinkedHashMap<>();
      put(values, "description", role.description());
      if (flag(role.manageTerminals(), where + ": manageTerminals", problems)) {
        values.put("manageTerminals", true);
      }
      if (flag(role.admin(), where + ": admin", problems)) {
        values.put("admin", true);
      }
      List<Object> entries = new ArrayList<>();
      access.getOrDefault(role.id(), List.of()).stream()
          .sorted(
              Comparator.comparingInt((Permission p) -> KINDS.indexOf(kind(snapshot, p.scope())))
                  .thenComparing(Permission::scope))
          .forEach(p -> entries.add(entry(snapshot, p, problems)));
      if (!entries.isEmpty()) {
        values.put("access", entries);
      }
      roles.put(role.id(), values);
    }
    return roles;
  }

  private static String kind(Snapshot snapshot, String scope) {
    Snapshot.Scope stored = snapshot.scopes().get(scope);
    return stored == null ? "" : stored.kind();
  }

  private static Map<String, Object> entry(Snapshot snapshot, Permission permission, List<String> problems) {
    String where = "role " + permission.role() + ": access to " + permission.scope();
    Map<String, Object> values = new LinkedHashMap<>();
    String scope = permission.scope();
    switch (kind(snapshot, scope)) {
      case "ZONE" -> values.put("zone", ToolPath.of(scope, "", "").zone());
      case "SYSTEM" -> {
        ToolPath path = ToolPath.of(scope, "", "");
        values.put("zone", path.zone());
        values.put("system", Objects.requireNonNull(path.system()));
      }
      case "TOOL" -> values.put("tool", ToolPath.toolOf(scope));
      default -> problems.add(where + ": there's no such zone, system or tool");
    }
    if (permission.launch() != null || permission.limits() != null) {
      // Of version 8: the upgrade writes them as launch rules and variants
      problems.add(where + ": it has a launch setting or limits, which launch rules have taken the place of");
    }
    List<String> levels = List.of("NONE", "REPLAY", "DOWNLOAD");
    if (permission.own() != null) {
      values.put("ownRecordings", setting(permission.own(), levels, where + ": ownRecordings", problems));
    }
    if (permission.others() != null) {
      values.put("othersRecordings", setting(permission.others(), levels, where + ": othersRecordings", problems));
    }
    if (permission.isEmpty()) {
      problems.add(where + ": it has no settings");
    }
    return values;
  }

  private static String setting(String stored, List<String> valid, String what, List<String> problems) {
    if (!valid.contains(stored)) {
      problems.add(what + " is " + stored + ", which isn't one of " + valid);
    }
    return stored.toLowerCase(Locale.ROOT);
  }

  /** A list of values, or a range. */
  private static Object limit(Tool tool, String name, Limit limit) {
    Tool.Param param =
        tool.params().stream()
            .filter(p -> p.name().equals(name))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("No parameter"));
    if (limit.values() != null) {
      return limit.values().stream().map(value -> value(param.type(), value)).toList();
    }
    Map<String, Object> range = new LinkedHashMap<>();
    put(range, "min", number(param.type(), limit.min()));
    put(range, "max", number(param.type(), limit.max()));
    return range;
  }

  private static List<Object> users(Snapshot snapshot, List<String> problems) {
    List<Object> users = new ArrayList<>();
    for (Snapshot.User user : snapshot.users().values()) {
      Map<String, Object> values = new LinkedHashMap<>();
      values.put("certIdentity", user.certIdentity());
      values.put("displayName", user.displayName());
      if (!user.roles().isEmpty()) {
        values.put("roles", List.copyOf(user.roles()));
      }
      if (!flag(user.enabled(), "user " + user.certIdentity() + ": enabled", problems)) {
        values.put("enabled", false);
      }
      users.add(values);
    }
    return users;
  }

  private static String lower(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }

  private static void put(Map<String, Object> values, String name, @Nullable Object value) {
    if (value != null) {
      values.put(name, value);
    }
  }
}
