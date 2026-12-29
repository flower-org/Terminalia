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
import java.util.HashSet;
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

  /** Of the tables. Increased with every change to terminalia-schema.sql, which has it as well. */
  static final int SCHEMA_VERSION = 9;

  /** Written by the upgrade from version 8 while it runs: everything else refuses it. */
  static final int UPGRADING = -SCHEMA_VERSION;

  private static final String TABLES =
      "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()";

  private final TerminaliaProperties.Database config;
  private final Vertx vertx;
  private final Pool pool;
  private final Executor executor;

  public Database(TerminaliaProperties.Database config, Executor executor) {
    this.config = config;
    this.executor = executor;
    vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(2));
    pool = createPool();
  }

  private Pool createPool() {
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
              .setIdleTimeout((int) config.responseTimeout().toMillis())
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
   * Runs {@code body} once, also if the connection is lost: for a schema change, which the upgrade checks again before
   * it runs it a second time.
   */
  public <T> CompletableFuture<T> unretried(Function<SqlClient, Future<T>> body) {
    return completing(body.apply(pool));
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

  /** What {@link #inspect} finds: no tables at all, or this version's. */
  public enum Schema {
    EMPTY,
    READY
  }

  /**
   * Whether the database has no tables, or says it has those of this version in {@code schema_version}. Fails if it has
   * tables but not that one, or an older or newer version. Writes nothing. It doesn't find tables that are missing, or
   * that this account can't see: what reads or writes them fails then, as an import does, which then changes nothing.
   */
  public CompletableFuture<Schema> inspect() {
    return completing(schema());
  }

  private Future<Schema> schema() {
    return retried(() -> pool.query(TABLES).execute())
        .compose(
            rows -> {
              Set<String> tables = new HashSet<>();
              rows.forEach(row -> tables.add(row.getString(0)));
              if (tables.isEmpty()) {
                return Future.succeededFuture(Schema.EMPTY);
              }
              if (!tables.contains("schema_version")) {
                return refused("has tables, but not a version of Terminalia's. Use an empty one");
              }
              return checkVersion().map(Schema.READY);
            });
  }

  /** Fails unless {@code schema_version} has this version now: for what began before an upgrade could have. */
  public CompletableFuture<Void> recheck() {
    return completing(checkVersion());
  }

  /**
   * Checks that the database has the tables of this version, and otherwise fails before anything is changed. Creates
   * them if it's empty and {@code create} is set.
   */
  public CompletableFuture<Void> prepare(boolean create) {
    Future<Void> prepared =
        schema()
            .compose(
                schema -> {
                  if (schema == Schema.READY) {
                    return Future.succeededFuture();
                  }
                  return create
                      ? createSchema()
                      : refused("is empty. Set terminalia.database.create-schema to create the tables");
                });
    return completing(prepared);
  }

  private Future<Void> checkVersion() {
    return retried(() -> pool.query("SELECT version FROM schema_version").execute())
        .compose(
            rows -> {
              if (rows.size() != 1) {
                return refused(
                    "isn't set up completely. If nothing else is doing that at the moment, empty it and start again");
              }
              int version = rows.iterator().next().getInteger(0);
              if (version == SCHEMA_VERSION) {
                return Future.succeededFuture();
              }
              if (version == UPGRADING) {
                return refused(
                    "is being upgraded to version " + SCHEMA_VERSION + " of the tables, or the upgrade was interrupted."
                        + " Run the upgrade command to finish it");
              }
              return refused(
                  "has version " + version + " of the tables, but this needs version " + SCHEMA_VERSION
                      + (version == SCHEMA_VERSION - 1 ? ". Run the upgrade command first: see README" : ""));
            });
  }

  private <T> Future<T> refused(String why) {
    return Future.failedFuture(new IllegalStateException("The database " + config.name() + " " + why));
  }

  /** Of two that do this at once, one fails with the first statement. */
  private Future<Void> createSchema() {
    String schema;
    try (InputStream in = Database.class.getResourceAsStream("terminalia-schema.sql")) {
      if (in == null) {
        throw new IllegalStateException("No terminalia-schema.sql");
      }
      schema = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      return Future.failedFuture(e);
    }
    Future<Void> created = Future.succeededFuture();
    for (String statement : schema.replaceAll("(?m)^\\s*--.*$", "").split(";", -1)) {
      if (!statement.isBlank()) {
        created = created.compose(ignored -> pool.query(statement).execute().mapEmpty());
      }
    }
    return created;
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
