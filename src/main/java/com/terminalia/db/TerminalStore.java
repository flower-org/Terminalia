package com.terminalia.db;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/** Terminals and their recordings' metadata. */
public final class TerminalStore {
  public record TerminalRow(
      String id,
      String userId,
      String toolId,
      String toolName,
      TerminalState state,
      @Nullable TerminationReason reason,
      @Nullable Integer exitCode,
      LocalDateTime createdAt,
      @Nullable LocalDateTime endedAt,
      @Nullable String recordingId) {}

  public record NewTerminal(
      String id,
      String userId,
      String toolId,
      String toolName,
      long toolVersion,
      String backend,
      @Nullable String host,
      String command,
      Instant createdAt,
      @Nullable String recordingId,
      Instant recordingExpiresAt) {}

  public record RecordingRow(
      String id,
      String userId,
      String terminalId,
      String toolId,
      String toolName,
      boolean inputRecorded,
      @Nullable Long sizeBytes,
      @Nullable Long durationMillis,
      LocalDateTime startedAt,
      LocalDateTime expiresAt) {}

  private static final String TERMINALS =
      "SELECT t.id, t.user_id, t.tool_id, t.tool_name, t.state, t.termination_reason, t.exit_code, t.created_at,"
          + " t.ended_at, r.id AS recording_id FROM terminals t LEFT JOIN recordings r ON r.terminal_id = t.id WHERE ";

  private static final String RECORDINGS =
      "SELECT r.id, r.user_id, r.terminal_id, t.tool_id, t.tool_name, r.input_recorded, r.size_bytes,"
          + " r.duration_millis, r.started_at, r.expires_at"
          + " FROM recordings r JOIN terminals t ON t.id = r.terminal_id WHERE ";

  private final Database database;

  public TerminalStore(Database database) {
    this.database = database;
  }

  /** Commits the STARTING terminal, its recording's metadata and its audit entry: only then may it start. */
  public CompletableFuture<Void> insert(NewTerminal t, Audit.Event event) {
    Tuple row = Tuple.tuple();
    row.addString(t.id()).addString(t.userId()).addString(t.toolId()).addString(t.toolName()).addLong(t.toolVersion())
        .addString(t.backend()).addString(t.host()).addString(t.command()).addString(TerminalState.STARTING.getValue())
        .addLocalDateTime(Database.utc(t.createdAt()));
    CompletableFuture<Void> inserted =
        database.transaction(
            c ->
                c.preparedQuery(
                        "INSERT INTO terminals (id, user_id, tool_id, tool_name, tool_version, backend, host, command,"
                            + " state, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .execute(row)
                    .compose(ignored -> insertRecording(c, t))
                    .compose(ignored -> Audit.insert(c, event)));
    return inserted.exceptionallyCompose(
        error -> {
          Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
          if (!(cause instanceof CommitOutcomeUnknownException)) {
            return CompletableFuture.failedFuture(cause);
          }
          return get(t.id())
              .thenCompose(
                  found -> found.isPresent()
                      ? CompletableFuture.<Void>completedFuture(null)
                      : CompletableFuture.failedFuture(cause));
        });
  }

  private static Future<Void> insertRecording(SqlClient c, NewTerminal t) {
    if (t.recordingId() == null) {
      return Future.succeededFuture();
    }
    return c.preparedQuery(
            "INSERT INTO recordings (id, user_id, terminal_id, input_recorded, started_at, expires_at)"
                + " VALUES (?, ?, ?, 0, ?, ?)")
        .execute(
            Tuple.of(
                t.recordingId(), t.userId(), t.id(), Database.utc(t.createdAt()), Database.utc(t.recordingExpiresAt())))
        .mapEmpty();
  }

  public CompletableFuture<Void> started(String id) {
    return database.read(
        c ->
            c.preparedQuery("UPDATE terminals SET state = ? WHERE id = ? AND ended_at IS NULL")
                .execute(Tuple.of(TerminalState.DETACHED.getValue(), id))
                .mapEmpty());
  }

  public CompletableFuture<Void> ended(
      String id,
      TerminalState state,
      @Nullable TerminationReason reason,
      @Nullable Integer exitCode,
      Instant endedAt,
      Audit.Event event) {
    Tuple row = Tuple.tuple();
    row.addString(state.getValue()).addString(reason == null ? null : reason.getValue()).addInteger(exitCode)
        .addLocalDateTime(Database.utc(endedAt)).addString(id);
    return database.transaction(
        c ->
            c.preparedQuery(
                    "UPDATE terminals SET state = ?, termination_reason = ?, exit_code = ?, ended_at = ? WHERE id = ?")
                .execute(row)
                .compose(ignored -> Audit.insert(c, event)));
  }

  /** Marks what an earlier run of the gateway left unfinished. Returns how many there were. */
  public CompletableFuture<Integer> endLeftovers() {
    return database.transaction(
        c ->
            c.query("UPDATE recordings SET size_bytes = 0, duration_millis = 0 WHERE size_bytes IS NULL")
                .execute()
                .compose(
                    ignored ->
                        c.preparedQuery(
                                "UPDATE terminals SET state = 'TERMINATED', termination_reason = 'GATEWAY_RESTART',"
                                    + " ended_at = ? WHERE ended_at IS NULL")
                            .execute(Tuple.of(Database.utc(Instant.now()))))
                .map(rows -> rows.rowCount()));
  }

  public CompletableFuture<Optional<TerminalRow>> get(String id) {
    return database
        .read(c -> c.preparedQuery(TERMINALS + "t.id = ?").execute(Tuple.of(id)))
        .thenApply(rows -> rows.size() == 0 ? Optional.empty() : Optional.of(terminal(rows.iterator().next())));
  }

  public CompletableFuture<Page<TerminalRow>> list(
      String userId, Set<TerminalState> states, Page.@Nullable Cursor after, int limit) {
    Tuple values = Tuple.of(userId);
    StringBuilder sql = new StringBuilder(TERMINALS).append("t.user_id = ?");
    if (!states.isEmpty()) {
      sql.append(states.stream().map(s -> "?").collect(Collectors.joining(", ", " AND t.state IN (", ")")));
      states.forEach(s -> values.addString(s.getValue()));
    }
    if (after != null) {
      sql.append(after.condition("t.created_at", "t.id", values));
    }
    values.addInteger(limit + 1);
    sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT ?");
    return database
        .read(c -> c.preparedQuery(sql.toString()).execute(values))
        .thenApply(
            rows -> {
              List<TerminalRow> found = new ArrayList<>();
              rows.forEach(row -> found.add(terminal(row)));
              return Page.of(found, limit, t -> new Page.Cursor(t.createdAt(), t.id()));
            });
  }

  private static TerminalRow terminal(Row row) {
    String reason = row.getString(5);
    return new TerminalRow(
        row.getString(0), row.getString(1), row.getString(2), row.getString(3), TerminalState.fromValue(row.getString(4)),
        reason == null ? null : TerminationReason.fromValue(reason), row.getInteger(6), row.getLocalDateTime(7),
        row.getLocalDateTime(8), row.getString(9));
  }

  public CompletableFuture<Void> recordingFinished(String id, long sizeBytes, long durationMillis) {
    return database.read(
        c ->
            c.preparedQuery("UPDATE recordings SET size_bytes = ?, duration_millis = ? WHERE id = ?")
                .execute(Tuple.of(sizeBytes, durationMillis, id))
                .mapEmpty());
  }

  public CompletableFuture<Void> deleteRecording(String id) {
    return database.read(c -> c.preparedQuery("DELETE FROM recordings WHERE id = ?").execute(Tuple.of(id)).mapEmpty());
  }

  public CompletableFuture<List<String>> expiredRecordings() {
    return database
        .read(
            c ->
                c.preparedQuery(
                        "SELECT id FROM recordings WHERE expires_at < ? AND size_bytes IS NOT NULL LIMIT 1000")
                    .execute(Tuple.of(Database.utc(Instant.now()))))
        .thenApply(
            rows -> {
              List<String> ids = new ArrayList<>();
              rows.forEach(row -> ids.add(row.getString(0)));
              return ids;
            });
  }

  public CompletableFuture<Optional<RecordingRow>> recording(String id) {
    return database
        .read(c -> c.preparedQuery(RECORDINGS + "r.id = ?").execute(Tuple.of(id)))
        .thenApply(rows -> rows.size() == 0 ? Optional.empty() : Optional.of(recording(rows.iterator().next())));
  }

  /** Recordings of {@code userId}, or of everyone if it's null. */
  public CompletableFuture<Page<RecordingRow>> recordings(
      @Nullable String userId,
      @Nullable String toolId,
      @Nullable LocalDateTime from,
      @Nullable LocalDateTime before,
      Page.@Nullable Cursor after,
      int limit) {
    Tuple values = Tuple.tuple();
    StringBuilder sql = new StringBuilder(RECORDINGS).append("1 = 1");
    if (userId != null) {
      sql.append(" AND r.user_id = ?");
      values.addString(userId);
    }
    if (toolId != null) {
      sql.append(" AND t.tool_id = ?");
      values.addString(toolId);
    }
    if (from != null) {
      sql.append(" AND r.started_at >= ?");
      values.addLocalDateTime(from);
    }
    if (before != null) {
      sql.append(" AND r.started_at < ?");
      values.addLocalDateTime(before);
    }
    if (after != null) {
      sql.append(after.condition("r.started_at", "r.id", values));
    }
    values.addInteger(limit + 1);
    sql.append(" ORDER BY r.started_at DESC, r.id DESC LIMIT ?");
    return database
        .read(c -> c.preparedQuery(sql.toString()).execute(values))
        .thenApply(
            rows -> {
              List<RecordingRow> found = new ArrayList<>();
              rows.forEach(row -> found.add(recording(row)));
              return Page.of(found, limit, r -> new Page.Cursor(r.startedAt(), r.id()));
            });
  }

  private static RecordingRow recording(Row row) {
    return new RecordingRow(
        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5),
        row.getLong(6), row.getLong(7), row.getLocalDateTime(8), row.getLocalDateTime(9));
  }
}
