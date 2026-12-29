package com.terminalia.tool;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Variants: commands derived from another, their base, that narrow some of its parameters. A variant runs exactly what
 * its base runs. Only its id, name and description are its own, and the limits on its parameters, which are checked as
 * a role's limits were before there were variants.
 */
public final class Variants {
  private Variants() {}

  /** Why {@code limits} can't narrow {@code base}, empty if they can. Problems may quote a limit's values. */
  public static List<String> problems(Tool base, Map<String, Limit> limits) {
    List<String> problems = new ArrayList<>();
    if (base.params().stream().anyMatch(p -> p.limit() != null)) {
      problems.add("its base is a variant itself");
    }
    if (limits.isEmpty()) {
      problems.add("it narrows no parameter");
    }
    for (Map.Entry<String, Limit> limit : new TreeMap<>(limits).entrySet()) {
      String name = limit.getKey();
      Tool.Param param = base.params().stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
      String problem = param == null ? "its base has no such parameter" : limit.getValue().problem(param);
      if (problem != null) {
        problems.add(name + ": " + problem);
      }
    }
    return problems;
  }

  /**
   * The variant of {@code base} with its own id, name and description, and its parameters narrowed to {@code limits}.
   *
   * @throws IllegalArgumentException if {@link #problems} has any
   */
  public static Tool derive(
      Tool base, String id, String name, @Nullable String description, Map<String, Limit> limits) {
    List<String> problems = problems(base, limits);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("Variant " + id + " of " + base.id() + ": " + String.join("; ", problems));
    }
    return new Tool(
        id, name, description, base.backend(), base.host(), base.runAs(), base.executable(), base.args(), base.env(),
        base.container(), base.params().stream().map(p -> p.limited(limits.get(p.name()))).toList(), base.recording(),
        base.showCommand(), base.explicitLaunch());
  }

  /**
   * What a tool runs, and how: all of it except its id, name and description, and what a variant narrows its
   * parameters to. A variant and its base must have the same.
   */
  public static Tool execution(Tool tool) {
    return new Tool(
        "", "", null, tool.backend(), tool.host(), tool.runAs(), tool.executable(), tool.args(), tool.env(),
        tool.container(), tool.params().stream().map(p -> p.limited(null)).toList(), tool.recording(),
        tool.showCommand(), tool.explicitLaunch());
  }

  /**
   * How a variant that narrows {@code limits} may allow more with {@code now} as its base than with {@code was}: for each
   * parameter, by name, whether what it allows grows, or may, or the parameter is new and not narrowed. Without values,
   * as they may not be shown. Empty if it allows no more.
   */
  public static List<String> widening(Tool was, Tool now, Map<String, Limit> limits) {
    List<String> widening = new ArrayList<>();
    for (Tool.Param param : now.params()) {
      Tool.Param before = was.params().stream().filter(p -> p.name().equals(param.name())).findFirst().orElse(null);
      Limit limit = limits.get(param.name());
      if (before == null) {
        widening.add(param.name() + ": new in its base, and not narrowed");
      } else if (limit != null) {
        String how = widening(before, param, limit);
        if (how != null) {
          widening.add(param.name() + ": " + how);
        }
      }
    }
    return widening;
  }

  /** Null if {@code limit} allows no more of {@code now} than of {@code was}. */
  private static @Nullable String widening(Tool.Param was, Tool.Param now, Limit limit) {
    if (was.type() != now.type() || was.sensitive() != now.sensitive()) {
      return "may allow more, as its type changed";
    }
    if (limit.values() != null) {
      // What the limit lists, and the parameter accepts
      List<String> before = limit.values().stream().filter(v -> CommandResolver.check(was, v) == null).toList();
      boolean more = limit.values().stream().anyMatch(v -> CommandResolver.check(now, v) == null && !before.contains(v));
      return more ? "allows more of the values it narrows to" : null;
    }
    // A range: of what it narrows to, what the parameter accepts. Null is unbounded
    @Nullable BigDecimal lowWas = lower(was.min(), limit.min());
    @Nullable BigDecimal lowNow = lower(now.min(), limit.min());
    @Nullable BigDecimal highWas = upper(was.max(), limit.max());
    @Nullable BigDecimal highNow = upper(now.max(), limit.max());
    boolean lower = lowWas != null && (lowNow == null || lowNow.compareTo(lowWas) < 0);
    boolean higher = highWas != null && (highNow == null || highNow.compareTo(highWas) > 0);
    return lower || higher ? "allows a wider range" : null;
  }

  private static @Nullable BigDecimal lower(@Nullable BigDecimal a, @Nullable BigDecimal b) {
    return a == null ? b : b == null ? a : a.max(b);
  }

  private static @Nullable BigDecimal upper(@Nullable BigDecimal a, @Nullable BigDecimal b) {
    return a == null ? b : b == null ? a : a.min(b);
  }

  /** Whether {@code variant} runs exactly what {@code base} runs. */
  public static boolean runsAs(Tool variant, Tool base) {
    return execution(variant).equals(execution(base));
  }
}
