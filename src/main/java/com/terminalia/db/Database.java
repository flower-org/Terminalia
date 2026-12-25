package com.terminalia.db;

import com.flower.mysql.transactions.GuardedTransactions;
import com.flower.mysql.transactions.HiddenRollbackException;
import com.terminalia.TerminaliaProperties;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxException;
import io.vertx.core.VertxOptions;
import io.vertx.mysqlclient.MySQLBuilder;
import io.vertx.mysqlclient.MySQLConnectOptions;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnectOptions;
import io.vertx.sqlclient.SqlConnection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The connection pool. Results complete on the given executor, never on a Vert.x event loop, so code that follows
 * them may block. Conflicts and lost connections are retried: function bodies only touch the database, so running
 * them again is safe.
 *
 * <p>No operation waits forever for a silent database: a connection without any traffic for the response timeout is
 * closed, which fails what waits for it, and no retry begins once that long has passed. One that keeps exchanging data
 * may take longer.
 */
public final class Database implements AutoCloseable {
  /** Deadlock, lock wait timeout, and a Galera member that can't serve queries now. */
  private static final Set<Integer> RETRIED_ERRORS = Set.of(1213, 1205, 1047);

  private static final int RETRIES = 4;

  private final TerminaliaProperties.Database config;
  private final Vertx vertx;
  private final Pool pool;
  private final Executor executor;

  public Database(TerminaliaProperties.Database config, Executor executor) {
    this.config = config;
    this.executor = executor;
    vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(2));
    pool = pool(config.responseTimeout());
  }

  /** {@code responseTimeout} can be zero, for none. */
  private Pool pool(Duration responseTimeout) {
    List<SqlConnectOptions> servers = new ArrayList<>();
    for (String host : config.hosts()) {
      int colon = host.lastIndexOf(':');
      servers.add(
          new MySQLConnectOptions()
              .setHost(colon < 0 ? host : host.substring(0, colon))
              .setPort(colon < 0 ? 3306 : Integer.parseInt(host.substring(colon + 1)))
              .setDatabase(config.name())
              .setUser(config.user())
              .setPassword(config.password())
              .setCharset("utf8mb4")
              .setConnectTimeout(5_000)
              // Also closes those that are only unused for so long: the pool replaces them
              .setIdleTimeout((int) responseTimeout.toMillis())
              .setIdleTimeoutUnit(TimeUnit.MILLISECONDS));
    }
    return MySQLBuilder.pool()
        .using(vertx)
        .with(new PoolOptions().setMaxSize(config.poolSize()).setConnectionTimeout(10))
        .connectingTo(servers)
        .withConnectHandler(
            conn ->
                conn.query(config.galera() ? "SET SESSION wsrep_sync_wait = 1" : "SELECT 1")
                    .execute()
                    .onComplete(ignored -> conn.close()))
        .build();
  }

  public <T> CompletableFuture<T> read(Function<SqlClient, Future<T>> body) {
    return completing(retried(() -> body.apply(pool)));
  }

  /**
   * Runs {@code body} in a guarded transaction. Fails with CommitOutcomeUnknownException if the commit wasn't
   * acknowledged; after any other failure nothing was committed.
   */
  public <T> CompletableFuture<T> transaction(Function<SqlConnection, Future<T>> body) {
    return completing(retried(() -> GuardedTransactions.run(pool, body)));
  }

  private <T> CompletableFuture<T> completing(Future<T> future) {
    CompletableFuture<T> result = new CompletableFuture<>();
    future.onComplete(
        done ->
            executor.execute(
                () -> {
                  if (done.succeeded()) {
                    result.complete(done.result());
                  } else {
                    result.completeExceptionally(done.cause());
                  }
                }));
    return result;
  }

  private <T> Future<T> retried(Supplier<Future<T>> operation) {
    return retried(operation, RETRIES, System.nanoTime() + config.responseTimeout().toNanos());
  }

  private <T> Future<T> retried(Supplier<Future<T>> operation, int retries, long deadline) {
    return operation
        .get()
        .recover(
            error -> {
              if (retries == 0 || !isRetried(error) || System.nanoTime() - deadline > 0) {
                return Future.failedFuture(error);
              }
              Promise<Void> delay = Promise.promise();
              long millis = (50L << (RETRIES - retries)) + ThreadLocalRandom.current().nextInt(50);
              vertx.setTimer(millis, ignored -> delay.complete());
              return delay.future().compose(ignored -> retried(operation, retries - 1, deadline));
            });
  }

  private static boolean isRetried(Throwable error) {
    return error instanceof HiddenRollbackException
        || (error instanceof MySQLException mysql && RETRIED_ERRORS.contains(mysql.getErrorCode()))
        || error instanceof IOException
        || error instanceof VertxException;
  }

  /** Creates the tables that don't exist, and upgrades those of earlier versions. */
  public CompletableFuture<Void> createSchema() {
    String schema;
    try (InputStream in = Database.class.getResourceAsStream("terminalia-schema.sql")) {
      if (in == null) {
        throw new IllegalStateException("No terminalia-schema.sql");
      }
      schema = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      return CompletableFuture.failedFuture(e);
    }
    // Changing a large table may take long, without a word
    Pool patient = pool(Duration.ZERO);
    Future<Void> created = Future.succeededFuture();
    for (String statement : schema.replaceAll("(?m)^\\s*--.*$", "").split(";", -1)) {
      if (!statement.isBlank()) {
        created = created.compose(ignored -> patient.query(statement).execute().mapEmpty());
      }
    }
    return completing(
        created
            .compose(ignored -> addRecordingStates(patient))
            .compose(ignored -> addDownloadPermission(patient))
            .eventually(() -> patient.close()));
  }

  /**
   * Upgrades a recordings table without states. MySQL has no ADD COLUMN IF NOT EXISTS. The state is made NOT NULL last,
   * so an interrupted upgrade is noticed and continued.
   */
  private static Future<Void> addRecordingStates(Pool pool) {
    return pool.query(
            "SELECT is_nullable FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'recordings' AND column_name = 'state'")
        .execute()
        .compose(
            rows -> {
              Future<Void> added = Future.succeededFuture();
              if (rows.size() == 0) {
                added =
                    statement(
                        pool,
                        "ALTER TABLE recordings ADD COLUMN state VARCHAR(16) NULL AFTER input_recorded,"
                            + " ADD COLUMN problem VARCHAR(32) NULL AFTER state");
              } else if (rows.iterator().next().getString(0).equals("NO")) {
                return added;
              }
              // A size of 0 was given to those a crash interrupted: the gateway will look at their files again
              return added
                  .compose(
                      ignored ->
                          statement(
                              pool,
                              "UPDATE recordings r JOIN terminals t ON t.id = r.terminal_id SET"
                                  + " r.problem = IF(r.size_bytes > 0 AND t.termination_reason = 'RECORDING_FAILED',"
                                  + " 'WRITE_FAILED', NULL),"
                                  + " r.state = CASE WHEN COALESCE(r.size_bytes, 0) = 0 THEN 'RECORDING'"
                                  + " WHEN t.termination_reason = 'RECORDING_FAILED' THEN 'INCOMPLETE'"
                                  + " ELSE 'COMPLETE' END WHERE r.state IS NULL"))
                  .compose(
                      ignored ->
                          statement(
                              pool,
                              "UPDATE recordings SET size_bytes = NULL, duration_millis = NULL"
                                  + " WHERE state = 'RECORDING'"))
                  .compose(ignored -> statement(pool, "ALTER TABLE recordings MODIFY state VARCHAR(16) NOT NULL"));
            });
  }

  /** Upgrades a roles table without it. Nobody has it until the next import. */
  private static Future<Void> addDownloadPermission(Pool pool) {
    return pool.query(
            "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'roles' AND column_name = 'download_recordings'")
        .execute()
        .compose(
            rows ->
                rows.size() > 0
                    ? Future.succeededFuture()
                    : statement(
                        pool,
                        "ALTER TABLE roles ADD COLUMN download_recordings BOOLEAN NOT NULL DEFAULT FALSE"
                            + " AFTER view_recordings"));
  }

  private static Future<Void> statement(Pool pool, String sql) {
    return pool.query(sql).execute().mapEmpty();
  }

  public static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
  }

  public static OffsetDateTime utc(LocalDateTime time) {
    return time.atOffset(ZoneOffset.UTC);
  }

  @Override
  public void close() {
    pool.close();
    vertx.close();
  }
}
