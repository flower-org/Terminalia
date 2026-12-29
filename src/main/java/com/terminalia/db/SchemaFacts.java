package com.terminalia.db;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * What information_schema says of some tables: which there are, their columns, indexes and foreign keys. The upgrade
 * compares it with what each of its schema changes expects before and after, so that it never runs one twice, nor one
 * whose tables are neither: then it stops, and names the difference.
 */
final class SchemaFacts {
  /** Any value: for what servers differ in, such as the default collation. */
  static final String ANY = "*";

  /**
   * One thing information_schema says.
   *
   * @param kind TABLE, COLUMN, INDEX or FOREIGN_KEY
   * @param name of the column or index; for a foreign key its columns, as servers name constraints differently
   * @param attributes what has to be so of it: for a column its type, character set, collation, whether it may be null
   *     and its default; for an index whether it's unique and its columns; for a foreign key what it refers to
   */
  record Fact(String kind, String table, String name, Map<String, @Nullable String> attributes) {
    Fact {
      attributes = new TreeMap<>(attributes);
    }

    String key() {
      return kind + " " + table + (kind.equals("TABLE") ? "" : "." + name);
    }

    /** Whether {@code actual} is this, with wildcards. */
    boolean matches(Fact actual) {
      if (!key().equals(actual.key())) {
        return false;
      }
      for (Map.Entry<String, @Nullable String> expected : attributes.entrySet()) {
        if (!ANY.equals(expected.getValue())
            && !Objects.equals(expected.getValue(), actual.attributes().get(expected.getKey()))) {
          return false;
        }
      }
      return true;
    }

    @Override
    public String toString() {
      return key() + (attributes.isEmpty() ? "" : " " + attributes);
    }
  }

  static Fact table(String table) {
    return new Fact("TABLE", table, table, Map.of());
  }

  /**
   * @param type as COLUMN_TYPE has it, such as varchar(8) or tinyint(1)
   * @param charset null for one without
   */
  static Fact column(
      String table, String name, String type, @Nullable String charset, @Nullable String collation, boolean nullable,
      @Nullable String defaultValue) {
    Map<String, @Nullable String> attributes = new LinkedHashMap<>();
    attributes.put("type", type);
    attributes.put("charset", charset);
    attributes.put("collation", collation);
    attributes.put("nullable", nullable ? "YES" : "NO");
    attributes.put("default", defaultValue);
    return new Fact("COLUMN", table, name, attributes);
  }

  static Fact index(String table, String name, boolean unique, String... columns) {
    return new Fact("INDEX", table, name, Map.of("unique", String.valueOf(unique), "columns", String.join(",", columns)));
  }

  static Fact foreignKey(String table, List<String> columns, String refTable, List<String> refColumns) {
    return new Fact(
        "FOREIGN_KEY", table, String.join(",", columns),
        Map.of("references", refTable + "(" + String.join(",", refColumns) + ")"));
  }

  /** Where the tables are, as a schema change finds them. */
  enum State {
    BEFORE,
    AFTER,
    NEITHER
  }

  /**
   * A schema change: one statement, which servers of the upgrade's versions run atomically.
   *
   * @param before what has to be so before it, and is no longer after, unless {@code after} says so as well
   * @param after what has to be so after it
   */
  record Step(String name, String sql, List<Fact> before, List<Fact> after) {
    Step {
      before = List.copyOf(before);
      after = List.copyOf(after);
    }

    /** The same change undone. */
    Step undone(String sql) {
      return new Step("undo " + name, sql, /* before= */ after, /* after= */ before);
    }

    Set<String> tables() {
      Set<String> tables = new TreeSet<>();
      before.forEach(fact -> tables.add(fact.table()));
      after.forEach(fact -> tables.add(fact.table()));
      return tables;
    }

    State state(Map<String, Fact> actual) {
      if (holds(before, after, actual)) {
        return State.BEFORE;
      }
      return holds(after, before, actual) ? State.AFTER : State.NEITHER;
    }

    /** What isn't as before nor as after: for the message that stops the upgrade. No values of rows, only of tables. */
    String difference(Map<String, Fact> actual) {
      List<String> lines = new ArrayList<>();
      for (List<Fact> side : List.of(before, after)) {
        List<String> wrong = new ArrayList<>();
        List<Fact> other = side == before ? after : before;
        for (Fact fact : side) {
          Fact found = actual.get(fact.key());
          if (found == null) {
            wrong.add("missing " + fact);
          } else if (!fact.matches(found)) {
            wrong.add("expected " + fact + ", found " + found);
          }
        }
        for (Fact fact : other) {
          if (side.stream().noneMatch(f -> f.key().equals(fact.key())) && actual.containsKey(fact.key())) {
            wrong.add("unexpected " + actual.get(fact.key()));
          }
        }
        lines.add((side == before ? "Not as before: " : "Not as after: ") + String.join("; ", wrong));
      }
      return name + ": the tables are neither as before it nor as after it, so it doesn't guess. " + String.join(". ",
          lines);
    }

    /** All of {@code present} is so, and of {@code other} what {@code present} doesn't have isn't there. */
    private static boolean holds(List<Fact> present, List<Fact> other, Map<String, Fact> actual) {
      for (Fact fact : present) {
        Fact found = actual.get(fact.key());
        if (found == null || !fact.matches(found)) {
          return false;
        }
      }
      for (Fact fact : other) {
        if (present.stream().noneMatch(f -> f.key().equals(fact.key())) && actual.containsKey(fact.key())) {
          return false;
        }
      }
      return true;
    }
  }

  private SchemaFacts() {}

  /** What there is of these tables, by {@link Fact#key()}. */
  static Future<Map<String, Fact>> read(SqlClient db, Collection<String> tables) {
    Map<String, Fact> facts = new TreeMap<>();
    if (tables.isEmpty()) {
      return Future.succeededFuture(facts);
    }
    String in = String.join(", ", tables.stream().map(t -> "?").toList());
    Tuple names = Tuple.tuple();
    tables.forEach(names::addString);
    Map<String, List<String>> indexColumns = new TreeMap<>();
    Map<String, Boolean> indexUnique = new TreeMap<>();
    Map<String, List<String[]>> keys = new TreeMap<>();
    return db.preparedQuery(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name IN (" + in
                + ")")
        .execute(names)
        .compose(rows -> {
          rows.forEach(row -> facts.put(table(row.getString(0)).key(), table(row.getString(0))));
          return db.preparedQuery(
                  "SELECT table_name, column_name, column_type, character_set_name, collation_name, is_nullable,"
                      + " column_default FROM information_schema.columns WHERE table_schema = DATABASE()"
                      + " AND table_name IN (" + in + ")")
              .execute(names);
        })
        .compose(rows -> {
          for (Row row : rows) {
            Fact fact =
                column(
                    row.getString(0), row.getString(1), row.getString(2).toLowerCase(Locale.ROOT), row.getString(3),
                    row.getString(4), "YES".equals(row.getString(5)), defaultValue(row.getValue(6)));
            facts.put(fact.key(), fact);
          }
          return db.preparedQuery(
                  "SELECT table_name, index_name, non_unique, column_name FROM information_schema.statistics"
                      + " WHERE table_schema = DATABASE() AND table_name IN (" + in + ") ORDER BY table_name,"
                      + " index_name, seq_in_index")
              .execute(names);
        })
        .compose(rows -> {
          for (Row row : rows) {
            String key = row.getString(0) + "\u0000" + row.getString(1);
            indexColumns.computeIfAbsent(key, k -> new ArrayList<>()).add(row.getString(3));
            indexUnique.put(key, String.valueOf(row.getValue(2)).equals("0"));
          }
          return db.preparedQuery(
                  "SELECT table_name, constraint_name, column_name, referenced_table_name, referenced_column_name"
                      + " FROM information_schema.key_column_usage WHERE table_schema = DATABASE()"
                      + " AND table_name IN (" + in + ") AND referenced_table_name IS NOT NULL"
                      + " ORDER BY table_name, constraint_name, ordinal_position")
              .execute(names);
        })
        .map(rows -> {
          indexColumns.forEach((key, columns) -> {
            String[] parts = key.split("\u0000", 2);
            Fact fact = index(parts[0], parts[1], indexUnique.getOrDefault(key, false), columns.toArray(String[]::new));
            facts.put(fact.key(), fact);
          });
          for (Row row : rows) {
            keys.computeIfAbsent(row.getString(0) + "\u0000" + row.getString(1), k -> new ArrayList<>())
                .add(new String[] {row.getString(2), row.getString(3), row.getString(4)});
          }
          keys.forEach((key, columns) -> {
            String table = key.split("\u0000", 2)[0];
            Fact fact =
                foreignKey(
                    table, columns.stream().map(c -> c[0]).toList(), columns.get(0)[1],
                    columns.stream().map(c -> c[2]).toList());
            facts.put(fact.key(), fact);
          });
          return facts;
        });
  }

  /** MariaDB writes a default of NULL as the text NULL, and quotes text; MySQL does neither. */
  static @Nullable String defaultValue(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    String text = value.toString();
    if (text.equals("NULL")) {
      return null;
    }
    if (text.length() >= 2 && text.startsWith("'") && text.endsWith("'")) {
      return text.substring(1, text.length() - 1);
    }
    return text;
  }
}
