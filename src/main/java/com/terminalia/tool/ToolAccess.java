package com.terminalia.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A tool a user may run, with the limits of each of their roles' permissions: a launch must fit one of them in full. */
public record ToolAccess(
    Tool tool,
    long version,
    ToolPath path,
    /* Whether its zone allows tools that don't have to be recorded */
    boolean recordingOptional,
    List<Map<String, Limit>> permissions) {

  /**
   * Why the tool can't be used without the risk of showing sensitive values, or of allowing more than its permissions
   * mean to. The import refuses all of this, but the database may still have it.
   */
  public List<String> problems() {
    List<String> problems = new ArrayList<>();
    if (tool.recording() != Tool.Recording.REQUIRED && !recordingOptional) {
      problems.add("its zone needs its tools to be recorded, but this one doesn't have to be");
    }
    for (Tool.Param param : tool.params()) {
      if (!Tool.PARAM_NAME.matcher(param.name()).matches()) {
        problems.add("parameter " + param.name() + ": the name isn't valid");
      }
      param.sensitiveProblems().forEach(problem -> problems.add("parameter " + param.name() + ": " + problem));
      if (param.sensitive() && permissions.stream().anyMatch(limits -> limits.containsKey(param.name()))) {
        problems.add("parameter " + param.name() + ": a permission lists the values of a sensitive parameter");
      }
    }
    for (Map<String, Limit> limits : permissions) {
      limits.forEach(
          (name, limit) -> {
            Tool.Param param = tool.params().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
            if (param == null) {
              problems.add("a permission limits " + name + ", which isn't a parameter");
            } else if ((limit.min() != null || limit.max() != null)
                && param.type() != Tool.Type.INTEGER && param.type() != Tool.Type.NUMBER) {
              problems.add("a permission limits " + name + " to a range, but it isn't a number");
            }
          });
    }
    return problems;
  }
}
