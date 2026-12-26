package com.terminalia.tool;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.terminalia.tool.Tool.Arg;
import com.terminalia.tool.Tool.Container;
import com.terminalia.tool.Tool.Mount;
import com.terminalia.tool.Tool.Param;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The YAML file administrators define users, roles, zones and tools in, validated as a whole. */
public record ImportFile(
    List<Role> roles,
    List<User> users,
    /* There's always the general one */
    List<Zone> zones,
    List<Tool> tools,
    /* Where each tool is, by its id */
    Map<String, ToolPath> paths,
    List<Permission> permissions) {
  public record Role(
      String id,
      @Nullable String description,
      boolean viewRecordings,
      boolean downloadRecordings,
      boolean manageTerminals) {}

  public record User(String certIdentity, String displayName, List<String> roles, boolean enabled) {}

  /** What a role allows for a zone, system or tool, by its id in {@link ToolPath}. */
  public record Permission(String role, String scope, Access.Launch launch) {}

  /** {@code recordingOptional}: whether its tools may do without a recording. */
  public record Zone(String id, String name, boolean recordingOptional, List<SystemGroup> systems) {}

  public record SystemGroup(String id, String name) {}

  /** What's wrong with the file, all of it at once. */
  public static class InvalidFileException extends RuntimeException {
    InvalidFileException(List<String> errors) {
      super(String.join("\n", errors));
    }
  }

  // The file as written: everything may be missing
  private record RawFile(
      @Nullable Map<String, RawRole> roles,
      @Nullable List<RawUser> users,
      @Nullable Map<String, RawZone> zones,
      @Nullable List<RawTool> tools) {}

  private record RawRole(
      @Nullable String description,
      @Nullable Boolean viewRecordings,
      @Nullable Boolean downloadRecordings,
      @Nullable Boolean manageTerminals,
      @Nullable List<@Nullable RawAccess> access) {}

  // As nodes, which tell a key without a value from one that isn't there: that could be a mistake, and allow more
  private record RawAccess(
      @Nullable JsonNode zone,
      @Nullable JsonNode system,
      @Nullable JsonNode tool,
      @Nullable String launch,
      @Nullable JsonNode limits) {}

  private record RawUser(
      @Nullable String certIdentity, @Nullable String displayName, @Nullable List<String> roles, @Nullable Boolean enabled) {}

  private record RawZone(
      @Nullable String name, @Nullable Boolean recordingOptional, @Nullable Map<String, RawSystem> systems) {}

  private record RawSystem(@Nullable String name) {}

  private record RawMount(@Nullable String source, @Nullable String target, @Nullable Boolean writable) {}

  private record RawContainer(
      @Nullable String image,
      @Nullable String network,
      @Nullable List<RawMount> mounts,
      @Nullable String memory,
      @Nullable Integer pids,
      @Nullable Boolean writable) {}

  private record RawParam(
      @Nullable String label,
      @Nullable String description,
      Tool.@Nullable Type type,
      @Nullable Boolean required,
      @Nullable Boolean sensitive,
      @JsonProperty("default") @Nullable JsonNode defaultValue,
      @Nullable BigDecimal min,
      @Nullable BigDecimal max,
      @Nullable Integer maxLength,
      @Nullable String pattern,
      @Nullable List<String> values,
      @Nullable Boolean allowLeadingDash,
      @Nullable Boolean optional,
      @Nullable Boolean included,
      @Nullable List<JsonNode> suggestions) {}

  private record RawArg(
      @Nullable String constant,
      @Nullable String flag,
      @Nullable String option,
      @Nullable String param,
      @Nullable Boolean joined,
      @Nullable Boolean hidden) {}

  /** An argument is either text, just as it's written in the file, or what a {@link RawArg} has. */
  @JsonDeserialize(using = RawEntryReader.class)
  private record RawEntry(@Nullable String text, @Nullable RawArg arg) {}

  private static final class RawEntryReader extends ValueDeserializer<RawEntry> {
    @Override
    public RawEntry deserialize(JsonParser parser, DeserializationContext context) {
      return parser.currentToken() == JsonToken.START_OBJECT
          ? new RawEntry(null, context.readValue(parser, RawArg.class))
          : new RawEntry(context.readValue(parser, String.class), null);
    }
  }

  private record RawTool(
      @Nullable String id,
      @Nullable String name,
      @Nullable String description,
      Tool.@Nullable Backend backend,
      @Nullable String host,
      @Nullable String runAs,
      @Nullable String remoteUser,
      @Nullable String executable,
      @Nullable List<@Nullable RawEntry> args,
      @Nullable Map<String, String> env,
      @Nullable RawContainer container,
      @Nullable Map<String, RawParam> params,
      Tool.@Nullable Recording recording,
      @Nullable Boolean showCommand,
      @Nullable JsonNode explicitLaunch,
      @Nullable JsonNode zone,
      @Nullable JsonNode system) {}

  private static final YAMLMapper YAML =
      YAMLMapper.builder()
          // Otherwise numbers are rounded, and of two limits with the same name one is silently dropped
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
          // A misspelt key must not silently drop a limit
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();

  private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
  private static final Pattern ACCOUNT = Pattern.compile("[a-z_][a-z0-9_-]{0,31}");
  private static final Pattern HOST = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,240}(:[0-9]{1,5})?");
  // [registry[:port]/]path[:tag][@digest]: no transport, such as docker:// or oci:/path, which could fetch an image
  private static final Pattern IMAGE =
      Pattern.compile(
          "([A-Za-z0-9][A-Za-z0-9.-]*(:[0-9]{1,5})?/)?[a-z0-9]+([._/-]+[a-z0-9]+)*(:[A-Za-z0-9_][A-Za-z0-9._-]{0,127})?"
              + "(@sha256:[0-9a-f]{64})?");
  private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
  private static final Pattern NETWORK = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
  private static final Pattern MEMORY = Pattern.compile("[0-9]{1,12}[bkmg]?");
  private static final Pattern MOUNT = Pattern.compile("/[^:,\\p{Cntrl}]*");

  public static ImportFile parse(String yaml) {
    RawFile raw = YAML.readValue(yaml, RawFile.class);
    return new Validator().validate(raw);
  }

  private static final class Validator {
    private final List<String> errors = new ArrayList<>();

    private void require(boolean condition, String error) {
      if (!condition) {
        errors.add(error);
      }
    }

    private String matching(@Nullable String value, Pattern pattern, String what) {
      require(value != null && pattern.matcher(value).matches(), what + " is missing or not valid: " + value);
      return value == null ? "" : value;
    }

    ImportFile validate(RawFile raw) {
      List<Role> roles = new ArrayList<>();
      or(raw.roles(), Map.<String, RawRole>of())
          .forEach(
              (id, role) -> {
                matching(id, ID, "role id");
                roles.add(
                    role == null
                        ? new Role(id, null, false, false, false)
                        : new Role(
                            id, role.description(), or(role.viewRecordings(), false),
                            or(role.downloadRecordings(), false), or(role.manageTerminals(), false)));
              });
      Set<String> roleIds = roles.stream().map(Role::id).collect(Collectors.toSet());

      List<User> users = new ArrayList<>();
      for (RawUser user : or(raw.users(), List.<RawUser>of())) {
        String identity = or(user.certIdentity(), "");
        require(!identity.isBlank() && identity.length() <= 512, "a user's certIdentity is missing or too long");
        List<String> userRoles = or(user.roles(), List.<String>of()).stream().distinct().toList();
        userRoles.forEach(r -> require(roleIds.contains(r), "user " + identity + ": no role " + r));
        users.add(new User(identity, or(user.displayName(), identity), userRoles, or(user.enabled(), true)));
      }
      unique(users, User::certIdentity, "user");

      List<Zone> zones = zones(or(raw.zones(), Map.<String, RawZone>of()));
      List<Tool> tools = new ArrayList<>();
      Map<String, ToolPath> paths = new LinkedHashMap<>();
      for (RawTool rawTool : or(raw.tools(), List.<RawTool>of())) {
        Tool tool = tool(rawTool);
        tools.add(tool);
        ToolPath path = path(tool, rawTool, zones);
        if (path != null) {
          paths.put(tool.id(), path);
        }
      }
      unique(tools, Tool::id, "tool");
      List<Permission> permissions = new ArrayList<>();
      or(raw.roles(), Map.<String, RawRole>of())
          .forEach(
              (role, settings) -> {
                if (settings != null) {
                  or(settings.access(), List.<@Nullable RawAccess>of())
                      .forEach(access -> add(permissions, role, access, zones, tools));
                }
              });
      unique(permissions, p -> p.role() + " for " + p.scope(), "access of role");
      if (!errors.isEmpty()) {
        throw new InvalidFileException(errors);
      }
      return new ImportFile(roles, users, zones, tools, paths, permissions);
    }

    /** Null only if the key isn't there. */
    private @Nullable String given(@Nullable JsonNode node, String what) {
      if (node == null) {
        return null;
      }
      require(isScalar(node) && !node.asString().isBlank(), what + " has no value. Leave it out if it isn't needed");
      return isScalar(node) ? node.asString() : "";
    }

    private static boolean isScalar(JsonNode node) {
      return node.isValueNode() && !node.isNull();
    }

    private void add(
        List<Permission> permissions, String role, @Nullable RawAccess raw, List<Zone> zones, List<Tool> tools) {
      if (raw == null) {
        errors.add("role " + role + ": an entry of access is empty");
        return;
      }
      String toolId = given(raw.tool(), "role " + role + ": tool in access");
      String zoneId = given(raw.zone(), "role " + role + ": zone in access");
      String systemId = given(raw.system(), "role " + role + ": system in access");
      String place = toolId != null ? "tool " + toolId : "zone " + zoneId;
      String where = "role " + role + ": access to " + place + (systemId == null ? "" : ", system " + systemId);
      Tool tool = tools.stream().filter(t -> t.id().equals(toolId)).findFirst().orElse(null);
      Zone zone = zones.stream().filter(z -> z.id().equals(zoneId)).findFirst().orElse(null);
      if ((toolId == null) == (zoneId == null) || (toolId != null && systemId != null)) {
        errors.add(where + ": must name a tool, or a zone, or a zone and a system in it");
      } else if (toolId == null ? zone == null : tool == null) {
        errors.add(where + ": there's no such " + (toolId == null ? "zone" : "tool"));
      } else if (zone != null && systemId != null && zone.systems().stream().noneMatch(s -> s.id().equals(systemId))) {
        errors.add(where + ": there's no such system");
      } else if (raw.launch() == null || !(raw.launch().equals("allow") || raw.launch().equals("none"))) {
        errors.add(where + ": launch must be allow or none. Leave the entry out to inherit it");
      } else {
        String scope = tool != null ? ToolPath.toolId(tool.id()) : ToolPath.parentId(or(zoneId, ""), systemId);
        boolean allowed = raw.launch().equals("allow");
        require(
            raw.limits() == null || (allowed && tool != null),
            where + ": limits are only for a tool, with launch: allow");
        Map<String, Limit> limits = raw.limits() == null || tool == null ? null : limits(tool, raw.limits(), where);
        permissions.add(new Permission(role, scope, new Access.Launch(allowed, limits)));
      }
    }

    private Map<String, Limit> limits(Tool tool, JsonNode raw, String where) {
      Map<String, Limit> limits = new LinkedHashMap<>();
      require(raw.isObject() && !raw.isEmpty(), where + ": limits must have parameters. Leave them out for no limits");
      raw.properties()
          .forEach(
              entry -> {
                Limit limit = limit(tool, entry.getKey(), entry.getValue(), where + ", limit " + entry.getKey());
                if (limit != null) {
                  limits.put(entry.getKey(), limit);
                }
              });
      return limits;
    }

    private Tool tool(RawTool raw) {
      String id = matching(raw.id(), ID, "tool id");
      String where = "tool " + id + ": ";
      Tool.Backend backend = or(raw.backend(), Tool.Backend.LOCAL);
      boolean ssh = backend == Tool.Backend.SSH;
      boolean podman = backend == Tool.Backend.PODMAN;

      String account = matching(ssh ? raw.remoteUser() : raw.runAs(), ACCOUNT, where + (ssh ? "remoteUser" : "runAs"));
      require(!account.equals("root"), where + "must not run as root");
      require((ssh ? raw.runAs() : raw.remoteUser()) == null, where + "use remoteUser for ssh, and runAs otherwise");
      require(ssh == (raw.host() != null), where + "host is for ssh, which needs it");
      if (raw.host() != null) {
        matching(raw.host(), HOST, where + "host");
      }
      require(podman == (raw.container() != null), where + "container is for podman, which needs it");
      JsonNode explicit = raw.explicitLaunch();
      require(explicit == null || explicit.isBoolean(), where + "explicitLaunch must be true or false");
      boolean explicitLaunch = explicit == null ? podman : explicit.isBoolean() && explicit.booleanValue();
      require(!podman || explicitLaunch, where + "explicitLaunch is always on for podman");
      String executable = raw.executable();
      require(executable == null ? podman : executable.startsWith("/"), where + "executable must be an absolute path");

      List<Param> params = new ArrayList<>();
      or(raw.params(), Map.<String, RawParam>of()).forEach((name, param) -> params.add(param(where, name, param)));
      Map<String, Param> byName = params.stream().collect(Collectors.toMap(Param::name, Function.identity()));
      Set<String> used = new HashSet<>();
      List<Arg> args = new ArrayList<>();
      for (RawEntry entry : or(raw.args(), List.<@Nullable RawEntry>of())) {
        args.add(arg(where, entry, byName, used));
      }
      Map<String, String> env = or(raw.env(), Map.<String, String>of());
      env.forEach((name, value) -> {
        require(ENV_NAME.matcher(name).matches(), where + "the name of environment variable " + name + " isn't valid");
        Matcher matcher = CommandResolver.PLACEHOLDER.matcher(or(value, ""));
        while (matcher.find()) {
          require(
              matcher.group(1).startsWith(CommandResolver.SECRET),
              where + "environment variable " + name + " can only have secrets in it, not " + matcher.group());
        }
        require(value != null, where + "environment variable " + name + " has no value");
      });
      byName.keySet().forEach(name -> require(used.contains(name), where + "parameter " + name + " isn't used in args"));
      return new Tool(
          id,
          or(raw.name(), id),
          raw.description(),
          backend,
          raw.host(),
          account,
          executable,
          args,
          env,
          raw.container() == null ? null : container(where, raw.container()),
          params,
          or(raw.recording(), Tool.Recording.REQUIRED),
          or(raw.showCommand(), false),
          explicitLaunch);
    }

    /** Words with a space between them, without other spaces, control characters or ones without a width. */
    private static final Pattern GROUP_NAME =
        Pattern.compile("[^\\p{Z}\\p{Cc}\\p{Cf}]+( [^\\p{Z}\\p{Cc}\\p{Cf}]+)*");

    private String groupName(String what, @Nullable String name, String fallback) {
      require(
          name == null || (name.length() <= 64 && GROUP_NAME.matcher(name).matches()),
          what + ": the name must be 1 to 64 characters, with single spaces between words and no invisible characters");
      return or(name, fallback);
    }

    private List<Zone> zones(Map<String, RawZone> raw) {
      List<Zone> zones = new ArrayList<>();
      raw.forEach((id, zone) -> zones.add(zone(id, zone)));
      if (!raw.containsKey(ToolPath.GENERAL)) {
        zones.add(zone(ToolPath.GENERAL, null));
      }
      // Users only see the names
      unique(zones, Zone::name, "a zone named");
      return zones;
    }

    private Zone zone(String id, @Nullable RawZone raw) {
      String where = "zone " + matching(id, ID, "zone id");
      String fallback = id.equals(ToolPath.GENERAL) ? "General" : id;
      if (raw == null) {
        return new Zone(id, fallback, false, List.of());
      }
      List<SystemGroup> systems = new ArrayList<>();
      or(raw.systems(), Map.<String, RawSystem>of())
          .forEach(
              (systemId, system) -> {
                String what = where + ": system " + matching(systemId, ID, where + ": system id");
                String name = system == null ? null : system.name();
                systems.add(new SystemGroup(systemId, groupName(what, name, systemId)));
              });
      unique(systems, SystemGroup::name, where + ": a system named");
      return new Zone(id, groupName(where, raw.name(), fallback), or(raw.recordingOptional(), false), systems);
    }

    /** Null if there's no such place. */
    private @Nullable ToolPath path(Tool tool, RawTool raw, List<Zone> zones) {
      String where = "tool " + tool.id() + ": ";
      String zoneId = or(given(raw.zone(), where + "zone"), ToolPath.GENERAL);
      String systemId = given(raw.system(), where + "system");
      Zone zone = zones.stream().filter(z -> z.id().equals(zoneId)).findFirst().orElse(null);
      if (zone == null) {
        errors.add(where + "there's no zone " + zoneId + " in zones");
        return null;
      }
      require(
          tool.recording() == Tool.Recording.REQUIRED || zone.recordingOptional(),
          where + "it has to be recorded, unless zone " + zoneId + " has recordingOptional: true");
      if (systemId == null) {
        return new ToolPath(zone.id(), zone.name(), null, null);
      }
      SystemGroup system =
          zone.systems().stream().filter(s -> s.id().equals(systemId)).findFirst().orElse(null);
      if (system == null) {
        errors.add(where + "zone " + zoneId + " has no system " + systemId);
        return null;
      }
      return new ToolPath(zone.id(), zone.name(), system.id(), system.name());
    }

    private Arg arg(String tool, @Nullable RawEntry entry, Map<String, Param> params, Set<String> used) {
      if (entry != null && entry.text() != null) {
        return template(tool, entry.text(), params, used);
      }
      RawArg raw = entry == null ? null : entry.arg();
      if (raw == null) {
        errors.add(tool + "an argument is empty; write \"\" for an empty string");
        return Arg.text("");
      }
      boolean hidden = or(raw.hidden(), false);
      String text = raw.constant() != null ? raw.constant() : raw.flag() != null ? raw.flag() : raw.option();
      String where = tool + "argument " + or(text, or(raw.param(), "")) + ": ";
      if (Stream.of(raw.constant(), raw.flag(), raw.option()).filter(Objects::nonNull).count() > 1
          || (raw.constant() == null) == (raw.param() == null)) {
        errors.add(where + "must be a constant, or a flag or option with its param, or only a param");
        return Arg.text("");
      }
      require(raw.joined() == null || raw.option() != null, where + "joined is for an option");
      if (raw.constant() != null) {
        parameters(raw.constant())
            .forEach(name -> errors.add(where + "a constant can't have {" + name + "} in it; write it as plain text"));
        return new Arg(Arg.Kind.TEXT, raw.constant(), null, hidden);
      }
      if (text != null) {
        require(
            !text.isBlank() && text.chars().noneMatch(Character::isISOControl)
                && !CommandResolver.PLACEHOLDER.matcher(text).find(),
            where + "the name isn't valid");
      }
      boolean joined = or(raw.joined(), false);
      require(!joined || text == null || !text.endsWith("="), where + "joined adds the =, so leave it out");
      String name = or(raw.param(), "");
      Param param = param(where, name, params, used);
      if (raw.flag() != null && param != null) {
        require(param.type() == Tool.Type.BOOLEAN, where + "a flag needs a boolean parameter");
        require(!param.optional(), where + "a flag's parameter can't be optional: false already leaves the flag out");
      }
      // Left out, whatever follows would take its place
      require(
          text != null || param == null || !param.optional(),
          where + "an argument without a name can't be optional; use an option");
      Arg.Kind kind =
          raw.flag() != null
              ? Arg.Kind.FLAG
              : raw.option() == null ? Arg.Kind.PARAM : joined ? Arg.Kind.JOINED : Arg.Kind.OPTION;
      return new Arg(kind, text, name, hidden);
    }

    private Arg template(String tool, String text, Map<String, Param> params, Set<String> used) {
      for (String name : parameters(text)) {
        Param param = param(tool, name, params, used);
        require(
            param == null || !param.optional(),
            tool + "parameter " + name + " is optional, so it can't be used in the text " + text
                + ", which is always there; use an option");
      }
      return Arg.text(text);
    }

    private static List<String> parameters(String text) {
      return CommandResolver.PLACEHOLDER
          .matcher(text)
          .results()
          .map(found -> found.group(1))
          .filter(name -> !name.startsWith(CommandResolver.SECRET))
          .toList();
    }

    /** The parameter an argument uses. */
    private @Nullable Param param(String where, String name, Map<String, Param> params, Set<String> used) {
      Param param = params.get(name);
      used.add(name);
      require(param != null, where + "no parameter for {" + name + "}");
      require(
          param == null || param.required() || param.optional() || param.defaultValue() != null,
          where + "parameter " + name + " needs to be required or optional, or have a default");
      return param;
    }

    private Container container(String where, RawContainer raw) {
      List<Mount> mounts = new ArrayList<>();
      for (RawMount mount : or(raw.mounts(), List.<RawMount>of())) {
        mounts.add(
            new Mount(
                matching(mount.source(), MOUNT, where + "mount source"),
                matching(mount.target(), MOUNT, where + "mount target"),
                or(mount.writable(), false)));
      }
      String network = matching(or(raw.network(), "none"), NETWORK, where + "network");
      require(!network.equals("host"), where + "the host's network isn't allowed");
      if (raw.memory() != null) {
        matching(raw.memory(), MEMORY, where + "memory");
      }
      require(raw.pids() == null || raw.pids() > 0, where + "pids must be positive");
      return new Container(
          matching(raw.image(), IMAGE, where + "image"), network, mounts, raw.memory(), raw.pids(), or(raw.writable(), false));
    }

    private Param param(String tool, String name, @Nullable RawParam raw) {
      String where = tool + "parameter " + name + ": ";
      require(Tool.PARAM_NAME.matcher(name).matches(), where + "the name isn't valid");
      if (raw == null || raw.type() == null) {
        errors.add(where + "type is missing");
        return new Param(name, null, null, Tool.Type.STRING, true, false, null, null, null, null, null, List.of(), false,
            false, false, List.of());
      }
      JsonNode given = raw.defaultValue();
      String defaultValue = given == null || given.isNull() ? null : text(raw.type(), given);
      boolean optional = or(raw.optional(), false);
      require(!optional || !or(raw.required(), false), where + "can't be both required and optional");
      require(optional || raw.included() == null, where + "included is for an optional parameter");
      Param param =
          new Param(
              name,
              raw.label(),
              raw.description(),
              raw.type(),
              or(raw.required(), !optional && defaultValue == null),
              or(raw.sensitive(), false),
              defaultValue,
              bound(where, raw.type(), raw.min()),
              bound(where, raw.type(), raw.max()),
              raw.maxLength(),
              raw.pattern(),
              or(raw.values(), List.<String>of()),
              or(raw.allowLeadingDash(), false),
              optional,
              optional && !or(raw.included(), false),
              or(raw.suggestions(), List.<JsonNode>of()).stream().map(node -> text(raw.type(), node)).toList());
      require((param.type() == Tool.Type.ENUM) == !param.values().isEmpty(), where + "values are for enum, which needs them");
      if (param.isNumeric()) {
        require(param.min() != null && param.max() != null, where + "a number needs min and max");
        require(!Limit.isInverted(param.min(), param.max()), where + "min is more than max");
      }
      require(
          param.suggestions().isEmpty() || param.type() == Tool.Type.STRING || param.isNumeric(),
          where + "suggestions are for strings and numbers");
      param.sensitiveProblems().forEach(problem -> errors.add(where + problem));
      try {
        Pattern.compile(or(param.pattern(), ""));
        if (defaultValue != null) {
          String error = CommandResolver.check(param, defaultValue);
          require(error == null, where + "the default " + error);
        }
        for (String suggestion : param.suggestions()) {
          String error = CommandResolver.check(param, suggestion);
          require(error == null, where + "the suggestion " + suggestion + " " + error);
        }
      } catch (PatternSyntaxException e) {
        errors.add(where + "the pattern isn't valid: " + e.getDescription());
      }
      return param;
    }

    private @Nullable BigDecimal bound(String where, Tool.Type type, @Nullable BigDecimal bound) {
      if (bound == null) {
        return null;
      }
      if (type == Tool.Type.INTEGER) {
        try {
          return BigDecimal.valueOf(bound.longValueExact());
        } catch (ArithmeticException e) {
          errors.add(where + "min and max of an integer must be integers of at most 64 bits");
          return null;
        }
      }
      if (!Tool.isSupported(bound)) {
        errors.add(where + "min and max must have at most 15 digits, and at most 30 zeros before or after them");
        return null;
      }
      return Tool.decimal(bound);
    }

    /** As users' values are written, so that they can be compared. */
    private static String text(Tool.Type type, JsonNode value) {
      if (type != Tool.Type.NUMBER) {
        // As earlier versions read it, so that stored tools stay the same
        return value.isBigDecimal() ? String.valueOf(value.decimalValue().doubleValue()) : value.asString();
      }
      // Empty is refused as not a number: a quoted one could be written in any way
      return isExact(value) ? CommandResolver.number(value.decimalValue().toString()) : "";
    }

    /** Not infinity, or something else that isn't a decimal. */
    private static boolean isExact(JsonNode value) {
      return value.isBigDecimal() || value.isIntegralNumber();
    }

    /** {@code [a, b]}, or for a number also {@code {min: 1, max: 5}}. */
    private @Nullable Limit limit(Tool tool, String name, JsonNode node, String where) {
      Param param = tool.params().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
      if (param == null) {
        errors.add(where + ": the tool has no such parameter");
        return null;
      }
      boolean integer = param.type() == Tool.Type.INTEGER;
      Limit limit;
      if (node.isArray()) {
        // An empty text is a value too, but only if it's written as one
        if (!node.valueStream().allMatch(Validator::isScalar)) {
          errors.add(where + ": one of the values is empty; write \"\" for an empty string");
          return null;
        }
        limit = new Limit(node.valueStream().map(value -> text(param.type(), value)).toList(), null, null);
      } else if (node.isObject() && param.isNumeric() && !node.isEmpty()
          && node.properties().stream().allMatch(
              e -> (e.getKey().equals("min") || e.getKey().equals("max"))
                  && (integer ? e.getValue().isIntegralNumber() : isExact(e.getValue())))) {
        BigDecimal min = node.has("min") ? bound(where + ": ", param.type(), node.get("min").decimalValue()) : null;
        BigDecimal max = node.has("max") ? bound(where + ": ", param.type(), node.get("max").decimalValue()) : null;
        limit = new Limit(null, min, max);
      } else {
        errors.add(where + ": must be a list of values" + (param.isNumeric() ? ", or min and max" : ""));
        return null;
      }
      String problem = limit.problem(param);
      if (problem != null) {
        errors.add(where + ": " + problem);
        return null;
      }
      return limit;
    }

    private <T> void unique(List<T> items, Function<T, String> key, String what) {
      Set<String> seen = new HashSet<>();
      items.forEach(item -> require(seen.add(key.apply(item)), what + " " + key.apply(item) + " is defined twice"));
    }

    private static <T> T or(@Nullable T value, T fallback) {
      return value == null ? fallback : value;
    }
  }
}
