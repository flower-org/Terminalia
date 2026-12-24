package com.terminalia.tool;

import com.terminalia.tool.Tool.Param;
import com.terminalia.web.ApiException;
import com.terminalia.web.ApiException.Field;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

  /**
   * Fails with 400 for values the tool doesn't accept, and 403 for values none of the permissions allows. An
   * IOException means a secret couldn't be read.
   */
  public static Resolved resolve(ToolAccess access, Map<String, ?> given, Secrets secrets) throws IOException {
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
      String value = raw == null ? param.defaultValue() : text(raw);
      if (value == null) {
        if (param.required()) {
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
    if (access.permissions().stream().noneMatch(limits -> fits(tool, limits, values))) {
      throw ApiException.denied("Your permissions don't allow these parameter values");
    }
    Map<String, String> masked = new LinkedHashMap<>(values);
    Set<String> sensitive = new HashSet<>();
    for (Param param : tool.params()) {
      String value = values.get(param.name());
      if (param.sensitive() && value != null) {
        sensitive.add(value);
        masked.put(param.name(), Masker.MASK);
      }
    }
    for (String name : secretNames(tool)) {
      String value = secrets.get(name);
      sensitive.add(value);
      values.put(SECRET + name, value);
      masked.put(SECRET + name, Masker.MASK);
    }
    Map<String, String> env = new LinkedHashMap<>();
    tool.env().forEach((name, value) -> env.put(name, expand(value, values)));
    return new Resolved(expand(tool.args(), values), env, expand(tool.args(), masked), new Masker(sensitive));
  }

  static Set<String> secretNames(Tool tool) {
    Set<String> names = new HashSet<>();
    Stream.concat(tool.args().stream(), tool.env().values().stream())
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
    return tool.params().stream()
        .allMatch(
            param -> {
              Limit limit = limits.get(param.name());
              String value = values.get(param.name());
              return limit == null || value == null || limit.allows(param, value);
            });
  }

  private static @Nullable String text(Object raw) {
    return raw instanceof String || raw instanceof Number || raw instanceof Boolean ? raw.toString() : "";
  }

  private static boolean hasType(Param param, Object raw) {
    return switch (param.type()) {
      case INTEGER -> raw instanceof Integer || raw instanceof Long;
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
      case INTEGER -> checkInteger(param, value);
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

  private static @Nullable String checkInteger(Param param, String value) {
    long number;
    try {
      number = Long.parseLong(value);
    } catch (NumberFormatException e) {
      return "must be an integer";
    }
    if (param.min() != null && number < param.min()) {
      return "must be at least " + param.min();
    }
    return param.max() != null && number > param.max() ? "must be at most " + param.max() : null;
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

  /** Each placeholder expands within its own argument: a value never becomes several, nor is it expanded again. */
  private static List<String> expand(List<String> args, Map<String, String> values) {
    return args.stream().map(arg -> expand(arg, values)).toList();
  }

  private static String expand(String text, Map<String, String> values) {
    return PLACEHOLDER
        .matcher(text)
        .replaceAll(
            found -> {
              String value = values.get(found.group(1));
              if (value == null) {
                // The import refuses tools for which this can happen
                throw new IllegalStateException("No value for " + found.group());
              }
              return Matcher.quoteReplacement(value);
            });
  }
}
