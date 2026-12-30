package com.terminalia.db;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.tool.RecordingAccess;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;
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
      ToolPath path,
      String userName,
      boolean required,
      @Nullable Deletion deletion) {
    public RecordingRow deleted(Deletion now) {
      return new RecordingRow(
          id, userId, terminalId, toolId, toolName, inputRecorded, state, problem, sizeBytes, durationMillis, startedAt,
          expiresAt, path, userName, required, now);
    }
  }

  /** That an admin has deleted a recording. The file may still have to follow. */
  public record Deletion(LocalDateTime at, String by, boolean fileDeleted) {}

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
          + " FROM terminals t LEFT JOIN recordings r ON r.state <> 'FAILED' AND r.deleted_at IS NULL AND "
          + AVAILABLE + " WHERE ";

  private static final String RECORDING =
      "r.id, r.user_id, r.terminal_id, r.tool_id, t.tool_name, r.input_recorded, r.size_bytes, r.duration_millis,"
          + " r.started_at, r.expires_at, r.state, r.problem, r.parent_id, t.zone_name, t.system_name,"
          + " t.recording_required, (SELECT u.display_name FROM users u WHERE u.id = r.user_id) AS user_name, r.deleted_at,"
          + " (SELECT u.display_name FROM users u WHERE u.id = r.deleted_by) AS deleted_by_name, r.file_deleted_at";

  private static final String ORDER = " ORDER BY r.started_at DESC, r.id DESC LIMIT ?";

  private static final String BY_USER = "idx_user_started";
  private static final String BY_RIGHTS = "idx_parent_tool_started, idx_tool_parent_started";

  /** How many recordings a list looks through before it uses the indexes for what the user may see. */
  private static final int NEWEST = 2_000;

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
    return ids(
        "SELECT id FROM recordings WHERE state IN ('RECORDING', 'UNREADABLE') AND deleted_at IS NULL", Tuple.tuple());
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

  /**
   * Marks it as deleted {@code now}, together with its audit entry: from then on, nobody can replay it. Returns false if
   * it's still being recorded, has expired or is deleted already.
   */
  public CompletableFuture<Boolean> markDeleted(String id, String userId, LocalDateTime now, Audit.Event event) {
    return database.transaction(
        c ->
            c.preparedQuery(
                    "UPDATE recordings SET deleted_at = ?, deleted_by = ? WHERE id = ? AND deleted_at IS NULL"
                        + " AND state <> 'RECORDING' AND expires_at > ?")
                .execute(Tuple.of(now, userId, id, now))
                .compose(
                    updated ->
                        updated.rowCount() == 0
                            ? Future.succeededFuture(false)
                            : Audit.insert(c, event).map(ignored -> true)));
  }

  /** Those marked as deleted whose files may still exist. */
  public CompletableFuture<List<String>> deletedWithFiles() {
    return ids(
        "SELECT id FROM recordings WHERE deleted_at IS NOT NULL AND file_deleted_at IS NULL LIMIT 1000", Tuple.tuple());
  }

  public CompletableFuture<Void> fileDeleted(String id) {
    return database.read(
        c ->
            c.preparedQuery("UPDATE recordings SET file_deleted_at = ? WHERE id = ? AND deleted_at IS NOT NULL")
                .execute(Tuple.of(now(), id))
                .mapEmpty());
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
        .read(c -> c.preparedQuery("SELECT " + RECORDING + " FROM recordings r JOIN terminals t ON " + AVAILABLE + " WHERE r.id = ?").execute(Tuple.of(now(), id)))
        .thenApply(
            rows -> {
              Row row = rows.size() == 0 ? null : rows.iterator().next();
              // Damaged in the database, with its terminal
              return row == null || !ToolPath.isParentId(row.getString(12))
                  ? Optional.empty()
                  : Optional.of(recording(row));
            });
  }

  private static final Pattern PLAIN = Pattern.compile("[a-z0-9:/-]+");

  /** From a place, which a recording is unless the database is damaged. */
  private static final String ANYWHERE = "(r.parent_id LIKE 'zone:%' OR r.parent_id LIKE 'system:%/%')";

  /** At most this many are counted, so that exactly 1,000 and more than 1,000 differ. */
  static final int COUNTED = 1_001;

  /** How many terminals of these users haven't ended yet, which disabling them ends. */
  static Future<Integer> running(SqlClient db, Set<String> users) {
    if (users.isEmpty()) {
      return Future.succeededFuture(0);
    }
    return db.preparedQuery(
            "SELECT COUNT(*) FROM terminals WHERE ended_at IS NULL AND user_id IN " + list(users))
        .execute()
        .map(rows -> rows.iterator().next().getInteger(0));
  }

  /**
   * Each tool and where it was launched, as in its recordings: for each, the ids of the tool and of its zone or system
   * then. Those that can't be replayed any more count too, as long as they're there.
   */
  static Future<Set<List<String>>> launchPaths(SqlClient db) {
    return db.query("SELECT DISTINCT tool_id, parent_id FROM recordings")
        .execute()
        .map(
            rows -> {
              Set<List<String>> paths = new java.util.HashSet<>();
              rows.forEach(row -> paths.add(List.of(row.getString(0), row.getString(1))));
              return paths;
            });
  }

  /**
   * What a change exposes: how many recordings of others, each once however many may see it, up to {@link #COUNTED}, and
   * who may see one of them.
   *
   * @param recordings -1 if it wasn't counted, as nothing changes
   * @param people user ids, of those who newly see at least one of them
   */
  record Exposed(int recordings, Set<String> people) {
    static final Exposed NOT_COUNTED = new Exposed(-1, Set.of());

    /** Their certificate identities, sorted: of the snapshot they'll have, or the id of anyone it doesn't have. */
    List<String> identities(Snapshot after) {
      Map<String, String> identities = new HashMap<>();
      after.users().values().forEach(user -> identities.put(user.id(), user.certIdentity()));
      return people.stream().map(id -> identities.getOrDefault(id, id)).distinct().sorted().toList();
    }
  }

  /**
   * {@link #count}, and who newly sees at least one recording of someone else. A group shares its condition, which may
   * find recordings of its own people too: up to two of their distinct owners say who of the group gains one.
   */
  static Future<Exposed> exposed(SqlClient db, List<Exposure.Group> groups) {
    if (groups.isEmpty()) {
      return Future.succeededFuture(new Exposed(0, Set.of()));
    }
    return count(db, groups.stream().map(Exposure.Group::condition).toList())
        .compose(
            counted -> {
              if (counted == 0) {
                return Future.succeededFuture(new Exposed(0, Set.of()));
              }
              List<String> owners = new ArrayList<>();
              Tuple values = Tuple.tuple();
              for (int i = 0; i < groups.size(); i++) {
                // DISTINCT with LIMIT stops at the second owner it finds
                owners.add(
                    "SELECT " + i + " AS g, o.user_id FROM (SELECT DISTINCT r.user_id FROM recordings r JOIN terminals t"
                        + " ON " + AVAILABLE + " WHERE r.state <> 'FAILED' AND r.deleted_at IS NULL AND "
                        + groups.get(i).condition() + " LIMIT 2) o");
                values.addLocalDateTime(now());
              }
              return db.preparedQuery(String.join(" UNION ALL ", owners))
                  .execute(values)
                  .map(
                      rows -> {
                        Map<Integer, Set<String>> found = new HashMap<>();
                        rows.forEach(row -> found.computeIfAbsent(row.getInteger(0), g -> new TreeSet<>())
                            .add(row.getString(1)));
                        return new Exposed(counted, exposedPeople(groups, found));
                      });
            });
  }

  /**
   * Of each group, those who see a recording of someone else: with two owners or more, everyone does, as nobody owns
   * both; with one, everyone but the owner; with none, nobody.
   *
   * @param owners by the group's index: up to two distinct owners of the recordings its condition finds
   */
  static Set<String> exposedPeople(List<Exposure.Group> groups, Map<Integer, Set<String>> owners) {
    Set<String> people = new TreeSet<>();
    for (int i = 0; i < groups.size(); i++) {
      Set<String> found = owners.getOrDefault(i, Set.of());
      for (String person : groups.get(i).people()) {
        if (found.size() > 1 || (found.size() == 1 && !found.contains(person))) {
          people.add(person);
        }
      }
    }
    return people;
  }

  /**
   * How many recordings that can still be replayed meet any of these conditions, up to {@link #COUNTED}: each once, as
   * conditions on {@code r}, such as from {@link #condition}.
   */
  static Future<Integer> count(SqlClient db, List<String> conditions) {
    if (conditions.isEmpty()) {
      return Future.succeededFuture(0);
    }
    String sql =
        "SELECT COUNT(*) FROM (SELECT r.id FROM recordings r JOIN terminals t ON " + AVAILABLE
            + " WHERE r.state <> 'FAILED' AND r.deleted_at IS NULL AND (" + String.join(" OR ", conditions) + ")"
            + " LIMIT " + COUNTED + ") counted";
    return db.preparedQuery(sql).execute(Tuple.of(now())).map(rows -> rows.iterator().next().getInteger(0));
  }

  /**
   * Recordings of these tools, from a place, in parentheses. A recording goes by the tool it's of, wherever that was
   * then. The ids are in the text, as a statement can't have more than 65,535 parameters.
   */
  static String condition(Set<String> tools) {
    return tools.isEmpty() ? "(1 = 0)" : "(r.tool_id IN " + list(tools) + " AND " + ANYWHERE + ")";
  }

  /** Ids are ASCII. The import allows only plain ones; anything else is written as a number, so it can't be SQL. */
  static String list(Set<String> ids) {
    return ids.stream()
        .map(
            id ->
                PLAIN.matcher(id).matches()
                    ? "'" + id + "'"
                    : "_ascii x'" + HexFormat.of().formatHex(id.getBytes(StandardCharsets.US_ASCII)) + "'")
        .collect(Collectors.joining(", ", "(", ")"));
  }

  /**
   * Those that {@code access} lets its user see, or {@code all}, for an admin to delete: those they only see the
   * metadata of. Only {@code userId}'s if it isn't null.
   *
   * <p>If that's many, the newest have enough for a page. If it's few, an index finds them, but is slow for many. The
   * database can't tell which it is, and with the wrong one it reads all recordings there are. So this tries the newest
   * first, and names the indexes.
   */
  public CompletableFuture<Page<RecordingRow>> recordings(
      RecordingAccess access,
      boolean all,
      @Nullable String userId,
      @Nullable String toolId,
      @Nullable LocalDateTime from,
      @Nullable LocalDateTime before,
      Page.@Nullable Cursor after,
      int limit) {
    String viewer = access.userId();
    String own = all ? ANYWHERE : condition(access.tools());
    String others = all ? ANYWHERE : access.kind().seesOthers() ? condition(access.tools()) : "(1 = 0)";
    LocalDateTime now = now();
    Tuple range = Tuple.tuple();
    String newest = "SELECT r.started_at FROM recordings r WHERE 1 = 1" + between(from, before, after, range);
    return database
        .read(c -> c.preparedQuery(newest + ORDER + " OFFSET " + NEWEST).execute(range.addInteger(1)))
        .thenCompose(
            oldest -> {
              LocalDateTime since = oldest.size() == 0 ? null : oldest.iterator().next().getLocalDateTime(0);
              Tuple values = Tuple.of(now, viewer, viewer);
              // Reads them in this order, and stops when it has enough
              String query =
                  from("idx_started") + "(r.user_id = ? AND " + own + " OR r.user_id <> ? AND " + others + ")"
                      + of(userId, toolId, values) + between(from, before, after, values);
              if (since != null) {
                query += " AND r.started_at >= ?";
                values.addLocalDateTime(since);
              }
              return recordings(query + ORDER, values.addInteger(limit + 1))
                  .thenCompose(
                      rows -> {
                        if (rows.size() > limit || since == null) {
                          return CompletableFuture.completedFuture(rows);
                        }
                        Tuple both = Tuple.of(now, viewer);
                        // The user may own much and see little of it, or the other way round. That the database can tell
                        String mine =
                            from(BY_USER + ", " + BY_RIGHTS) + "r.user_id = ? AND " + own + of(userId, toolId, both)
                                + between(from, before, after, both) + ORDER;
                        both.addInteger(limit + 1).addLocalDateTime(now).addString(viewer);
                        String theirs =
                            from(userId == null ? BY_RIGHTS : BY_USER + ", " + BY_RIGHTS) + "r.user_id <> ? AND " + others
                                + of(userId, toolId, both) + between(from, before, after, both) + ORDER;
                        return recordings(
                            "(" + mine + ") UNION ALL (" + theirs + ") ORDER BY started_at DESC, id DESC LIMIT ?",
                            both.addInteger(limit + 1).addInteger(limit + 1));
                      });
            })
        .thenApply(rows -> Page.of(rows, limit, r -> new Page.Cursor(r.startedAt(), r.id())));
  }

  /** Reads recordings through one of these indexes only. */
  private static String from(String indexes) {
    return "SELECT STRAIGHT_JOIN " + RECORDING + " FROM recordings r FORCE INDEX (" + indexes + ") JOIN terminals t ON "
        + AVAILABLE + " WHERE ";
  }

  /**
   * What the list is narrowed to. It never decides about rights: the database can find ids equal that Java doesn't, such
   * as those with a space at the end.
   */
  private static String of(@Nullable String userId, @Nullable String toolId, Tuple values) {
    String sql = "";
    if (userId != null) {
      sql += " AND r.user_id = ?";
      values.addString(userId);
    }
    if (toolId != null) {
      sql += " AND r.tool_id = ?";
      values.addString(toolId);
    }
    return sql;
  }

  private static String between(
      @Nullable LocalDateTime from, @Nullable LocalDateTime before, Page.@Nullable Cursor after, Tuple values) {
    StringBuilder sql = new StringBuilder();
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
    return sql.toString();
  }

  private CompletableFuture<List<RecordingRow>> recordings(String query, Tuple values) {
    return database
        .read(c -> c.preparedQuery(query).execute(values))
        .thenApply(
            rows -> {
              List<RecordingRow> found = new ArrayList<>();
              rows.forEach(row -> found.add(recording(row)));
              return found;
            });
  }

  /** From the parent's id and the two names, which start at {@code column}. */
  private static ToolPath path(Row row, int column) {
    return ToolPath.of(row.getString(column), row.getString(column + 1), row.getString(column + 2));
  }

  private static RecordingRow recording(Row row) {
    String problem = row.getString(11);
    LocalDateTime deletedAt = row.getLocalDateTime(17);
    return new RecordingRow(
        row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5),
        RecordingState.fromValue(row.getString(10)), problem == null ? null : RecordingProblem.fromValue(problem),
        row.getLong(6), row.getLong(7), row.getLocalDateTime(8), row.getLocalDateTime(9),
        path(row, 12), row.getString(16), row.getBoolean(15),
        deletedAt == null ? null : new Deletion(deletedAt, row.getString(18), row.getValue(19) != null));
  }
}
