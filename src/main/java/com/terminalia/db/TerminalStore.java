package com.terminalia.db;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.tool.Access;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/** Terminals and their recordings' metadata. */
public final class TerminalStore {
  /** Whether it was recorded, at least at first, is null until it has started. The path is that of its launch. */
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
      @Nullable String recordingId,
      @Nullable Boolean recorded,
      ToolPath path) {}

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
      Instant recordingExpiresAt,
      ToolPath path,
      boolean recordingRequired) {}

  public record RecordingRow(
      String id,
      String userId,
      String terminalId,
      String toolId,
      String toolName,
      boolean inputRecorded,
      RecordingState state,
      @Nullable RecordingProblem problem,
      @Nullable Long sizeBytes,
      @Nullable Long durationMillis,
      LocalDateTime startedAt,
      LocalDateTime expiresAt,
      ToolPath path) {}

  /** How a recording ended. The size and duration are of what can be replayed. */
  public record RecordingEnd(
      RecordingState state, @Nullable RecordingProblem problem, long sizeBytes, long durationMillis) {}

  /** How a terminal ended. The recording is null if it has none, or what it has is dealt with separately. */
  public record TerminalEnd(
      String id,
      TerminalState state,
      @Nullable TerminationReason reason,
      @Nullable Integer exitCode,
      Instant endedAt,
      @Nullable String recordingId,
      @Nullable RecordingEnd recording,
      Audit.Event event) {}

  /** A terminal without an end. */
  public record Unfinished(String id, String toolId, @Nullable String recordingId) {}

  /**
   * Joins a terminal and its recording, if the user may still see that. One that has expired is as good as deleted,
   * which can take a while. Who may see it depends on its owner, tool and path, so these must be the terminal's too. The
   * parameter is the current time.
   */
  private static final String AVAILABLE =
      "r.terminal_id = t.id AND r.user_id = t.user_id AND r.tool_id = t.tool_id AND r.parent_id = t.parent_id"
          + " AND r.expires_at > ?";

  private static final String TERMINALS =
      "SELECT t.id, t.user_id, t.tool_id, t.tool_name, t.state, t.termination_reason, t.exit_code, t.created_at,"
          + " t.ended_at, r.id AS recording_id, t.recorded, t.parent_id, t.zone_name, t.system_name"
          + " FROM terminals t LEFT JOIN recordings r ON r.state <> 'FAILED' AND " + AVAILABLE + " WHERE ";

  private static final String RECORDINGS =
      "SELECT r.id, r.user_id, r.terminal_id, r.tool_id, t.tool_name, r.input_recorded, r.size_bytes,"
          + " r.duration_millis, r.started_at, r.expires_at, r.state, r.problem, r.parent_id, t.zone_name,"
          + " t.system_name"
          + " FROM recordings r JOIN terminals t ON " + AVAILABLE + " WHERE ";

  private final Database database;

  public TerminalStore(Database database) {
    this.database = database;
  }

  /**
   * Commits the STARTING terminal, its recording's metadata and its audit entry: only then may it start. Fails with
   * CommitOutcomeUnknownException if they may have been committed nevertheless.
   */
  public CompletableFuture<Void> insert(NewTerminal t, Audit.Event event) {
    Tuple row = Tuple.tuple();
    row.addString(t.id()).addString(t.userId()).addString(t.toolId()).addString(t.toolName()).addLong(t.toolVersion())
        .addString(t.backend()).addString(t.host()).addString(t.command()).addString(TerminalState.STARTING.getValue())
        .addLocalDateTime(Database.utc(t.createdAt())).addString(t.path().parentId()).addString(t.path().zoneName())
        .addString(t.path().systemName()).addBoolean(t.recordingRequired());
    CompletableFuture<Void> inserted =
        database.transaction(
            c ->
                c.preparedQuery(
                        "INSERT INTO terminals (id, user_id, tool_id, tool_name, tool_version, backend, host, command,"
                            + " state, created_at, parent_id, zone_name, system_name, recording_required)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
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
              .exceptionally(ignored -> Optional.empty())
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
            "INSERT INTO recordings (id, user_id, terminal_id, tool_id, parent_id, input_recorded, state, started_at,"
                + " expires_at) VALUES (?, ?, ?, ?, ?, 0, 'RECORDING', ?, ?)")
        .execute(
            Tuple.of(
                t.recordingId(), t.userId(), t.id(), t.toolId(), t.path().parentId(), Database.utc(t.createdAt()),
                Database.utc(t.recordingExpiresAt())))
        .mapEmpty();
  }

  /** Changes no final state: if this had to be repeated, the end may have been saved before. */
  public CompletableFuture<Void> started(String id, boolean recorded) {
    return database.read(
        c ->
            c.preparedQuery("UPDATE terminals SET state = IF(ended_at IS NULL, ?, state), recorded = ? WHERE id = ?")
                .execute(Tuple.of(TerminalState.DETACHED.getValue(), recorded, id))
                .mapEmpty());
  }

  /**
   * Saves the terminal's end together with its recording's, so they can't contradict each other. Does nothing if it has
   * an end already, or doesn't exist: so it can be repeated if it isn't known whether it was committed.
   */
  public CompletableFuture<Void> ended(TerminalEnd end) {
    TerminationReason reason = end.reason();
    String recordingId = end.recordingId();
    RecordingEnd recording = end.recording();
    Tuple row = Tuple.tuple();
    row.addString(end.state().getValue()).addString(reason == null ? null : reason.getValue())
        .addInteger(end.exitCode()).addLocalDateTime(Database.utc(end.endedAt())).addString(end.id());
    return database.transaction(
        c ->
            c.preparedQuery(
                    "UPDATE terminals SET state = ?, termination_reason = ?, exit_code = ?, ended_at = ? WHERE id = ?"
                        + " AND ended_at IS NULL")
                .execute(row)
                .compose(
                    updated -> {
                      if (updated.rowCount() == 0) {
                        return Future.succeededFuture();
                      }
                      Future<Void> recorded =
                          recordingId == null || recording == null
                              ? Future.succeededFuture()
                              : endRecording(c, recordingId, recording, "");
                      return recorded.compose(ignored -> Audit.insert(c, end.event(), end.endedAt()));
                    }));
  }

  private static Future<Void> endRecording(SqlClient c, String id, RecordingEnd end, String condition) {
    RecordingProblem problem = end.problem();
    return c.preparedQuery(
            "UPDATE recordings SET state = ?, problem = ?, size_bytes = ?, duration_millis = ? WHERE id = ?" + condition)
        .execute(
            Tuple.of(
                end.state().getValue(), problem == null ? null : problem.getValue(), end.sizeBytes(),
                end.durationMillis(), id))
        .mapEmpty();
  }

  public CompletableFuture<Void> recordingEnded(String id, RecordingEnd end) {
    return database.read(c -> endRecording(c, id, end, ""));
  }

  /** For a tool that goes on without. Its audit entry is written with it, and only once if this is repeated. */
  public CompletableFuture<Void> recordingNotStarted(String id, Audit.Event event, Instant at) {
    return database.transaction(
        c ->
            c.preparedQuery(
                    "UPDATE recordings SET state = 'FAILED', problem = 'NOT_STARTED', size_bytes = 0,"
                        + " duration_millis = 0 WHERE id = ? AND state = 'RECORDING'")
                .execute(Tuple.of(id))
                .compose(updated -> updated.rowCount() == 0 ? Future.succeededFuture() : Audit.insert(c, event, at)));
  }

  /** Like {@link #recordingEnded}, for one an earlier run left unfinished. */
  public CompletableFuture<Void> recordingRecovered(String id, RecordingEnd end) {
    return database.read(c -> endRecording(c, id, end, " AND state IN ('RECORDING', 'UNREADABLE')"));
  }

  /** For one an earlier run left unfinished: it's among the {@link #unfinishedRecordings} again next time. */
  public CompletableFuture<Void> recordingUnreadable(String id) {
    return database.read(
        c ->
            c.preparedQuery("UPDATE recordings SET state = 'UNREADABLE' WHERE id = ? AND state = 'RECORDING'")
                .execute(Tuple.of(id))
                .mapEmpty());
  }

  public CompletableFuture<List<String>> unfinishedRecordings() {
    return ids("SELECT id FROM recordings WHERE state IN ('RECORDING', 'UNREADABLE')", Tuple.tuple());
  }

  private CompletableFuture<List<String>> ids(String sql, Tuple values) {
    return database
        .read(c -> c.preparedQuery(sql).execute(values))
        .thenApply(
            rows -> {
              List<String> ids = new ArrayList<>();
              rows.forEach(row -> ids.add(row.getString(0)));
              return ids;
            });
  }

  /** Marks the terminals an earlier run of the gateway left unfinished. Returns how many there were. */
  public CompletableFuture<Integer> endLeftovers() {
    LocalDateTime now = Database.utc(Instant.now());
    return database.transaction(
        c ->
            c.preparedQuery(
                    "INSERT INTO audit_events (id, occurred_at, event_type, outcome, terminal_id, tool_id, details)"
                        + " SELECT UUID(), ?, 'END', 'ALLOWED', id, tool_id, 'GATEWAY_RESTART, found at the next start'"
                        + " FROM terminals WHERE ended_at IS NULL")
                .execute(Tuple.of(now))
                .compose(
                    ignored ->
                        c.preparedQuery(
                                "UPDATE terminals SET state = 'TERMINATED', termination_reason = 'GATEWAY_RESTART',"
                                    + " ended_at = ? WHERE ended_at IS NULL")
                            .execute(Tuple.of(now)))
                .map(rows -> rows.rowCount()));
  }

  public CompletableFuture<List<Unfinished>> unfinished() {
    return database
        .read(
            c ->
                c.query(
                        "SELECT t.id, t.tool_id, r.id FROM terminals t LEFT JOIN recordings r ON r.terminal_id = t.id"
                            + " WHERE t.ended_at IS NULL")
                    .execute())
        .thenApply(
            rows -> {
              List<Unfinished> found = new ArrayList<>();
              rows.forEach(row -> found.add(new Unfinished(row.getString(0), row.getString(1), row.getString(2))));
              return found;
            });
  }

  public CompletableFuture<Optional<TerminalRow>> get(String id) {
    return database
        .read(c -> c.preparedQuery(TERMINALS + "t.id = ?").execute(Tuple.of(now(), id)))
        .thenApply(rows -> rows.size() == 0 ? Optional.empty() : Optional.of(terminal(rows.iterator().next())));
  }

  public CompletableFuture<Page<TerminalRow>> list(
      String userId, Set<TerminalState> states, Page.@Nullable Cursor after, int limit) {
    Tuple values = Tuple.of(now(), userId);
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
        row.getLocalDateTime(8), row.getString(9), row.getBoolean(10), path(row, 11));
  }

  public CompletableFuture<Void> deleteRecording(String id) {
    return database.read(c -> c.preparedQuery("DELETE FROM recordings WHERE id = ?").execute(Tuple.of(id)).mapEmpty());
  }

  /** The id of the directory that the recordings are in, if it's known yet. */
  public CompletableFuture<Optional<String>> recordingStorage() {
    return ids("SELECT id FROM recording_storage", Tuple.tuple()).thenApply(ids -> ids.stream().findFirst());
  }

  public CompletableFuture<Void> setRecordingStorage(String id) {
    return database.read(
        c -> c.preparedQuery("INSERT IGNORE INTO recording_storage (id) VALUES (?)").execute(Tuple.of(id)).mapEmpty());
  }

  public CompletableFuture<List<String>> expiredRecordings() {
    return ids(
        "SELECT id FROM recordings WHERE expires_at < ? AND state <> 'RECORDING' LIMIT 1000",
        Tuple.of(Database.utc(Instant.now())));
  }

  private static LocalDateTime now() {
    return Database.utc(Instant.now());
  }

  /** Empty also if it has expired, or doesn't agree with its terminal. */
  public CompletableFuture<Optional<RecordingRow>> recording(String id) {
    return database
        .read(c -> c.preparedQuery(RECORDINGS + "r.id = ?").execute(Tuple.of(now(), id)))
        .thenApply(
            rows -> {
              Row row = rows.size() == 0 ? null : rows.iterator().next();
              // Damaged in the database, with its terminal
              return row == null || !ToolPath.isParentId(row.getString(12))
                  ? Optional.empty()
                  : Optional.of(recording(row));
            });
  }

  /** A tool, and where it was when it was launched. */
  private record LaunchPath(String toolId, String parentId) {}

  /** Those that {@code access} lets {@code viewer} replay at least, and only {@code userId}'s if it isn't null. */
  public CompletableFuture<Page<RecordingRow>> recordings(
      String viewer,
      Access access,
      @Nullable String userId,
      @Nullable String toolId,
      @Nullable LocalDateTime from,
      @Nullable LocalDateTime before,
      Page.@Nullable Cursor after,
      int limit) {
    return database
        .read(c -> c.query("SELECT DISTINCT tool_id, parent_id FROM recordings").execute())
        .thenCompose(
            rows -> {
              // By what's allowed, never by what isn't: there may be new paths by the time the recordings are read
              Tuple values = Tuple.of(now());
              List<String> visible = new ArrayList<>();
              for (boolean own : List.of(true, false)) {
                List<LaunchPath> paths = new ArrayList<>();
                rows.forEach(row -> paths.add(new LaunchPath(row.getString(0), row.getString(1))));
                paths.removeIf(
                    path ->
                        (toolId != null && !toolId.equals(path.toolId()))
                            || access.recordings(own, path.toolId(), path.parentId()) == Access.Level.NONE);
                if (!paths.isEmpty() && (userId == null || userId.equals(viewer) == own)) {
                  values.addString(viewer);
                  paths.forEach(path -> values.addString(path.toolId()).addString(path.parentId()));
                  visible.add(
                      "r.user_id " + (own ? "=" : "<>") + " ? AND (r.tool_id, r.parent_id) IN ("
                          + String.join(", ", Collections.nCopies(paths.size(), "(?, ?)")) + ")");
                }
              }
              return visible.isEmpty()
                  ? CompletableFuture.completedFuture(new Page<RecordingRow>(List.of(), null))
                  : page("(" + String.join(" OR ", visible) + ")", values, userId, from, before, after, limit);
            });
  }

  private CompletableFuture<Page<RecordingRow>> page(
      String visible,
      Tuple values,
      @Nullable String userId,
      @Nullable LocalDateTime from,
      @Nullable LocalDateTime before,
      Page.@Nullable Cursor after,
      int limit) {
    StringBuilder sql = new StringBuilder(RECORDINGS).append(visible);
    if (userId != null) {
      sql.append(" AND r.user_id = ?");
      values.addString(userId);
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

  /** From the parent's id and the two names, which start at {@code column}. */
  private static ToolPath path(Row row, int column) {
    return ToolPath.of(row.getString(column), row.getString(column + 1), row.getString(column + 2));
  }

  private static RecordingRow recording(Row row) {
    String problem = row.getString(11);
    return new RecordingRow(
        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5),
        RecordingState.fromValue(row.getString(10)), problem == null ? null : RecordingProblem.fromValue(problem),
        row.getLong(6), row.getLong(7), row.getLocalDateTime(8), row.getLocalDateTime(9),
        path(row, 12));
  }
}
