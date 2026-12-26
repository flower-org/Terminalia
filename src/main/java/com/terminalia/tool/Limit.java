package com.terminalia.tool;

import java.math.BigDecimal;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** What a permission narrows one parameter to: a list of values, or for a number a range. */
public record Limit(@Nullable List<String> values, @Nullable BigDecimal min, @Nullable BigDecimal max) {
  public boolean allows(Tool.Param param, String value) {
    if (values != null && !values.contains(value)) {
      return false;
    }
    if (param.isNumeric()) {
      BigDecimal number = new BigDecimal(value);
      return (min == null || number.compareTo(min) >= 0) && (max == null || number.compareTo(max) <= 0);
    }
    // A range of what isn't a number any more: the tool has changed since
    return min == null && max == null;
  }

  /** Why it doesn't suit the parameter, or null. The import refuses it, but the database may still have it. */
  @Nullable String problem(Tool.Param param) {
    if (param.sensitive()) {
      return "the values of a sensitive parameter can't be listed, as users would see them";
    }
    if (values == null ? min == null && max == null : values.isEmpty()) {
      return "it has no values";
    }
    if (values != null) {
      for (String value : values) {
        String error = CommandResolver.check(param, value);
        if (error != null) {
          return value + " " + error;
        }
      }
    }
    if ((min != null || max != null) && !param.isNumeric()) {
      return "a range is only for a number";
    }
    if (isInverted(min, max)) {
      return "min is more than max";
    }
    return isInverted(min, param.max()) || isInverted(param.min(), max) ? "allows none of the tool's values" : null;
  }

  static boolean isInverted(@Nullable BigDecimal min, @Nullable BigDecimal max) {
    return min != null && max != null && min.compareTo(max) > 0;
  }
}
