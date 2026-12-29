package com.terminalia.tool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/** A tool a user may run, with the limits of each role that allows it: a launch must fit one of them in full. */
public record ToolAccess(
    Tool tool,
    long version,
    ToolPath path,
    /* Whether its zone allows tools that don't have to be recorded */
    boolean recordingOptional,
    List<Map<String, Limit>> permissions) {

  /**
   * Why nobody can use the tool, whatever their roles allow. The import refuses all of this, but the database may still
   * have it.
   */
  public static List<String> problems(Tool tool, boolean recordingOptional) {
    if (isIncomplete(tool)) {
      return List.of("parts of its definition are missing");
    }
    List<String> problems = new ArrayList<>();
    if (tool.recording() != Tool.Recording.REQUIRED && !recordingOptional) {
      problems.add("its zone needs its tools to be recorded, but this one doesn't have to be");
    }
    for (Tool.Param param : tool.params()) {
      if (!Tool.PARAM_NAME.matcher(param.name()).matches()) {
        problems.add("parameter " + param.name() + ": the name isn't valid");
      }
      param.sensitiveProblems().forEach(problem -> problems.add("parameter " + param.name() + ": " + problem));
      try {
        Pattern.compile(param.pattern() == null ? "" : param.pattern());
      } catch (PatternSyntaxException e) {
        problems.add("parameter " + param.name() + ": the pattern isn't valid");
        continue;
      }
      // Without the values, and not of a sensitive one, which can't have any
      if (!param.sensitive()
          && Stream.concat(Stream.ofNullable(param.defaultValue()), param.suggestions().stream())
              .anyMatch(value -> CommandResolver.check(param, value) != null)) {
        problems.add("parameter " + param.name() + ": the default or a suggestion isn't valid");
      }
      // A variant's limit, checked as the import checks it, and named without what it quotes
      Limit limit = param.limit();
      if (limit != null && limit.problem(param) != null) {
        problems.add("parameter " + param.name() + ": its limit doesn't suit it");
      }
    }
    return problems;
  }

  /** Whether something is null that never is in what the import writes. Nothing else can be read of it then. */
  public static boolean isIncomplete(Tool tool) {
    return hasNull(tool.id(), tool.name(), tool.backend(), tool.runAs(), tool.env(), tool.recording())
        || hasNull(tool.args(), tool.params())
        || hasNull(tool.args().toArray())
        || tool.params().stream()
            .anyMatch(
                p ->
                    p == null || hasNull(p.name(), p.type(), p.values()) || hasNull(p.values().toArray())
                        || hasNull(p.suggestions().toArray()));
  }

  private static boolean hasNull(@Nullable Object... parts) {
    return Arrays.stream(parts).anyMatch(Objects::isNull);
  }
}
