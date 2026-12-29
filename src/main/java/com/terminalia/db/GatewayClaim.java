package com.terminalia.db;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * Makes sure that only one gateway uses the database: each ends all terminals there that it doesn't have itself, so
 * two would end each other's. The gateway keeps renewing its claim. If it can't, it has to stop before the claim
 * expires, by its own clock: without the database, it can't find out that another one has taken over.
 *
 * <p>The upgrade takes the same lease while it runs. Gateways of version 8 look for it in gateway_claims, which the
 * upgrade renames, so they fail to start.
 */
public final class GatewayClaim implements AutoCloseable {
  private static final Logger LOGGER = LogManager.getLogger(GatewayClaim.class);
  private static final int CLOSE_SECONDS = 5;

  private static final String FIND =
      "SELECT instance, host, CAST(renewed_at AS CHAR), renewed_at < UTC_TIMESTAMP(3) - INTERVAL ? SECOND"
          + " FROM gateway_leases WHERE name = ? FOR UPDATE";
  private static final String ADD =
      "INSERT INTO gateway_leases (instance, host, renewed_at, name) VALUES (?, ?, UTC_TIMESTAMP(3), ?)";
  private static final String TAKE_OVER =
      "UPDATE gateway_leases SET instance = ?, host = ?, renewed_at = UTC_TIMESTAMP(3) WHERE name = ?";
  private static final String RENEW =
      "UPDATE gateway_leases SET renewed_at = UTC_TIMESTAMP(3) WHERE name = ? AND instance = ?";
  private static final String GIVE_BACK = "DELETE FROM gateway_leases WHERE name = ? AND instance = ?";

  /**
   * How long everything may take.
   *
   * @param renewal how often the claim is renewed, and the deadline checked
   * @param deadline how long after the last renewal the gateway gives up
   * @param expiry how long after it another one can take over. The time between the two is for ending the terminals
   */
  public record Times(Duration renewal, Duration deadline, Duration expiry) {
    public static final Times DEFAULT =
        new Times(Duration.ofSeconds(5), Duration.ofSeconds(60), Duration.ofSeconds(90));
  }

  /** Another's claim. By the database's clock, as the gateways' may differ. */
  private record Other(String host, String renewedAt) {}

  private final Database database;
  private final String name;
  private final Times times;
  private final Runnable onLost;
  /** False for the upgrade, which holds it while the tables aren't of this version yet. */
  private final boolean checksVersion;
  private final String instance = UUID.randomUUID().toString();
  /** As the table has it: of the upgrade, with {@link #UPGRADE} first. */
  private final String host;

  /**
   * Begins the host of the upgrade's lease, telling it from a gateway's claim. Gateways write what {@link
   * InetAddress#getHostName} gives, a name or an address, which never has a bracket or a space: nor did those of
   * version 8.
   */
  static final String UPGRADE = "[upgrade] ";

  /** Two threads, so that a renewal that gets stuck, even in logging, doesn't hold up the check of the deadline. */
  private final ScheduledExecutorService timer =
      Executors.newScheduledThreadPool(
          2,
          task -> {
            Thread thread = new Thread(task, "gateway-claim");
            thread.setDaemon(true);
            return thread;
          });

  /** When the last successful renewal began, so never later than what the database has. */
  private volatile long renewedAt;
  private volatile boolean renewing;
  private final AtomicBoolean ended = new AtomicBoolean();

  /**
   * @param name whoever claims the same one excludes each other
   * @param onLost runs once, if the claim couldn't be renewed until the deadline, or another gateway has it. It must
   *     not block, and everything has to have stopped when the claim expires
   */
  public GatewayClaim(Database database, String name, Times times, Runnable onLost) {
    this(database, name, times, onLost, true);
  }

  GatewayClaim(Database database, String name, Times times, Runnable onLost, boolean checksVersion) {
    this.database = database;
    this.name = name;
    this.times = times;
    this.onLost = onLost;
    this.checksVersion = checksVersion;
    this.host = checksVersion ? host() : UPGRADE + host();
  }

  /** Of this one, as the table has it. */
  String instance() {
    return instance;
  }

  /**
   * Stops renewing it, and gives it back with what else {@code db} commits: for the upgrade, whose last transaction
   * gives it back. If that isn't committed, it expires.
   */
  Future<Void> giveBack(SqlConnection db) {
    ended.set(true);
    timer.shutdown();
    return db.preparedQuery(GIVE_BACK).execute(Tuple.of(name, instance)).mapEmpty();
  }

  /** Returns once this gateway has the claim. Fails if another one is running, which it shows by renewing its own. */
  public void take() throws InterruptedException {
    Other first = tryToTake();
    if (first != null) {
      LOGGER.info(
          "Waiting up to {} s: a gateway on {} is running, or has crashed", times.expiry().toSeconds(), first.host());
      Other now = first;
      while (now != null) {
        if (!now.equals(first)) {
          throw new IllegalStateException(
              "Another gateway is using this database, on " + now.host()
                  + ". Stop it first, or give this one a database of its own");
        }
        Thread.sleep(1000);
        now = tryToTake();
      }
    }
    // An upgrade holds the lease while it runs. One that began after this gateway checked the version at its start may
    // have finished, or stopped half way, before the lease was free: only this version's tables are used
    try {
      if (checksVersion) {
        database.recheck().join();
      }
    } catch (CompletionException e) {
      close();
      throw e.getCause() instanceof RuntimeException cause ? cause : e;
    }
    long millis = times.renewal().toMillis();
    var unused = timer.scheduleWithFixedDelay(this::checkDeadline, millis, millis, TimeUnit.MILLISECONDS);
    unused = timer.scheduleWithFixedDelay(this::renew, millis, millis, TimeUnit.MILLISECONDS);
  }

  /** Null if this gateway has it now. */
  private @Nullable Other tryToTake() {
    long began = System.nanoTime();
    Other other = database.transaction(this::tryToTake).join();
    renewedAt = began;
    return other;
  }

  private Future<@Nullable Other> tryToTake(SqlConnection connection) {
    return connection
        .preparedQuery(FIND)
        .execute(Tuple.of(times.expiry().toSeconds(), name))
        .compose(
            rows -> {
              Row row = rows.size() == 0 ? null : rows.iterator().next();
              // Its own if it wasn't known whether taking it had been committed
              if (row != null && !row.getString(0).equals(instance) && !row.getBoolean(3)) {
                return Future.succeededFuture(new Other(row.getString(1), row.getString(2)));
              }
              return connection
                  .preparedQuery(row == null ? ADD : TAKE_OVER)
                  .execute(Tuple.of(instance, host, name))
                  .map(ignored -> null);
            });
  }

  private static String host() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "an unknown host";
    }
  }

  /** Waits for nothing, neither the database nor the log. */
  private void checkDeadline() {
    if (System.nanoTime() - renewedAt > times.deadline().toNanos()) {
      lose("The claim to the database couldn't be renewed for " + times.deadline().toSeconds() + " s");
    }
  }

  private void renew() {
    if (renewing) {
      return;
    }
    renewing = true;
    long began = System.nanoTime();
    CompletableFuture<RowSet<Row>> renewal;
    try {
      renewal = database.read(c -> c.preparedQuery(RENEW).execute(Tuple.of(name, instance)));
    } catch (RuntimeException e) {
      // Thrown on, it would end the renewals
      renewal = CompletableFuture.failedFuture(e);
    }
    var unused =
        renewal.whenComplete(
            (rows, error) -> {
              if (error != null) {
                LOGGER.warn("Couldn't renew the claim to the database", error);
              } else if (rows.rowCount() == 0) {
                lose("Another gateway has taken over this database");
              } else {
                renewedAt = began;
              }
              renewing = false;
            });
  }

  private void lose(String reason) {
    if (ended.compareAndSet(false, true)) {
      timer.shutdown();
      onLost.run();
      // Only now, as it may block
      LOGGER.fatal("{}. Shutting down, as another gateway may end this one's terminals", reason);
    }
  }

  /** Gives it back, so that the next gateway needn't wait. */
  @Override
  public void close() {
    // A renewal that's still under way finds nothing to renew after this, which is fine
    ended.set(true);
    timer.shutdown();
    try {
      database
          .read(c -> c.preparedQuery(GIVE_BACK).execute(Tuple.of(name, instance)))
          .orTimeout(CLOSE_SECONDS, TimeUnit.SECONDS)
          .join();
    } catch (CompletionException e) {
      LOGGER.warn("Couldn't give the claim to the database back. The next gateway has to wait for it", e.getCause());
    }
  }
}
