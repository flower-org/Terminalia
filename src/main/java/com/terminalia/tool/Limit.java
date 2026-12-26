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
    if (param.type() == Tool.Type.INTEGER || param.type() == Tool.Type.NUMBER) {
      BigDecimal number = new BigDecimal(value);
      return (min == null || number.compareTo(min) >= 0) && (max == null || number.compareTo(max) <= 0);
    }
    // A range of what isn't a number any more: the tool has changed since
    return min == null && max == null;
  }
}
