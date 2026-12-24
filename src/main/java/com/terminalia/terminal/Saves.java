package com.terminalia.terminal;

import com.terminalia.db.TerminalStore.TerminalEnd;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * What became of terminals and recordings, on its way to the database. A write that fails is kept, and tried again
 * until it succeeds, so every write must be safe to repeat, also much later, and in any order.
 *
 * <p>A write that takes long only holds up itself and its place among the {@link #MAX_RETRYING}. It isn't given up here,
 * as it would go on in the background: that it ends is up to {@link com.terminalia.db.Database}.
 *
 * <p>There's no limit on how many are kept. While the database is away nothing can be launched, so there won't be more;
 * but there will if it only refuses these writes.
 */
final class Saves {
  private static final Logger LOGGER = LogManager.getLogger(Saves.class);

  /** So that a database that has just come back isn't flooded. */
  static final int MAX_RETRYING = 4;

  private static final int MAX_DELAY_SECONDS = 30;
  private static final int REPORT_SECONDS = 30;

  interface Write {
    CompletableFuture<Void> run();
  }

  private static final class Save {
    final String what;
    final Write write;
    final long sinceNanos = System.nanoTime();
    // Guarded by Saves.this
    boolean running = true;
    int failures;
    long retryNanos;

    Save(String what, Write write) {
      this.what = what;
      this.write = write;
    }
  }

  private final Function<TerminalEnd, CompletableFuture<Void>> endWriter;
  private final Queue<Save> pending = new ConcurrentLinkedQueue<>();
  /** By terminal: the ends among them, which the database's rows don't show yet. */
  private final Map<String, TerminalEnd> ends = new ConcurrentHashMap<>();

  // Guarded by this
  private int retrying;
  private long reportedNanos = System.nanoTime();
  private String lastError = "";

  Saves(Function<TerminalEnd, CompletableFuture<Void>> endWriter) {
    this.endWriter = endWriter;
  }

  /** Completes after the first attempt, whether or not it succeeded. */
  CompletableFuture<Void> save(String what, Write write) {
    Save save = new Save(what, write);
    pending.add(save);
    return attempt(save, false);
  }

  /** Like {@link #save}; {@link #end} returns it until it's in the database. */
  CompletableFuture<Void> saveEnd(TerminalEnd end) {
    ends.put(end.id(), end);
    return save(
        "the end of terminal " + end.id(), () -> endWriter.apply(end).thenRun(() -> ends.remove(end.id())));
  }

  @Nullable TerminalEnd end(String terminalId) {
    return ends.get(terminalId);
  }

  boolean hasEnds() {
    return !ends.isEmpty();
  }

  /** How many wait to be tried again, or are just being. */
  synchronized int failed() {
    return (int) pending.stream().filter(s -> s.failures > 0).count();
  }

  /** Never fails. */
  private CompletableFuture<Void> attempt(Save save, boolean retry) {
    // Run inside the chain, so an exception it throws counts like one its future fails with
    return CompletableFuture.<@Nullable Void>completedFuture(null)
        .thenCompose(ignored -> save.write.run())
        .handle(
            (ignored, error) -> {
              attempted(save, retry, error);
              return null;
            });
  }

  private void attempted(Save save, boolean retry, @Nullable Throwable error) {
    int failures;
    synchronized (this) {
      save.running = false;
      if (retry) {
        retrying--;
      }
      if (error == null) {
        pending.remove(save);
      } else {
        int delay = Math.min(1 << Math.min(save.failures, 10), MAX_DELAY_SECONDS);
        save.failures++;
        save.retryNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
        lastError = String.valueOf(error);
      }
      failures = save.failures;
    }
    if (error == null) {
      if (retry) {
        LOGGER.info("Saved {} after {} failures", save.what, failures);
      }
    } else if (retry) {
      LOGGER.debug("Still couldn't save {}", save.what, error);
    } else {
      LOGGER.error("Couldn't save {}. It's tried again until that works", save.what, error);
    }
  }

  /** Called every second or so: tries those again whose time has come. */
  void tick() {
    retry(false);
    report();
  }

  private void retry(boolean now) {
    List<Save> next;
    synchronized (this) {
      long time = System.nanoTime();
      next =
          pending.stream()
              .filter(s -> !s.running && (now || time - s.retryNanos >= 0))
              // Those that always fail mustn't keep the others from their turn
              .sorted(Comparator.comparingInt(s -> s.failures))
              .limit(MAX_RETRYING - retrying)
              .toList();
      next.forEach(s -> s.running = true);
      retrying += next.size();
    }
    for (Save save : next) {
      var unused =
          attempt(save, true)
              .thenRun(
                  () -> {
                    // It works again, so the others needn't wait for their time
                    if (!pending.contains(save)) {
                      retry(true);
                    }
                  });
    }
  }

  private void report() {
    long count;
    long seconds;
    int failures;
    String error;
    synchronized (this) {
      long time = System.nanoTime();
      List<Save> failed = pending.stream().filter(s -> s.failures > 0).toList();
      if (failed.isEmpty() || time - reportedNanos < TimeUnit.SECONDS.toNanos(REPORT_SECONDS)) {
        return;
      }
      reportedNanos = time;
      count = failed.size();
      seconds = failed.stream().mapToLong(s -> TimeUnit.NANOSECONDS.toSeconds(time - s.sinceNanos)).max().orElse(0);
      failures = failed.stream().mapToInt(s -> s.failures).max().orElse(0);
      error = lastError;
    }
    LOGGER.warn(
        "Changes not saved yet: {}, the oldest for {} s, with up to {} failures each. Last error: {}",
        count, seconds, failures, error);
  }

  /** The gateway stops: waits for the last ones, and doesn't wait to retry. */
  void finish(int seconds) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (!pending.isEmpty() && System.nanoTime() < deadline) {
      retry(true);
      Thread.sleep(50);
    }
    for (Save save : pending) {
      LOGGER.error("Stopping without having saved {}. The next start cleans up what it can", save.what);
    }
  }
}
