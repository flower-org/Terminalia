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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.type.TypeFactory;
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
    List<Permission> permissions,
    /* The ids of the tools that the file has as retired */
    Set<String> retired,
    /* The revision the file was exported from, if it says */
    @Nullable String revision,
    /* The user that the settings name as an admin, if there's one */
    @Nullable String admin,
    /* 1 for a file written before launch rules, whose roles' launch settings are migrated; 2 since */
    int format,
    /* Of each zone, system and tool that has its own, by the scope's id. Users by their identity */
    Map<String, LaunchRules.Block> launch,
    /* Of each tool that is a variant, by its id. Its tool in tools is derived from its base */
    Map<String, Variant> variants) {
  /** The highest that's read. */
  public static final int FORMAT = 2;

  /**
   * What makes a tool a variant.
   *
   * @param of its base
   * @param generatedFor the role it was made for by a migration, if it was: it's never changed, and gives no access
   * @param limits what it narrows its base's parameters to
   */
  public record Variant(String of, @Nullable String generatedFor, Map<String, Limit> limits) {}

  public record Role(
      String id,
      @Nullable String description,
      boolean manageTerminals,
      boolean admin) {}

  public record User(String certIdentity, String displayName, List<String> roles, boolean enabled) {}

  /** What a role allows for a zone, system or tool, by its id in {@link ToolPath}. Null is inherited. */
  public record Permission(
      String role, String scope, Access.@Nullable Launch launch, Access.@Nullable Level ownRecordings,
      Access.@Nullable Level othersRecordings) {}

  /**
   * A team's area.
   *
   * @param recordingOptional whether its tools may do without a recording
   * @param ownReplay whether all users may replay their own recordings of its tools
   * @param retired whether it's kept, but can't be used. So are its systems and tools then
   */
  public record Zone(
      String id, String name, boolean recordingOptional, boolean ownReplay, List<SystemGroup> systems,
      boolean retired) {}

  public record SystemGroup(String id, String name, boolean retired) {}

  /** How a revision is written: its number, and the UUID that tells it from others of the same number. */
  public static final Pattern REVISION =
      Pattern.compile("(0|[1-9][0-9]{0,17})-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /** What's wrong with the file, all of it at once. */
  public static class InvalidFileException extends RuntimeException {
    private final List<Location> locations;

    InvalidFileException(List<String> errors) {
      this(errors, List.of());
    }

    InvalidFileException(List<String> errors, List<Location> locations) {
      super(String.join("\n", errors));
      this.locations = List.copyOf(locations);
    }

    /**
     * What has the errors, without what they say, which may quote the file's values. Empty if the file couldn't be read
     * as far as its items.
     */
    public List<Location> locations() {
      return locations;
    }
  }

  /**
   * An item of the file, as its id is written there.
   *
   * @param kind tool, role, user or zone; or file for what isn't one item's, such as an id that's there twice
   */
  public record Location(String kind, String id) {
    public static final Location FILE = new Location("file", "");

    @Override
    public String toString() {
      return kind.equals("file") ? "the file as a whole" : kind + " " + id;
    }
  }

  // The file as written: everything may be missing
  private record RawFile(
      @Nullable Integer format,
      @Nullable String revision,
      @Nullable Map<String, RawRole> roles,
      @Nullable List<RawUser> users,
      @Nullable Map<String, RawZone> zones,
      @Nullable List<RawTool> tools) {}

  private record RawRole(
      @Nullable String description,
      @Nullable Boolean manageTerminals,
      @Nullable Boolean admin,
      @Nullable List<RawAccess> access) {}

  private record RawAccess(
      @Nullable String zone,
      @Nullable String system,
      @Nullable String tool,
      @Nullable String launch,
      @Nullable Map<String, RawLimit> limits,
      @Nullable String ownRecordings,
      @Nullable String othersRecordings) {}

  private record RawUser(
      @Nullable String certIdentity, @Nullable String displayName, @Nullable List<String> roles, @Nullable Boolean enabled) {}

  private record RawZone(
      @Nullable String name, @Nullable Boolean recordingOptional, @Nullable Boolean ownReplay,
      @Nullable Map<String, RawSystem> systems, @Nullable Boolean retired, @Nullable RawLaunch launch) {}

  private record RawSystem(@Nullable String name, @Nullable Boolean retired, @Nullable RawLaunch launch) {}

  /** Who may launch what's there, in format 2. */
  private record RawLaunch(@Nullable String all, @Nullable RawTier roles, @Nullable RawTier users) {}

  /** The rules of roles or of users: merged with those inherited, or replacing them. */
  private record RawTier(@Nullable String mode, @Nullable Map<String, String> rules) {}

  private record RawMount(@Nullable String source, @Nullable String target, @Nullable Boolean writable) {}

  private record RawContainer(
      @Nullable String image,
      @Nullable String network,
      @Nullable List<RawMount> mounts,
      @Nullable String memory,
      @Nullable Integer pids,
      @Nullable Boolean writable) {}

  /** A value whose type depends on the parameter: its text just as it's written, and what YAML takes it for. */
  @JsonDeserialize(using = RawValueReader.class)
  private record RawValue(String text, JsonToken kind, @Nullable BigDecimal number) {
    /** Not a list or an object. */
    boolean isPlain() {
      return kind.isScalarValue();
    }
  }

  private static final class RawValueReader extends ValueDeserializer<RawValue> {
    @Override
    public RawValue deserialize(JsonParser parser, DeserializationContext context) {
      JsonToken kind = parser.currentToken();
      if (!kind.isScalarValue()) {
        parser.skipChildren();
        return new RawValue("", kind, null);
      }
      return new RawValue(parser.getString(), kind, kind.isNumeric() ? parser.getDecimalValue() : null);
    }
  }

  /** {@code [a, b]} or {@code {min: 1, max: 5}}, or neither if it's something else. */
  @JsonDeserialize(using = RawLimitReader.class)
  private record RawLimit(@Nullable List<RawValue> values, @Nullable Map<String, RawValue> range) {}

  private static final class RawLimitReader extends ValueDeserializer<RawLimit> {
    @Override
    public RawLimit deserialize(JsonParser parser, DeserializationContext context) {
      TypeFactory types = context.getTypeFactory();
      return switch (parser.currentToken()) {
        case START_ARRAY ->
            new RawLimit(context.readValue(parser, types.constructCollectionType(List.class, RawValue.class)), null);
        case START_OBJECT ->
            new RawLimit(
                null, context.readValue(parser, types.constructMapType(Map.class, String.class, RawValue.class)));
        default -> new RawLimit(null, null);
      };
    }
  }

  private record RawParam(
      @Nullable String label,
      @Nullable String description,
      Tool.@Nullable Type type,
      @Nullable Boolean required,
      @Nullable Boolean sensitive,
      @JsonProperty("default") @Nullable RawValue defaultValue,
      @Nullable BigDecimal min,
      @Nullable BigDecimal max,
      @Nullable Integer maxLength,
      @Nullable String pattern,
      @Nullable List<String> values,
      @Nullable Boolean allowLeadingDash,
      @Nullable Boolean optional,
      @Nullable Boolean included,
      @Nullable List<RawValue> suggestions) {}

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
      @Nullable List<RawEntry> args,
      @Nullable Map<String, String> env,
      @Nullable RawContainer container,
      @Nullable Map<String, RawParam> params,
      Tool.@Nullable Recording recording,
      @Nullable Boolean showCommand,
      @Nullable Boolean explicitLaunch,
      @Nullable String zone,
      @Nullable String system,
      @Nullable Boolean retired,
      @Nullable RawLaunch launch,
      @Nullable String variantOf,
      @Nullable String generatedFor,
      @Nullable Map<String, RawLimit> limits) {
    /** Whether it has any of what only its base may have, as a variant runs what its base runs. */
    boolean hasDefinition() {
      return Stream.of(backend, host, runAs, remoteUser, executable, args, env, container, params, recording, showCommand,
              explicitLaunch)
          .anyMatch(Objects::nonNull);
    }
  }

  private static final YAMLMapper YAML =
      YAMLMapper.builder()
          // Otherwise numbers are rounded, and of two limits with the same name one is silently dropped
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
          // A misspelt key must not silently drop a limit, nor may a second document in the file be left out
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          // Nothing is taken for something it isn't: "" for a missing number, 0 for the first of the choices, 1.5 for 1
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
          .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
          .withCoercionConfigDefaults(c -> c.setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail))
          .build();

  /** A role, zone or system that has only its id. Nothing else may be there without a value. */
  private static final Pattern MAY_BE_EMPTY = Pattern.compile("(roles|zones)\\.[^.]*|zones\\.[^.]*\\.systems\\.[^.]*");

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

  /** As many characters as the database's columns have. */
  private static final int MAX_IDENTITY = 512;

  private static final int MAX_NAME = 255;

  /** As the database counts, which isn't how Java does. */
  private static int length(String text) {
    return text.codePointCount(0, text.length());
  }

  /**
   * What's wrong with the identity of a user, or null. The database finds two equal that differ only in the spaces at the
   * end, so one could keep the other out.
   */
  public static @Nullable String identityProblem(String identity) {
    if (identity.isBlank()) {
      return "is missing";
    }
    if (!identity.equals(identity.strip())) {
      return "begins or ends with a space";
    }
    return length(identity) > MAX_IDENTITY ? "has more than " + MAX_IDENTITY + " characters" : null;
  }

  /** What's wrong with a user's display name, or null: as the import checks it. */
  public static @Nullable String displayNameProblem(String name) {
    if (name.isBlank()) {
      return "is empty";
    }
    return length(name) > MAX_NAME ? "has more than " + MAX_NAME + " characters" : null;
  }

  /** What's wrong with the id of a role, or null: as the import checks it. */
  public static @Nullable String roleIdProblem(String id) {
    return ID.matcher(id).matches()
        ? null
        : "isn't valid: it's up to 64 lowercase letters, digits and dashes, and doesn't start with a dash";
  }

  /** What's wrong with a role's description, or null: the database has room for no more. */
  public static @Nullable String descriptionProblem(String description) {
    return length(description) > MAX_NAME ? "has more than " + MAX_NAME + " characters" : null;
  }

  /** What a user is called who has no name. */
  public static String nameOf(String identity) {
    return length(identity) <= MAX_NAME
        ? identity
        : identity.substring(0, identity.offsetByCodePoints(0, MAX_NAME - 1)) + "…";
  }

  /**
   * With the user that the settings name as an admin, if there's one, who may be missing in the file. They can sign in
   * whatever it says, so it mustn't look as if it disabled them. The file may only have them disabled if they already
   * are in the database, as an export of it would: the import checks that.
   */
  public ImportFile withAdmin(@Nullable String identity) {
    if (identity == null) {
      return this;
    }
    List<User> all = new ArrayList<>(users);
    if (users.stream().noneMatch(user -> user.certIdentity().equals(identity))) {
      all.add(new User(identity, nameOf(identity), List.of(), true));
    }
    return new ImportFile(
        roles, all, zones, tools, paths, permissions, retired, revision, identity, format, launch, variants);
  }

  /** The user the settings name as an admin, if the file disables them. */
  public Optional<User> disabledAdmin() {
    return users.stream().filter(user -> user.certIdentity().equals(admin) && !user.enabled()).findFirst();
  }

  public static ImportFile parse(String yaml) {
    refuseReferences(yaml);
    // A key without a value could be a mistake. As if it weren't there, it could allow more: "enabled:", "pattern:"
    JsonNode tree = YAML.readTree(yaml);
    if (!tree.isObject() || tree.isEmpty()) {
      throw new InvalidFileException(List.of("the file has no settings"));
    }
    List<String> empty = new ArrayList<>();
    findEmpty(tree, "", empty);
    if (!empty.isEmpty()) {
      throw new InvalidFileException(
          empty.stream().map(path -> path + " has no value: give it one, or leave it out").toList());
    }
    // Not from the tree, which doesn't have numbers as they were written
    RawFile raw = YAML.readValue(yaml, RawFile.class);
    return new Validator().validate(raw);
  }

  /** Jackson takes {@code *a} for the text "a", whatever it refers to, and ignores some tags. */
  private static void refuseReferences(String yaml) {
    List<String> errors = new ArrayList<>();
    try {
      for (Event event : new Parse(LoadSettings.builder().build()).parseString(yaml)) {
        String what = reference(event);
        if (what != null) {
          errors.add(
              "line " + event.getStartMark().map(mark -> mark.getLine() + 1).orElse(0) + " has " + what
                  + ", which isn't supported: write the value itself, in quotes if it starts with that character");
        }
      }
    } catch (YamlEngineException e) {
      throw new InvalidFileException(List.of(String.valueOf(e.getMessage())));
    }
    if (!errors.isEmpty()) {
      throw new InvalidFileException(errors);
    }
  }

  private static @Nullable String reference(Event event) {
    if (event instanceof AliasEvent) {
      return "an alias (*)";
    }
    if (event instanceof NodeEvent node && node.getAnchor().isPresent()) {
      return "an anchor (&)";
    }
    boolean tagged =
        event instanceof ScalarEvent scalar
            ? scalar.getTag().isPresent()
            : event instanceof CollectionStartEvent start && start.getTag().isPresent();
    return tagged ? "a tag (!)" : null;
  }

  private static void findEmpty(JsonNode node, String path, List<String> found) {
    if (node.isNull()) {
      if (!MAY_BE_EMPTY.matcher(path).matches()) {
        found.add(path);
      }
    } else if (node.isArray()) {
      for (int i = 0; i < node.size(); i++) {
        findEmpty(node.get(i), path + "[" + i + "]", found);
      }
    } else {
      node.properties().forEach(e -> findEmpty(e.getValue(), path.isEmpty() ? e.getKey() : path + "." + e.getKey(), found));
    }
  }

  private static final class Validator {
    private final Errors errors = new Errors();
    /** What's being looked at, for each error. */
    private Location at = Location.FILE;

    /** Each with the item it's about. */
    private final class Errors {
      final List<String> messages = new ArrayList<>();
      final Set<Location> locations = new LinkedHashSet<>();

      void add(String message) {
        messages.add(message);
        locations.add(at);
      }

      boolean isEmpty() {
        return messages.isEmpty();
      }
    }

    private void require(boolean condition, String error) {
      if (!condition) {
        errors.add(error);
      }
    }

    private String matching(@Nullable String value, Pattern pattern, String what) {
      require(value != null && pattern.matcher(value).matches(), what + " is missing or not valid: " + value);
      return value == null ? "" : value;
    }

    /** 1 or 2, for what's allowed where. */
    private int format = 1;

    ImportFile validate(RawFile raw) {
      require(
          raw.revision() == null || REVISION.matcher(raw.revision()).matches(),
          "revision isn't valid: it's a number and a UUID, as an export writes it. Leave it out if it isn't known");
      require(
          raw.format() == null || raw.format() == FORMAT,
          "format must be " + FORMAT + ", or be left out for a file written before launch rules");
      format = raw.format() == null ? 1 : FORMAT;
      List<Role> roles = new ArrayList<>();
      or(raw.roles(), Map.<String, RawRole>of())
          .forEach(
              (id, role) -> {
                at = new Location("role", id);
                matching(id, ID, "role id");
                roles.add(
                    role == null
                        ? new Role(id, null, false, false)
                        : new Role(
                            id, role.description(), or(role.manageTerminals(), false), or(role.admin(), false)));
              });
      at = Location.FILE;
      Set<String> roleIds = roles.stream().map(Role::id).collect(Collectors.toSet());

      List<User> users = new ArrayList<>();
      for (RawUser user : or(raw.users(), List.<RawUser>of())) {
        String identity = or(user.certIdentity(), "");
        at = new Location("user", identity);
        String problem = identityProblem(identity);
        require(problem == null, "user " + identity + ": certIdentity " + problem);
        require(
            user.displayName() == null || !user.displayName().isBlank(), "user " + identity + ": displayName is empty");
        require(
            length(or(user.displayName(), "")) <= MAX_NAME,
            "user " + identity + ": displayName has more than " + MAX_NAME + " characters");
        List<String> userRoles = or(user.roles(), List.<String>of()).stream().distinct().toList();
        userRoles.forEach(r -> require(roleIds.contains(r), "user " + identity + ": no role " + r));
        users.add(new User(identity, or(user.displayName(), nameOf(identity)), userRoles, or(user.enabled(), true)));
      }
      at = Location.FILE;
      unique(users, User::certIdentity, "user");

      List<Zone> zones = zones(or(raw.zones(), Map.<String, RawZone>of()));
      List<Tool> tools = new ArrayList<>();
      Map<String, ToolPath> paths = new LinkedHashMap<>();
      Set<String> retired = new HashSet<>();
      List<RawTool> rawVariants = new ArrayList<>();
      for (RawTool rawTool : or(raw.tools(), List.<RawTool>of())) {
        at = new Location("tool", or(rawTool.id(), ""));
        if (rawTool.variantOf() != null || rawTool.generatedFor() != null || rawTool.limits() != null) {
          // Once their bases are known
          rawVariants.add(rawTool);
          continue;
        }
        Tool tool = tool(rawTool);
        tools.add(tool);
        if (or(rawTool.retired(), false)) {
          retired.add(tool.id());
        }
        ToolPath path = path(tool, rawTool, zones);
        if (path != null) {
          paths.put(tool.id(), path);
        }
      }
      Map<String, Variant> variants = new LinkedHashMap<>();
      for (RawTool rawTool : rawVariants) {
        at = new Location("tool", or(rawTool.id(), ""));
        Tool tool = variant(rawTool, tools, retired, variants);
        if (tool == null) {
          continue;
        }
        tools.add(tool);
        if (or(rawTool.retired(), false)) {
          retired.add(tool.id());
        }
        ToolPath path = path(tool, rawTool, zones);
        if (path != null) {
          paths.put(tool.id(), path);
        }
      }
      at = Location.FILE;
      unique(tools, Tool::id, "tool");
      Map<String, LaunchRules.Block> launch = launch(raw, roleIds, users, tools);
      List<Permission> permissions = new ArrayList<>();
      or(raw.roles(), Map.<String, RawRole>of())
          .forEach(
              (role, settings) -> {
                at = new Location("role", role);
                if (settings != null) {
                  or(settings.access(), List.<@Nullable RawAccess>of())
                      .forEach(access -> add(permissions, role, access, zones, tools));
                }
              });
      at = Location.FILE;
      unique(permissions, p -> p.role() + " for " + p.scope(), "access of role");
      if (!errors.isEmpty()) {
        throw new InvalidFileException(errors.messages, List.copyOf(errors.locations));
      }
      return new ImportFile(
          roles, users, zones, tools, paths, permissions, Set.copyOf(retired), raw.revision(), null, format, launch,
          variants);
    }

    /** The variant a tool of the file is, or null if it can't be. */
    private @Nullable Tool variant(
        RawTool raw, List<Tool> tools, Set<String> retired, Map<String, Variant> variants) {
      String id = matching(raw.id(), ID, "tool id");
      String where = "tool " + id + ": ";
      if (format == 1) {
        errors.add(where + "variantOf, generatedFor and limits are for variants, which need format: " + FORMAT);
        return null;
      }
      require(
          !raw.hasDefinition(),
          where + "a variant runs what its base runs, so it can only have an id, name, description, zone, system,"
              + " retired, variantOf, generatedFor, limits and launch");
      String baseId = raw.variantOf();
      Tool base = tools.stream().filter(t -> t.id().equals(baseId)).findFirst().orElse(null);
      if (baseId == null || base == null) {
        errors.add(where + (baseId == null ? "variantOf is missing" : "variantOf names no tool of the file: " + baseId));
        return null;
      }
      if (raw.generatedFor() != null) {
        matching(raw.generatedFor(), ID, where + "generatedFor");
      }
      require(raw.name() == null || !raw.name().isBlank(), where + "the name is empty");
      require(
          or(raw.retired(), false) || !retired.contains(base.id()),
          where + "its base " + base.id() + " is retired, so it must be as well");
      if (raw.limits() == null) {
        errors.add(where + "limits are missing: a variant narrows some of its base's parameters");
        return null;
      }
      int before = errors.messages.size();
      Map<String, Limit> limits = limits(base, raw.limits(), "tool " + id);
      if (errors.messages.size() > before) {
        return null;
      }
      List<String> problems = Variants.problems(base, limits);
      problems.forEach(problem -> errors.add(where + problem));
      if (!problems.isEmpty()) {
        return null;
      }
      String role = raw.generatedFor();
      variants.entrySet().stream()
          .filter(other -> role != null && other.getValue().of().equals(base.id()) && role.equals(other.getValue().generatedFor()))
          .findFirst()
          .ifPresent(
              other ->
                  errors.add(
                      where + "tool " + other.getKey() + " is already the variant of " + base.id() + " made for role "
                          + role + ". There's one of each"));
      variants.put(id, new Variant(base.id(), raw.generatedFor(), Map.copyOf(limits)));
      return Variants.derive(base, id, or(raw.name(), id), raw.description(), limits);
    }

    /** The launch rules of zones, systems and tools. */
    private Map<String, LaunchRules.Block> launch(
        RawFile raw, Set<String> roleIds, List<User> users, List<Tool> tools) {
      Set<String> identities = users.stream().map(User::certIdentity).collect(Collectors.toSet());
      Map<String, LaunchRules.Block> launch = new LinkedHashMap<>();
      or(raw.zones(), Map.<String, RawZone>of())
          .forEach(
              (zoneId, zone) -> {
                if (zone == null) {
                  return;
                }
                at = new Location("zone", zoneId);
                block(launch, ToolPath.zoneId(zoneId), "zone " + zoneId, zone.launch(), roleIds, identities);
                or(zone.systems(), Map.<String, RawSystem>of())
                    .forEach(
                        (systemId, system) -> {
                          if (system != null) {
                            block(
                                launch, ToolPath.systemId(zoneId, systemId), "zone " + zoneId + ": system " + systemId,
                                system.launch(), roleIds, identities);
                          }
                        });
              });
      for (RawTool tool : or(raw.tools(), List.<RawTool>of())) {
        if (tool.id() != null && tools.stream().anyMatch(t -> t.id().equals(tool.id()))) {
          at = new Location("tool", tool.id());
          block(launch, ToolPath.toolId(tool.id()), "tool " + tool.id(), tool.launch(), roleIds, identities);
        }
      }
      at = Location.FILE;
      return launch;
    }

    private void block(
        Map<String, LaunchRules.Block> launch, String scope, String where, @Nullable RawLaunch raw, Set<String> roleIds,
        Set<String> identities) {
      if (raw == null) {
        return;
      }
      if (format == 1) {
        errors.add(where + ": launch rules need format: " + FORMAT + ". Before, roles had launch settings");
        return;
      }
      LaunchRules.Decision all = raw.all() == null ? null : decision(raw.all(), where + ": launch: all");
      RawTier roles = raw.roles();
      RawTier users = raw.users();
      Map<String, LaunchRules.Decision> roleRules =
          rules(roles, where + ": launch: roles", target -> roleIds.contains(target) ? null : "no role " + target);
      Map<String, LaunchRules.Decision> userRules =
          rules(
              users, where + ": launch: users",
              target -> identities.contains(target) ? null : "no user " + target + " among users");
      LaunchRules.Block block =
          new LaunchRules.Block(all, replace(roles, where + ": launch: roles"), roleRules,
              replace(users, where + ": launch: users"), userRules);
      if (!block.inherits()) {
        launch.put(scope, block);
      }
    }

    private boolean replace(@Nullable RawTier tier, String where) {
      if (tier == null || tier.mode() == null) {
        return false;
      }
      require(
          tier.mode().equals("merge") || tier.mode().equals("replace"),
          where + ": mode must be merge or replace. Leave it out to merge");
      return tier.mode().equals("replace");
    }

    private Map<String, LaunchRules.Decision> rules(
        @Nullable RawTier tier, String where, Function<String, @Nullable String> problem) {
      Map<String, LaunchRules.Decision> rules = new LinkedHashMap<>();
      if (tier == null || tier.rules() == null) {
        return rules;
      }
      tier.rules()
          .forEach(
              (target, value) -> {
                String wrong = problem.apply(target);
                if (wrong != null) {
                  errors.add(where + ": " + wrong);
                }
                LaunchRules.Decision decision = decision(or(value, ""), where + ": " + target);
                if (decision != null) {
                  rules.put(target, decision);
                }
              });
      return rules;
    }

    private LaunchRules.@Nullable Decision decision(String value, String where) {
      return switch (value) {
        case "allow" -> LaunchRules.Decision.ALLOW;
        case "deny" -> LaunchRules.Decision.DENY;
        default -> {
          errors.add(where + " must be allow or deny");
          yield null;
        }
      };
    }

    private void add(
        List<Permission> permissions, String role, RawAccess raw, List<Zone> zones, List<Tool> tools) {
      String toolId = raw.tool();
      String zoneId = raw.zone();
      String systemId = raw.system();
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
      } else if (format != 1 && (raw.launch() != null || raw.limits() != null)) {
        errors.add(
            where + ": in format " + FORMAT + ", launch rules are on zones, systems and tools, and limits on variants."
                + " A role's access is only for recordings");
      } else if (raw.launch() == null && raw.ownRecordings() == null && raw.othersRecordings() == null) {
        errors.add(
            where + ": " + (format == 1 ? "launch, ownRecordings or othersRecordings" : "ownRecordings or othersRecordings")
                + " is missing. Leave the entry out to inherit them all");
      } else {
        String scope = tool != null ? ToolPath.toolId(tool.id()) : ToolPath.parentId(or(zoneId, ""), systemId);
        boolean allowed = "allow".equals(raw.launch());
        require(
            raw.launch() == null || allowed || raw.launch().equals("none"),
            where + ": launch must be allow or none. Leave it out to inherit it");
        require(
            raw.limits() == null || (allowed && tool != null),
            where + ": limits are only for a tool, with launch: allow");
        Map<String, Limit> limits = raw.limits() == null || tool == null ? null : limits(tool, raw.limits(), where);
        permissions.add(
            new Permission(
                role, scope, raw.launch() == null ? null : new Access.Launch(allowed, limits),
                level(raw.ownRecordings(), where + ": ownRecordings"),
                level(raw.othersRecordings(), where + ": othersRecordings")));
      }
    }

    private Access.@Nullable Level level(@Nullable String value, String what) {
      if (value == null) {
        return null;
      }
      return switch (value) {
        case "none" -> Access.Level.NONE;
        case "replay" -> Access.Level.REPLAY;
        case "download" -> Access.Level.DOWNLOAD;
        default -> {
          errors.add(what + " must be none, replay or download. Leave it out to inherit it");
          yield null;
        }
      };
    }

    private Map<String, Limit> limits(Tool tool, Map<String, RawLimit> raw, String where) {
      Map<String, Limit> limits = new LinkedHashMap<>();
      require(!raw.isEmpty(), where + ": limits must have parameters. Leave them out for no limits");
      raw.forEach(
          (name, rawLimit) -> {
            Limit limit = limit(tool, name, rawLimit, where + ", limit " + name);
            if (limit != null) {
              limits.put(name, limit);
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
      require(raw.name() == null || !raw.name().isBlank(), where + "the name is empty");
      require(podman == (raw.container() != null), where + "container is for podman, which needs it");
      // Only in a file written before launch rules: since, rules keep out what's inherited, for every backend alike
      require(
          format == 1 || raw.explicitLaunch() == null,
          where + "explicitLaunch is gone in format " + FORMAT
              + ": deny all, and replace the rules of roles and users, in the tool's launch rules");
      boolean explicitLaunch = format == 1 && or(raw.explicitLaunch(), podman);
      require(format != 1 || !podman || explicitLaunch, where + "explicitLaunch is always on for podman");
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
      raw.forEach(
          (id, zone) -> {
            at = new Location("zone", id);
            zones.add(zone(id, zone));
          });
      if (!raw.containsKey(ToolPath.GENERAL)) {
        at = new Location("zone", ToolPath.GENERAL);
        zones.add(zone(ToolPath.GENERAL, null));
      }
      at = Location.FILE;
      // Users only see the names
      unique(zones, Zone::name, "a zone named");
      return zones;
    }

    private Zone zone(String id, @Nullable RawZone raw) {
      String where = "zone " + matching(id, ID, "zone id");
      String fallback = id.equals(ToolPath.GENERAL) ? "General" : id;
      if (raw == null) {
        return new Zone(id, fallback, false, true, List.of(), false);
      }
      boolean retired = or(raw.retired(), false);
      List<SystemGroup> systems = new ArrayList<>();
      or(raw.systems(), Map.<String, RawSystem>of())
          .forEach(
              (systemId, system) -> {
                String what = where + ": system " + matching(systemId, ID, where + ": system id");
                String name = system == null ? null : system.name();
                boolean systemRetired = system != null && or(system.retired(), false);
                require(systemRetired || !retired, what + ": the zone is retired, so the system must be as well");
                systems.add(new SystemGroup(systemId, groupName(what, name, systemId), systemRetired));
              });
      unique(systems, SystemGroup::name, where + ": a system named");
      return new Zone(
          id, groupName(where, raw.name(), fallback), or(raw.recordingOptional(), false), or(raw.ownReplay(), true),
          systems, retired);
    }

    /** Null if there's no such place. */
    private @Nullable ToolPath path(Tool tool, RawTool raw, List<Zone> zones) {
      String where = "tool " + tool.id() + ": ";
      String zoneId = or(raw.zone(), ToolPath.GENERAL);
      String systemId = raw.system();
      Zone zone = zones.stream().filter(z -> z.id().equals(zoneId)).findFirst().orElse(null);
      if (zone == null) {
        errors.add(where + "there's no zone " + zoneId + " in zones");
        return null;
      }
      // One that's retired is checked when it's back: its zone's policy may be stricter than it was
      boolean retired = or(raw.retired(), false);
      require(
          retired || tool.recording() == Tool.Recording.REQUIRED || zone.recordingOptional(),
          where + "it has to be recorded, unless zone " + zoneId + " has recordingOptional: true");
      require(retired || !zone.retired(), where + "zone " + zoneId + " is retired, so the tool must be as well");
      if (systemId == null) {
        return new ToolPath(zone.id(), zone.name(), null, null);
      }
      SystemGroup system =
          zone.systems().stream().filter(s -> s.id().equals(systemId)).findFirst().orElse(null);
      if (system == null) {
        errors.add(where + "zone " + zoneId + " has no system " + systemId);
        return null;
      }
      require(
          retired || !system.retired() || zone.retired(),
          where + "system " + systemId + " is retired, so the tool must be as well");
      return new ToolPath(zone.id(), zone.name(), system.id(), system.name());
    }

    private Arg arg(String tool, RawEntry entry, Map<String, Param> params, Set<String> used) {
      if (entry.text() != null) {
        return template(tool, entry.text(), params, used);
      }
      RawArg raw = Objects.requireNonNull(entry.arg());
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

    private Param param(String tool, String name, RawParam raw) {
      String where = tool + "parameter " + name + ": ";
      require(Tool.PARAM_NAME.matcher(name).matches(), where + "the name isn't valid");
      if (raw.type() == null) {
        errors.add(where + "type is missing");
        return new Param(name, null, null, Tool.Type.STRING, true, false, null, null, null, null, null, List.of(), false,
            false, false, List.of());
      }
      require(
          Stream.concat(Stream.ofNullable(raw.defaultValue()), or(raw.suggestions(), List.<RawValue>of()).stream())
              .allMatch(RawValue::isPlain),
          where + "the default and suggestions must be plain values");
      RawValue given = raw.defaultValue();
      String defaultValue = given == null ? null : text(raw.type(), given);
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
              or(raw.suggestions(), List.<RawValue>of()).stream().map(value -> text(raw.type(), value)).toList());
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

    /** As users' values are written, so that they can be compared. Empty if it's of another type, which is refused. */
    private static String text(Tool.Type type, RawValue value) {
      return switch (type) {
        case STRING, ENUM -> value.text();
        case BOOLEAN ->
            value.kind() == JsonToken.VALUE_TRUE ? "true" : value.kind() == JsonToken.VALUE_FALSE ? "false" : "";
        case INTEGER -> {
          BigDecimal integer = integer(value);
          yield integer != null ? integer.toBigInteger().toString() : "";
        }
        case NUMBER -> value.number() != null ? CommandResolver.number(value.number().toString()) : "";
      };
    }

    private static @Nullable BigDecimal integer(RawValue value) {
      return value.kind() == JsonToken.VALUE_NUMBER_INT ? value.number() : null;
    }

    private @Nullable BigDecimal bound(String where, Param param, @Nullable RawValue value) {
      return value == null || value.number() == null ? null : bound(where + ": ", param.type(), value.number());
    }

    /** {@code [a, b]}, or for a number also {@code {min: 1, max: 5}}. */
    private @Nullable Limit limit(Tool tool, String name, RawLimit raw, String where) {
      Param param = tool.params().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
      if (param == null) {
        errors.add(where + ": the tool has no such parameter");
        return null;
      }
      List<RawValue> values = raw.values();
      Map<String, RawValue> range = raw.range();
      Limit limit;
      if (values != null) {
        if (!values.stream().allMatch(RawValue::isPlain)) {
          errors.add(where + ": must be a list of plain values");
          return null;
        }
        limit = new Limit(values.stream().map(value -> text(param.type(), value)).toList(), null, null);
      } else if (range != null && param.isNumeric() && !range.isEmpty() && Set.of("min", "max").containsAll(range.keySet())
          && range.values().stream().allMatch(
              value -> (param.type() == Tool.Type.INTEGER ? integer(value) : value.number()) != null)) {
        limit = new Limit(null, bound(where, param, range.get("min")), bound(where, param, range.get("max")));
      } else {
        errors.add(where + ": must be a list of values" + (param.isNumeric() ? ", or min and max" : ""));
        return null;
      }
      String problem;
      try {
        problem = limit.problem(param);
      } catch (PatternSyntaxException e) {
        // Said of the parameter already
        return null;
      }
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
