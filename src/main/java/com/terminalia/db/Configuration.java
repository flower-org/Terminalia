package com.terminalia.db;

import com.terminalia.tool.ImportFile;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The revision of users, roles, permissions, zones, systems and tools together, and the history of their changes. Every
 * transaction that changes any of them first calls {@link #lock}, before it reads what it will change, and ends with
 * {@link #commit}. That way there's one at a time, also on Galera, where all of them update the same row.
 */
public final class Configuration {
  private Configuration() {}

  /**
   * Which configuration it is.
   *
   * @param number one more with each change, from 0 for an empty database
   * @param id a new one with each change: two databases, or one before and after it's restored, can have the same number
   */
  public record Revision(long number, String id) {
    @Override
    public String toString() {
      return number + "-" + id;
    }

    /** As {@link #toString} writes it; empty if it isn't. */
    public static Optional<Revision> parse(String text) {
      if (!ImportFile.REVISION.matcher(text).matches()) {
        return Optional.empty();
      }
      int dash = text.indexOf('-');
      return Optional.of(new Revision(Long.parseLong(text.substring(0, dash)), text.substring(dash + 1)));
    }
  }

  /**
   * The configuration as a whole, now.
   *
   * @param adminEdited whether it was ever changed in the browser. That stays so
   */
  public record State(Revision revision, boolean adminEdited) {}

  /** UPGRADE is the revision the upgrade to version 9 writes, with what it changed. */
  public enum Source { IMPORT, ADMIN, UPGRADE }

  /**
   * Something that can change.
   *
   * @param kind USER, ROLE, ZONE, SYSTEM or TOOL
   * @param id of a user or a role, or of a scope for the others
   */
  public record Item(String kind, String id) implements Comparable<Item> {
    @Override
    public int compareTo(Item other) {
      return Comparator.comparing(Item::kind).thenComparing(Item::id).compare(this, other);
    }
  }

  /** A value that's compared, but never written to the history: that it has changed is all that's said. */
  record Hidden(Object value) {
    @Override
    public String toString() {
      return "hidden";
    }
  }

  /**
   * What has changed about an item.
   *
   * @param details JSON by the name of each field that has: its values before and after, or only that it was added,
   *     changed or removed if they're hidden
   */
  public record Change(Item item, String details) {}

  /**
   * Waits until no other transaction changes the configuration, and keeps others waiting until this one ends. Then fails
   * unless the tables are still of this version: an upgrade marks them while it holds this lock, so what checked the
   * version before it began doesn't write what it no longer understands.
   */
  public static Future<State> lock(SqlClient db) {
    return state(db, "FOR UPDATE")
        .compose(
            state ->
                db.query("SELECT version FROM schema_version").execute()
                    .compose(
                        rows -> {
                          Integer version = rows.size() == 1 ? rows.iterator().next().getInteger(0) : null;
                          return version != null && version == Database.SCHEMA_VERSION
                              ? Future.succeededFuture(state)
                              : Future.failedFuture(
                                  new IllegalStateException(
                                      "The tables are of version " + version + " now, not " + Database.SCHEMA_VERSION
                                          + ": an upgrade has begun. Nothing was changed"));
                        }));
  }

  /** Keeps others from changing it until this transaction ends, without waiting for those that only read it. */
  static Future<State> share(SqlClient db) {
    return state(db, "LOCK IN SHARE MODE");
  }

  /** Only for the upgrade, which locks it while the tables aren't of this version. */
  static Future<State> lockForUpgrade(SqlClient db) {
    return state(db, "FOR UPDATE");
  }

  /**
   * As it's committed, waiting for a change that's being made. Others may change it after this, until this transaction
   * ends, but not on another Galera node: read it again after the rest to know whether it's still the same. Needs only
   * SELECT, but on MySQL 8.0.21.
   */
  static Future<State> read(SqlClient db) {
    return state(db, "LOCK IN SHARE MODE");
  }

  private static Future<State> state(SqlClient db, String lock) {
    return db.query("SELECT revision, revision_id, admin_edited FROM configuration WHERE id = 1 " + lock)
        .execute()
        .compose(
            rows -> {
              if (rows.size() != 1) {
                return Future.failedFuture(new IllegalStateException("The table configuration has no row"));
              }
              Row row = rows.iterator().next();
              return Future.succeededFuture(
                  new State(new Revision(row.getLong(0), row.getString(1)), row.getBoolean(2)));
            });
  }

  /**
   * Gives the configuration a new revision, as part of the transaction that has changed it. Only if something has.
   *
   * @param current what {@link #lock} returned in this transaction
   * @param userId who did it, or null if that isn't known, as for an import
   */
  public static Future<Revision> commit(
      SqlClient db, State current, Source source, @Nullable String userId, List<Change> changes) {
    if (changes.isEmpty()) {
      throw new IllegalArgumentException("Nothing has changed");
    }
    Revision next = new Revision(current.revision().number() + 1, UUID.randomUUID().toString());
    Future<Void> done =
        db.preparedQuery("UPDATE configuration SET revision = ?, revision_id = ?, admin_edited = ? WHERE id = 1")
            .execute(Tuple.of(next.number(), next.id(), current.adminEdited() || source == Source.ADMIN))
            .compose(
                x ->
                    db.preparedQuery(
                            "INSERT INTO configuration_revisions (revision, revision_id, changed_at, source, user_id)"
                                + " VALUES (?, ?, ?, ?, ?)")
                        .execute(
                            Tuple.of(next.number(), next.id(), Database.utc(Instant.now()), source.name(), userId)))
            .mapEmpty();
    for (Change change : changes) {
      done =
          done.compose(
              x ->
                  db.preparedQuery(
                          "INSERT INTO configuration_changes (revision, kind, item_id, details) VALUES (?, ?, ?, ?)")
                      .execute(
                          Tuple.of(next.number(), change.item().kind(), change.item().id(), change.details()))
                      .mapEmpty());
    }
    return done.map(next);
  }

  /** What's different, by item. The values of an item are by name, and may be such maps themselves. */
  static List<Change> changes(Map<Item, Map<String, Object>> before, Map<Item, Map<String, Object>> after) {
    Set<Item> items = new TreeSet<>(before.keySet());
    items.addAll(after.keySet());
    List<Change> changes = new ArrayList<>();
    for (Item item : items) {
      Map<String, Object> details =
          compared(before.getOrDefault(item, Map.of()), after.getOrDefault(item, Map.of()));
      if (!details.isEmpty()) {
        changes.add(new Change(item, Json.write(details)));
      }
    }
    return changes;
  }

  private static Map<String, Object> compared(Map<?, ?> before, Map<?, ?> after) {
    Set<Object> names = new TreeSet<>(before.keySet());
    names.addAll(after.keySet());
    Map<String, Object> details = new TreeMap<>();
    for (Object name : names) {
      Object from = before.get(name);
      Object to = after.get(name);
      if (Objects.equals(from, to)) {
        continue;
      }
      if (isMap(from) && isMap(to)) {
        Map<String, Object> inner = compared(map(from), map(to));
        if (!inner.isEmpty()) {
          details.put(String.valueOf(name), inner);
        }
      } else if (from instanceof Hidden || to instanceof Hidden) {
        details.put(String.valueOf(name), Map.of("hidden", from == null ? "added" : to == null ? "removed" : "changed"));
      } else {
        Map<String, Object> values = new LinkedHashMap<>();
        if (from != null) {
          values.put("before", from);
        }
        if (to != null) {
          values.put("after", to);
        }
        details.put(String.valueOf(name), values);
      }
    }
    return details;
  }

  /** Also if there's none. */
  private static boolean isMap(@Nullable Object value) {
    return value == null || value instanceof Map;
  }

  private static Map<?, ?> map(@Nullable Object value) {
    return value == null ? Map.of() : (Map<?, ?>) value;
  }
}
