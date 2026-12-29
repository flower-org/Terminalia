package com.terminalia.db;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/** The append-only audit log. */
public final class Audit {
  private static final Logger LOGGER = LogManager.getLogger(Audit.class);

  public enum Type {
    SIGN_IN, LAUNCH, ATTACH, DETACH, TERMINATE, END, RECORD, VIEW_RECORDING, DOWNLOAD_RECORDING, DELETE_RECORDING,
    IMPORT, CONFIGURE, UPGRADE
  }

  public enum Outcome { ALLOWED, DENIED, FAILED }

  /** Who did it: all of it null for what the gateway does itself. */
  public record Actor(@Nullable String userId, @Nullable String certSerial, @Nullable String sourceAddress) {
    public static final Actor GATEWAY = new Actor(null, null, null);
  }

  public record Event(
      Type type,
      Outcome outcome,
      Actor actor,
      @Nullable String terminalId,
      @Nullable String toolId,
      @Nullable String details) {}

  private final Database database;

  public Audit(Database database) {
    this.database = database;
  }

  /** Writes the event on its own, without waiting. If it can't be written, it goes to the application's log. */
  public void record(Event event) {
    Instant now = Instant.now();
    database
        .read(client -> insert(client, event, now))
        .exceptionally(
            error -> {
              LOGGER.error("Couldn't write to the audit log: {}", event, error);
              return null;
            });
  }

  /** Writes the event as part of a transaction. */
  public static Future<Void> insert(SqlClient client, Event event) {
    return insert(client, event, Instant.now());
  }

  /** Like the other, for what happened {@code at} an earlier time. */
  static Future<Void> insert(SqlClient client, Event event, Instant at) {
    String tool = event.toolId();
    Tuple row = Tuple.tuple();
    row.addString(UUID.randomUUID().toString())
        .addLocalDateTime(Database.utc(at))
        .addString(event.type().name())
        .addString(event.outcome().name())
        .addString(event.actor().userId())
        .addString(event.actor().certSerial())
        .addString(event.actor().sourceAddress())
        .addString(event.terminalId())
        .addString(tool != null && tool.length() > 64 ? tool.substring(0, 64) : tool)
        .addString(event.details());
    return client
        .preparedQuery(
            "INSERT INTO audit_events (id, occurred_at, event_type, outcome, user_id, cert_serial, source_address,"
                + " terminal_id, tool_id, details) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
        .execute(row)
        .mapEmpty();
  }
}
