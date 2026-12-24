package com.terminalia.terminal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class InputQueueTest {
  private final InputQueue queue = new InputQueue();

  @Test
  void limitsBytesNotMessages() throws Exception {
    // Far more messages than bytes would fit if each cost an object
    for (int i = 0; i < InputQueue.MAX_BYTES; i++) {
      assertTrue(queue.offer(new byte[] {(byte) i}));
    }
    assertFalse(queue.offer(new byte[1]));
    byte[] taken = new byte[1000];
    assertEquals(1000, queue.take(taken));
    assertEquals((byte) 999, taken[999]);
    // All or nothing
    assertFalse(queue.offer(new byte[1001]));
    assertTrue(queue.offer(new byte[1000]));
    assertFalse(queue.offer(new byte[1]));
  }

  @Test
  void keepsTheOrderWhileItGrowsShrinksAndWrapsAround() throws Exception {
    Random random = new Random(7);
    ByteArrayOutputStream in = new ByteArrayOutputStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < 20_000; i++) {
      byte[] data = new byte[random.nextInt(i % 1000 == 0 ? 60_000 : 300)];
      random.nextBytes(data);
      if (queue.offer(data)) {
        in.writeBytes(data);
      }
      // Sometimes until it's empty
      boolean all = i % 500 == 0;
      while (out.size() < in.size() && (all || random.nextInt(3) > 0)) {
        byte[] target = new byte[1 + random.nextInt(400)];
        out.write(target, 0, queue.take(target));
        if (!all) {
          break;
        }
      }
    }
    while (out.size() < in.size()) {
      byte[] target = new byte[4096];
      out.write(target, 0, queue.take(target));
    }
    assertArrayEquals(in.toByteArray(), out.toByteArray());
  }

  @Test
  void closingEndsWaitingAndDropsTheRest() throws Exception {
    var waiting =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return queue.take(new byte[10]);
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
            });
    Thread.sleep(100);
    assertFalse(waiting.isDone());
    queue.close();
    assertEquals(-1, waiting.get(5, TimeUnit.SECONDS));
    assertTrue(queue.offer(new byte[InputQueue.MAX_BYTES + 1]));
    assertEquals(-1, queue.take(new byte[10]));
  }
}
