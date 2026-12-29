package com.terminalia.tool;

import com.terminalia.tool.Tool.Arg;
import com.terminalia.tool.Tool.Param;
import com.terminalia.web.ApiException;
import com.terminalia.web.ApiException.Field;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/** Turns a tool and the user's parameters into an argument array. Nothing here ever builds a shell command. */
public final class CommandResolver {
  static final Pattern PLACEHOLDER = Pattern.compile("\\{((?:secret:[a-z0-9-]+)|(?:[A-Za-z][A-Za-z0-9_]*))}");
  static final int DEFAULT_MAX_LENGTH = 256;
  static final String SECRET = "secret:";

  private CommandResolver() {}

  /**
   * {@code args} and {@code env} to run with, and the arguments with sensitive values masked, to store and log.
   * {@code masker} masks the same values in the tool's output.
   */
  public record Resolved(List<String> args, Map<String, String> env, List<String> maskedArgs, Masker masker) {}

  /** What a launch would run, as its user may see it: the executable and its arguments. Partial if some are hidden. */
  public record Preview(List<Shown> command, boolean partial) {}

  /** {@code masked} if something in it is replaced by the mask, which a user could also have typed. */
  public record Shown(String text, boolean masked) {}

  /**
   * Fails with 400 for values the tool doesn't accept, and 403 for values none of the user's roles allows. An
   * IOException means a secret couldn't be read.
   */
  public static Resolved resolve(ToolAccess access, Map<String, ?> given, Secrets secrets) throws IOException {
    Tool tool = access.tool();
    Map<String, String> values = values(access, given, false);
    Set<String> sensitive = new HashSet<>();
    for (Param param : tool.params()) {
      String value = values.get(param.name());
      if (param.sensitive() && value != null) {
        sensitive.add(value);
      }
    }
    // Apart from the values, so that neither can ever stand in for the other
    Map<String, String> secretValues = new HashMap<>();
    for (String name : secretNames(tool)) {
      secretValues.put(name, secrets.get(name));
    }
    sensitive.addAll(secretValues.values());
    Map<String, String> env = new LinkedHashMap<>();
    tool.env().forEach((name, value) -> env.put(name, expand(value, Map.of(), secretValues)));
    Map<String, String> masked = masked(tool, values);
    Map<String, String> maskedSecrets = maskedSecrets(tool);
    return new Resolved(
        tool.args().stream().flatMap(arg -> expand(arg, values, secretValues).stream()).toList(),
        env,
        tool.args().stream().flatMap(arg -> expand(arg, masked, maskedSecrets).stream()).toList(),
        new Masker(sensitive));
  }

  /**
   * What {@link #resolve} would run, without reading any secret. Fails as that does. Values of sensitive parameters
   * aren't needed, checked or shown: what's given for them only tells whether they're there.
   */
  public static Preview preview(ToolAccess access, Map<String, ?> given) {
    Tool tool = access.tool();
    if (!tool.showCommand()) {
      throw ApiException.denied("This tool's command isn't shown");
    }
    Map<String, String> masked = masked(tool, values(access, given, true));
    Map<String, String> maskedSecrets = maskedSecrets(tool);
    List<Shown> command = new ArrayList<>();
    if (tool.executable() != null) {
      command.add(new Shown(tool.executable(), false));
    }
    for (Arg arg : tool.args()) {
      if (!arg.hidden()) {
        List<String> expanded = expand(arg, masked, maskedSecrets);
        for (int i = 0; i < expanded.size(); i++) {
          // Of an option and its value, only the value
          command.add(new Shown(expanded.get(i), i == expanded.size() - 1 && isMasked(tool, arg)));
        }
      }
    }
    return new Preview(command, tool.args().stream().anyMatch(Arg::hidden));
  }

  private static boolean isMasked(Tool tool, Arg arg) {
    List<String> names = arg.kind() == Arg.Kind.TEXT ? placeholders(arg) : List.of(String.valueOf(arg.param()));
    return names.stream()
        .anyMatch(
            name ->
                name.startsWith(SECRET) || tool.params().stream().anyMatch(p -> p.sensitive() && p.name().equals(name)));
  }

  private static List<String> placeholders(Arg arg) {
    return PLACEHOLDER.matcher(String.valueOf(arg.text())).results().map(found -> found.group(1)).toList();
  }

  /** A part of the command for the form: the executable, a constant, or a parameter with its option's name. */
  public record Part(@Nullable String text, @Nullable String param, boolean executable, boolean masked) {}

  /** The parts in the command's order, each parameter once, without what's hidden. Secrets are masked. */
  public static List<Part> layout(Tool tool) {
    List<Part> parts = new ArrayList<>();
    if (tool.executable() != null) {
      parts.add(new Part(tool.executable(), null, true, false));
    }
    Set<String> seen = new HashSet<>();
    for (Arg arg : tool.args()) {
      if (arg.hidden()) {
        continue;
      }
      if (arg.kind() != Arg.Kind.TEXT) {
        if (seen.add(String.valueOf(arg.param()))) {
          parts.add(new Part(arg.text(), arg.param(), false, false));
        }
        continue;
      }
      List<String> names = placeholders(arg);
      if (names.stream().allMatch(name -> name.startsWith(SECRET))) {
        String masked = PLACEHOLDER.matcher(String.valueOf(arg.text())).replaceAll(Masker.MASK);
        parts.add(new Part(masked, null, false, !names.isEmpty()));
      }
      names.stream()
          .filter(name -> !name.startsWith(SECRET) && seen.add(name))
          .forEach(name -> parts.add(new Part(null, name, false, false)));
    }
    return parts;
  }

  /** The values by name, without those left out, if the tool accepts them and one of the user's roles allows them. */
  private static Map<String, String> values(ToolAccess access, Map<String, ?> given, boolean preview) {
    Tool tool = access.tool();
    List<Field> errors = new ArrayList<>();
    Map<String, String> values = new LinkedHashMap<>();
    for (String name : given.keySet()) {
      if (tool.params().stream().noneMatch(p -> p.name().equals(name))) {
        errors.add(new Field("params." + name, "is not a parameter of this tool"));
      }
    }
    for (Param param : tool.params()) {
      Object raw = given.get(param.name());
      if (raw == null && param.optional() && (param.startsOmitted() || given.containsKey(param.name()))) {
        continue;
      }
      if (preview && param.sensitive()) {
        values.put(param.name(), Masker.MASK);
        continue;
      }
      String value = raw == null ? param.defaultValue() : text(param, raw);
      if (value == null) {
        if (param.required() || param.optional()) {
          errors.add(new Field("params." + param.name(), "is required"));
        }
        continue;
      }
      String error = raw != null && !hasType(param, raw) ? "must be of type " + param.type() : check(param, value);
      if (error != null) {
        errors.add(new Field("params." + param.name(), error));
      } else {
        values.put(param.name(), value);
      }
    }
    if (!errors.isEmpty()) {
      throw ApiException.invalidParameters(errors);
    }
    // A variant's own limits are met as a role's were: by the whole launch, with nothing that's limited left out
    Map<String, Limit> own = limits(tool);
    if (access.permissions().stream().noneMatch(limits -> fits(tool, limits, values))
        || (!own.isEmpty() && !fits(tool, own, values))) {
      throw ApiException.denied("Your permissions don't allow these parameter values");
    }
    return values;
  }

  /** What a variant narrows its parameters to, by name. Empty for any other tool. */
  public static Map<String, Limit> limits(Tool tool) {
    Map<String, Limit> limits = new LinkedHashMap<>();
    tool.params().stream().filter(p -> p.limit() != null).forEach(p -> limits.put(p.name(), p.limit()));
    return limits;
  }

  /**
   * What the user's permissions allow of the tool, for the form: a variant's own limits, which then take the place of
   * the roles'. Roles have no limits on a variant: the migration that makes variants takes them away.
   */
  public static List<Map<String, Limit>> permissions(ToolAccess access) {
    Map<String, Limit> own = limits(access.tool());
    return own.isEmpty() ? access.permissions() : List.of(own);
  }

  private static Map<String, String> masked(Tool tool, Map<String, String> values) {
    Map<String, String> masked = new LinkedHashMap<>(values);
    tool.params().stream().filter(Param::sensitive).forEach(p -> masked.replace(p.name(), Masker.MASK));
    return masked;
  }

  private static Map<String, String> maskedSecrets(Tool tool) {
    return secretNames(tool).stream().collect(Collectors.toMap(name -> name, name -> Masker.MASK));
  }

  static Set<String> secretNames(Tool tool) {
    Set<String> names = new HashSet<>();
    Stream.concat(
            tool.args().stream().filter(arg -> arg.kind() == Arg.Kind.TEXT).map(arg -> String.valueOf(arg.text())),
            tool.env().values().stream())
        .forEach(
            text -> {
              Matcher matcher = PLACEHOLDER.matcher(text);
              while (matcher.find()) {
                if (matcher.group(1).startsWith(SECRET)) {
                  names.add(matcher.group(1).substring(SECRET.length()));
                }
              }
            });
    return names;
  }

  private static boolean fits(Tool tool, Map<String, Limit> limits, Map<String, String> values) {
    // One on a parameter that the tool no longer has can't be checked, so it isn't met
    Set<String> names = tool.params().stream().map(Param::name).collect(Collectors.toSet());
    if (!names.containsAll(limits.keySet())) {
      return false;
    }
    return tool.params().stream()
        .allMatch(
            param -> {
              Limit limit = limits.get(param.name());
              String value = values.get(param.name());
              // One that's left out isn't allowed: the tool would use its own default, whatever that is
              return limit == null || (value != null && limit.allows(param, value));
            });
  }

  private static String text(Param param, Object raw) {
    if (param.type() == Tool.Type.NUMBER && raw instanceof Number) {
      return number(raw.toString());
    }
    return raw instanceof String || raw instanceof Number || raw instanceof Boolean ? raw.toString() : "";
  }

  /** A supported number as it's written in arguments. Others stay as they are, for {@link #check} to refuse. */
  static String number(String text) {
    try {
      BigDecimal number = new BigDecimal(text);
      return Tool.isSupported(number) ? Tool.decimal(number).toPlainString() : text;
    } catch (NumberFormatException e) {
      return text;
    }
  }

  private static boolean hasType(Param param, Object raw) {
    return switch (param.type()) {
      case INTEGER -> raw instanceof Integer || raw instanceof Long;
      case NUMBER -> raw instanceof Number;
      case BOOLEAN -> raw instanceof Boolean;
      default -> raw instanceof String;
    };
  }

  /** What's wrong with {@code value}, or null. Also checks defaults and limits when tools are imported. */
  static @Nullable String check(Param param, String value) {
    if (param.sensitive() && value.length() < Masker.MIN_LENGTH) {
      return "must be at least " + Masker.MIN_LENGTH + " characters, as shorter values can't be masked";
    }
    return switch (param.type()) {
      case INTEGER, NUMBER -> checkNumber(param, value);
      case BOOLEAN -> value.equals("true") || value.equals("false") ? null : "must be true or false";
      case ENUM -> checkEnum(param, value);
      case STRING -> checkString(param, value);
    };
  }

  private static @Nullable String checkEnum(Param param, String value) {
    if (param.values().contains(value)) {
      return null;
    }
    return param.sensitive() ? "isn't allowed" : "must be one of " + String.join(", ", param.values());
  }

  private static @Nullable String checkNumber(Param param, String value) {
    BigDecimal number;
    try {
      number = param.type() == Tool.Type.INTEGER ? BigDecimal.valueOf(Long.parseLong(value)) : new BigDecimal(value);
    } catch (NumberFormatException e) {
      return param.type() == Tool.Type.INTEGER ? "must be an integer" : "must be a number";
    }
    if (param.type() == Tool.Type.NUMBER && !Tool.isSupported(number)) {
      return "must have at most 15 digits, and at most 30 zeros before or after them";
    }
    if (param.min() != null && number.compareTo(param.min()) < 0) {
      return "must be at least " + param.min().toPlainString();
    }
    return param.max() != null && number.compareTo(param.max()) > 0
        ? "must be at most " + param.max().toPlainString()
        : null;
  }

  private static @Nullable String checkString(Param param, String value) {
    int maxLength = param.maxLength() == null ? DEFAULT_MAX_LENGTH : param.maxLength();
    if (value.length() > maxLength) {
      return "must be at most " + maxLength + " characters";
    }
    if (value.chars().anyMatch(Character::isISOControl)) {
      return "must not contain control characters";
    }
    if (value.startsWith("-") && !param.allowLeadingDash()) {
      return "must not start with -";
    }
    return param.pattern() != null && !Pattern.matches(param.pattern(), value) ? "has the wrong format" : null;
  }

  /** What becomes of one entry: no argument, one or two. A value never becomes several, nor is it expanded again. */
  private static List<String> expand(Arg arg, Map<String, String> values, Map<String, String> secrets) {
    String text = String.valueOf(arg.text());
    if (arg.kind() == Arg.Kind.TEXT) {
      return List.of(expand(text, values, secrets));
    }
    String value = values.get(String.valueOf(arg.param()));
    if (value == null) {
      return List.of();
    }
    return switch (arg.kind()) {
      case PARAM -> List.of(value);
      case OPTION -> List.of(text, value);
      case JOINED -> List.of(text + "=" + value);
      case FLAG -> value.equals("true") ? List.of(text) : List.of();
      case TEXT -> throw new IllegalStateException("Text has no parameter");
    };
  }

  private static String expand(String text, Map<String, String> values, Map<String, String> secrets) {
    return PLACEHOLDER
        .matcher(text)
        .replaceAll(
            found -> {
              String name = found.group(1);
              String value =
                  name.startsWith(SECRET) ? secrets.get(name.substring(SECRET.length())) : values.get(name);
              if (value == null) {
                // The import refuses tools for which this can happen
                throw new IllegalStateException("No value for " + found.group());
              }
              return Matcher.quoteReplacement(value);
            });
  }
}
