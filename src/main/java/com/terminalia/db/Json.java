package com.terminalia.db;

import tools.jackson.databind.json.JsonMapper;

/** JSON as it's stored in TEXT columns. */
public final class Json {
  public static final JsonMapper MAPPER = JsonMapper.builder().build();

  private Json() {}

  public static String write(Object value) {
    return MAPPER.writeValueAsString(value);
  }
}
