package com.terminalia.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.db.TerminalStore.NewTerminal;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RunningTerminalTest {
  /** Never ends, and counts how often it's killed. */
  private static final class Stubborn implements TerminalProcess {
    final AtomicInteger kills = new AtomicInteger();

    @Override
    public InputStream output() {
      return InputStream.nullInputStream();
    }

    @Override
    public OutputStream input() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public void resize(int cols, int rows) {}

    @Override
    public int waitFor() throws InterruptedException {
      new CountDownLatch(1).await();
      return 0;
    }

    @Override
    public void hangUp() {}

    @Override
    public void kill() {
      kills.incrementAndGet();
    }
  }

  /** Shutting down, a start that finishes meanwhile and the regular check may all find that it has to be killed. */
  @Test
  void killsOnlyOnce() throws Exception {
    Instant now = Instant.now();
    NewTerminal info = new NewTerminal("id-1", "user", "tool", "tool", 1, "LOCAL", null, "tool", now, null, now);
    var limits =
        new TerminaliaProperties.Terminals(
            5, 100, Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1), Duration.ZERO);
    for (boolean tickFirst : new boolean[] {false, true}) {
      Stubborn process = new Stubborn();
      RunningTerminal terminal =
          new RunningTerminal(info, process, new Masker(List.of()), Tool.Recording.OFF, null, ended -> {});
      terminal.terminate(TerminationReason.GATEWAY_RESTART);
      Thread.sleep(1);
      if (tickFirst) {
        terminal.tick(limits);
      }
      terminal.kill();
      terminal.kill();
      terminal.tick(limits);
      assertEquals(1, process.kills.get());
    }
  }
}
