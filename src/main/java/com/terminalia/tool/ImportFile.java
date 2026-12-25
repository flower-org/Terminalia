package com.terminalia.tool;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.terminalia.tool.Tool.Container;
import com.terminalia.tool.Tool.Mount;
import com.terminalia.tool.Tool.Param;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The YAML file administrators define users, roles, tools and permissions in, validated as a whole. */
public record ImportFile(List<Role> roles, List<User> users, List<Tool> tools, List<Permission> permissions) {
  public record Role(
      String id,
      @Nullable String description,
      boolean viewRecordings,
      boolean downloadRecordings,
      boolean manageTerminals) {}

  public record User(String certIdentity, String displayName, List<String> roles, boolean enabled) {}

  public record Permission(String role, String tool, Map<String, Limit> constraints) {}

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
      @Nullable List<RawTool> tools,
      @Nullable List<RawPermission> permissions) {}

  private record RawRole(
      @Nullable String description,
      @Nullable Boolean viewRecordings,
      @Nullable Boolean downloadRecordings,
      @Nullable Boolean manageTerminals) {}

  private record RawUser(
      @Nullable String certIdentity, @Nullable String displayName, @Nullable List<String> roles, @Nullable Boolean enabled) {}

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
      @Nullable Long min,
      @Nullable Long max,
      @Nullable Integer maxLength,
      @Nullable String pattern,
      @Nullable List<String> values,
      @Nullable Boolean allowLeadingDash) {}

  private record RawTool(
      @Nullable String id,
      @Nullable String name,
      @Nullable String description,
      Tool.@Nullable Backend backend,
      @Nullable String host,
      @Nullable String runAs,
      @Nullable String remoteUser,
      @Nullable String executable,
      @Nullable List<String> args,
      @Nullable Map<String, String> env,
      @Nullable RawContainer container,
      @Nullable Map<String, RawParam> params,
      Tool.@Nullable Recording recording) {}

  private record RawPermission(@Nullable String role, @Nullable String tool, @Nullable Map<String, JsonNode> constraints) {}

  private static final YAMLMapper YAML =
      YAMLMapper.builder()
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

      List<Tool> tools = or(raw.tools(), List.<RawTool>of()).stream().map(this::tool).toList();
      unique(tools, Tool::id, "tool");
      Map<String, Tool> byId = new LinkedHashMap<>();
      tools.forEach(t -> byId.put(t.id(), t));

      List<Permission> permissions = new ArrayList<>();
      for (RawPermission permission : or(raw.permissions(), List.<RawPermission>of())) {
        String role = or(permission.role(), "");
        Tool tool = byId.get(or(permission.tool(), ""));
        String where = "permission of " + role + " for " + permission.tool();
        require(roleIds.contains(role), where + ": no such role");
        if (tool == null) {
          errors.add(where + ": no such tool");
          continue;
        }
        Map<String, Limit> limits = new LinkedHashMap<>();
        or(permission.constraints(), Map.<String, JsonNode>of()).forEach((name, node) -> {
          Limit limit = limit(tool, name, node, where + ", constraint " + name);
          if (limit != null) {
            limits.put(name, limit);
          }
        });
        permissions.add(new Permission(role, tool.id(), limits));
      }
      unique(permissions, p -> p.role() + " for " + p.tool(), "permission of");
      if (!errors.isEmpty()) {
        throw new InvalidFileException(errors);
      }
      return new ImportFile(roles, users, tools, permissions);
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
      String executable = raw.executable();
      require(executable == null ? podman : executable.startsWith("/"), where + "executable must be an absolute path");

      List<Param> params = new ArrayList<>();
      or(raw.params(), Map.<String, RawParam>of()).forEach((name, param) -> params.add(param(where, name, param)));
      List<String> args = or(raw.args(), List.<String>of());
      Map<String, Param> byName = params.stream().collect(Collectors.toMap(Param::name, Function.identity()));
      Set<String> used = new HashSet<>();
      for (String arg : args) {
        Matcher matcher = CommandResolver.PLACEHOLDER.matcher(arg);
        while (matcher.find()) {
          if (matcher.group(1).startsWith(CommandResolver.SECRET)) {
            continue;
          }
          Param param = byName.get(matcher.group(1));
          used.add(matcher.group(1));
          require(param != null, where + "no parameter for " + matcher.group());
          require(
              param == null || param.required() || param.defaultValue() != null,
              where + "parameter " + matcher.group(1) + " needs to be required or have a default");
        }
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
          or(raw.recording(), Tool.Recording.REQUIRED));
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
      require(CommandResolver.PLACEHOLDER.matcher("{" + name + "}").matches(), where + "the name isn't valid");
      if (raw == null || raw.type() == null) {
        errors.add(where + "type is missing");
        return new Param(name, null, null, Tool.Type.STRING, true, false, null, null, null, null, null, List.of(), false);
      }
      JsonNode given = raw.defaultValue();
      String defaultValue = given == null || given.isNull() ? null : given.asString();
      Param param =
          new Param(
              name,
              raw.label(),
              raw.description(),
              raw.type(),
              or(raw.required(), defaultValue == null),
              or(raw.sensitive(), false),
              defaultValue,
              raw.min(),
              raw.max(),
              raw.maxLength(),
              raw.pattern(),
              or(raw.values(), List.<String>of()),
              or(raw.allowLeadingDash(), false));
      require((param.type() == Tool.Type.ENUM) == !param.values().isEmpty(), where + "values are for enum, which needs them");
      if (param.type() == Tool.Type.INTEGER) {
        require(param.min() != null && param.max() != null, where + "an integer needs min and max");
      }
      param.sensitiveProblems().forEach(problem -> errors.add(where + problem));
      try {
        Pattern.compile(or(param.pattern(), ""));
        if (defaultValue != null) {
          String error = CommandResolver.check(param, defaultValue);
          require(error == null, where + "the default " + error);
        }
      } catch (PatternSyntaxException e) {
        errors.add(where + "the pattern isn't valid: " + e.getDescription());
      }
      return param;
    }

    /** {@code [a, b]}, or for an integer also {@code {min: 1, max: 5}}. */
    private @Nullable Limit limit(Tool tool, String name, JsonNode node, String where) {
      Param param = tool.params().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
      if (param == null) {
        errors.add(where + ": the tool has no such parameter");
        return null;
      }
      if (param.sensitive()) {
        errors.add(where + ": the values of a sensitive parameter can't be listed, as users would see them");
        return null;
      }
      if (node.isArray() && !node.isEmpty()) {
        List<String> values = new ArrayList<>();
        for (JsonNode value : node) {
          String error = CommandResolver.check(param, value.asString());
          require(error == null, where + ": " + value.asString() + " " + error);
          values.add(value.asString());
        }
        return new Limit(values, null, null);
      }
      if (node.isObject() && param.type() == Tool.Type.INTEGER && !node.isEmpty()
          && node.properties().stream().allMatch(
              e -> (e.getKey().equals("min") || e.getKey().equals("max")) && e.getValue().isIntegralNumber())) {
        return new Limit(
            null,
            node.has("min") ? node.get("min").asLong() : null,
            node.has("max") ? node.get("max").asLong() : null);
      }
      errors.add(where + ": must be a list of values" + (param.type() == Tool.Type.INTEGER ? ", or min and max" : ""));
      return null;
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
