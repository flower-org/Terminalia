package com.terminalia.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class SavesTest {
  private final Saves saves = new Saves(end -> CompletableFuture.completedFuture(null));

  /** Fails its first attempt; what the others do is up to {@code later}. Counts them. */
  private static final class Write implements Saves.Write {
    final AtomicInteger attempts = new AtomicInteger();
    private final Saves.Write later;

    Write(Saves.Write later) {
      this.later = later;
    }

    @Override
    public CompletableFuture<Void> run() {
      return attempts.incrementAndGet() == 1
          ? CompletableFuture.failedFuture(new IllegalStateException("first"))
          : later.run();
    }
  }

  private static CompletableFuture<Void> succeed() {
    return CompletableFuture.completedFuture(null);
  }

  private static CompletableFuture<Void> fail() {
    return CompletableFuture.failedFuture(new IllegalStateException("again"));
  }

  private static CompletableFuture<Void> throwIt() {
    throw new IllegalStateException("thrown");
  }

  private Write failed(Saves.Write later) throws Exception {
    Write write = new Write(later);
    saves.save("it", write).get(5, TimeUnit.SECONDS);
    return write;
  }

  private void tickUntilLeft(int left) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (saves.failed() > left) {
      assertTrue(System.nanoTime() < deadline, "Still " + saves.failed());
      saves.tick();
      Thread.sleep(20);
    }
  }

  @Test
  void triesAgainIfTheFirstAttemptThrows() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    saves
        .save("it", () -> attempts.incrementAndGet() == 1 ? throwIt() : succeed())
        .get(5, TimeUnit.SECONDS);
    assertEquals(1, saves.failed());
    tickUntilLeft(0);
    assertEquals(2, attempts.get());
  }

  @Test
  void goesOnIfARetryThrows() throws Exception {
    AtomicInteger thrown = new AtomicInteger();
    Write throwing = failed(() -> thrown.incrementAndGet() == 1 ? throwIt() : succeed());
    Write healthy = failed(SavesTest::succeed);
    tickUntilLeft(0);
    assertEquals(3, throwing.attempts.get());
    assertEquals(2, healthy.attempts.get());
  }

  @Test
  void aStalledRetryHoldsUpNoOthers() throws Exception {
    CompletableFuture<Void> answer = new CompletableFuture<>();
    Write stalled = failed(() -> answer);
    List<Write> healthy = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      healthy.add(failed(SavesTest::succeed));
    }
    tickUntilLeft(1);
    healthy.forEach(w -> assertEquals(2, w.attempts.get()));
    // Not sent again while it's not known what became of it
    Thread.sleep(1500);
    saves.tick();
    assertEquals(2, stalled.attempts.get());
    answer.complete(null);
    tickUntilLeft(0);
  }

  @Test
  void thoseThatAlwaysFailLetOthersHaveTheirTurn() throws Exception {
    for (int i = 0; i < 2 * Saves.MAX_RETRYING; i++) {
      failed(i % 2 == 0 ? SavesTest::fail : SavesTest::throwIt);
    }
    failed(SavesTest::succeed);
    tickUntilLeft(2 * Saves.MAX_RETRYING);
  }

  @Test
  void triesOnlyAFewAtOnce() throws Exception {
    List<CompletableFuture<Void>> answers = new ArrayList<>();
    for (int i = 0; i < 3 * Saves.MAX_RETRYING; i++) {
      failed(
          () -> {
            CompletableFuture<Void> answer = new CompletableFuture<>();
            answers.add(answer);
            return answer;
          });
    }
    Thread.sleep(1100);
    saves.tick();
    saves.tick();
    assertEquals(Saves.MAX_RETRYING, answers.size());
    // One that's done makes room for one
    answers.get(0).complete(null);
    assertEquals(Saves.MAX_RETRYING + 1, answers.size());
  }
}
