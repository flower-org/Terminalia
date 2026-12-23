package com.terminalia.db;

import com.terminalia.web.ApiException;
import io.vertx.sqlclient.Tuple;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/** One page of a list ordered newest first, by a time and then an id. */
public record Page<T>(List<T> items, @Nullable String next) {
  /** Where a page starts: after the item with this time and id. */
  public record Cursor(LocalDateTime time, String id) {
    public static @Nullable Cursor parse(@Nullable String text) {
      if (text == null) {
        return null;
      }
      try {
        String[] parts = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8).split(" ", 2);
        return new Cursor(LocalDateTime.parse(parts[0]), UUID.fromString(parts[1]).toString());
      } catch (IllegalArgumentException | DateTimeParseException | ArrayIndexOutOfBoundsException e) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_cursor", "The cursor isn't valid");
      }
    }

    String format() {
      return Base64.getUrlEncoder().withoutPadding().encodeToString((time + " " + id).getBytes(StandardCharsets.UTF_8));
    }

    String condition(String timeColumn, String idColumn, Tuple values) {
      values.addLocalDateTime(time).addLocalDateTime(time).addString(id);
      return " AND (" + timeColumn + " < ? OR (" + timeColumn + " = ? AND " + idColumn + " < ?))";
    }
  }

  /** From {@code rows}, read with a limit of one more than {@code limit} to know whether there's a next page. */
  static <T> Page<T> of(List<T> rows, int limit, Function<T, Cursor> cursor) {
    return rows.size() <= limit
        ? new Page<>(rows, null)
        : new Page<>(rows.subList(0, limit), cursor.apply(rows.get(limit - 1)).format());
  }
}
