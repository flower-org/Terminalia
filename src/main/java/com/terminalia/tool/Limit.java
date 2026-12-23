package com.terminalia.tool;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** What a permission narrows one parameter to: a list of values, or for an integer a range. */
public record Limit(@Nullable List<String> values, @Nullable Long min, @Nullable Long max) {
  boolean allows(Tool.Param param, String value) {
    if (values != null && !values.contains(value)) {
      return false;
    }
    if (param.type() == Tool.Type.INTEGER) {
      long number = Long.parseLong(value);
      return (min == null || number >= min) && (max == null || number <= max);
    }
    return true;
  }
}
