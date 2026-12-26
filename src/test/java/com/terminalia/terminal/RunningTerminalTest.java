package com.terminalia.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.db.TerminalStore.NewTerminal;
import com.terminalia.recording.Recorder;
import com.terminalia.recording.Recordings;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolPath;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(30)
class RunningTerminalTest {
  private static final Duration LONG = Duration.ofHours(1);

  /** Ends by being killed {@code needed} times, or by {@link #exit}; what it leaves behind only by the former. */
  private static final class Stubborn implements TerminalProcess {
    final AtomicInteger kills = new AtomicInteger();
    private final int needed;
    private final CountDownLatch ended = new CountDownLatch(1);
    volatile int remaining = 1;
    volatile InputStream output = InputStream.nullInputStream();
    volatile OutputStream input = OutputStream.nullOutputStream();
    volatile boolean closed;

    Stubborn(int needed) {
      this.needed = needed;
    }

    void exit() {
      ended.countDown();
    }

    @Override
    public InputStream output() {
      return output;
    }

    @Override
    public OutputStream input() {
      return input;
    }

    @Override
    public void resize(int cols, int rows) {}

    @Override
    public int waitFor() throws InterruptedException {
      ended.await();
      return 7;
    }

    @Override
    public void hangUp() {}

    @Override
    public void kill() {
      if (kills.incrementAndGet() == needed) {
        remaining = 0;
        ended.countDown();
      }
    }

    @Override
    public int remaining() {
      return remaining;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** Output that a process left behind keeps open: it only ends once {@code process} is closed. */
  private static InputStream open(Stubborn process, boolean silent) {
    return new InputStream() {
      @Override
      public int read() {
        return -1;
      }

      @Override
      public int read(byte[] target, int offset, int length) throws IOException {
        do {
          try {
            Thread.sleep(20);
          } catch (InterruptedException e) {
            throw new IOException(e);
          }
          if (process.closed) {
            return -1;
          }
        } while (silent);
        target[offset] = 'x';
        return 1;
      }
    };
  }

  private static RunningTerminal terminal(Stubborn process, Duration killDelay) {
    return terminal(process, killDelay, null);
  }

  private static RunningTerminal terminal(Stubborn process, Duration killDelay, @Nullable Recorder recorder) {
    Instant now = Instant.now();
    NewTerminal info =
        new NewTerminal(
            "id-1", "user", "tool", "tool", 1, "LOCAL", null, "tool", now, null, now,
            new ToolPath(ToolPath.GENERAL, "General", null, null), recorder != null);
    return new RunningTerminal(
        info, process, new Masker(List.of()), recorder == null ? Tool.Recording.OFF : Tool.Recording.REQUIRED,
        recorder, killDelay, ended -> {});
  }

  private static TerminaliaProperties.Terminals limits(Duration killDelay) {
    return new TerminaliaProperties.Terminals(5, 100, LONG, LONG, LONG, killDelay);
  }

  private static void awaitEnd(RunningTerminal terminal) throws InterruptedException {
    while (terminal.endedAt() == null) {
      Thread.sleep(20);
    }
  }

  /** Shutting down, a start that finishes meanwhile and the regular check may all find that it has to be killed. */
  @Test
  void killsOnlyOnceAtATime() throws Exception {
    for (boolean tickFirst : new boolean[] {false, true}) {
      Stubborn process = new Stubborn(9);
      RunningTerminal terminal = terminal(process, Duration.ZERO);
      terminal.terminate(TerminationReason.GATEWAY_RESTART);
      Thread.sleep(1);
      if (tickFirst) {
        terminal.tick(limits(Duration.ZERO));
      }
      terminal.kill();
      terminal.kill();
      terminal.tick(limits(Duration.ZERO));
      assertEquals(1, process.kills.get());
    }
  }

  @Test
  void killsAgainIfThatDidNotHelpButLessAndLessOften() throws Exception {
    Stubborn process = new Stubborn(3);
    RunningTerminal terminal = terminal(process, Duration.ZERO);
    terminal.start();
    terminal.terminate(TerminationReason.USER_REQUEST);
    long start = System.nanoTime();
    while (terminal.endedAt() == null) {
      terminal.tick(limits(Duration.ZERO));
      Thread.sleep(20);
    }
    // After 1 second, and 2 more
    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    assertTrue(millis >= 2900 && millis < 6000, millis + " ms");
    assertEquals("USER_REQUEST", terminal.describeEnd());
  }

  /** The terminal only ends once what the tool left behind has, and still ends with the tool's exit code. */
  @Test
  void killsWhatTheToolLeavesBehind() throws Exception {
    Stubborn process = new Stubborn(1);
    RunningTerminal terminal = terminal(process, Duration.ofMillis(500));
    terminal.start();
    process.exit();
    Thread.sleep(700);
    assertEquals(0, process.kills.get());
    assertEquals(null, terminal.endedAt());
    awaitEnd(terminal);
    assertEquals(1, process.kills.get());
    assertEquals("exit code 7", terminal.describeEnd());
  }

  /** Otherwise it would count towards the limits forever. */
  @Test
  void givesUpOnWhatTheToolLeavesBehindAndSaysSo() throws Exception {
    Stubborn process = new Stubborn(99);
    RunningTerminal terminal = terminal(process, Duration.ofMillis(600));
    terminal.start();
    process.exit();
    awaitEnd(terminal);
    assertEquals(2, process.kills.get());
    assertEquals("exit code 7, 1 process left running", terminal.describeEnd());
  }

  private static Recorder recorder(Path directory) throws IOException {
    String key = Base64.getEncoder().encodeToString(new byte[32]);
    Recordings recordings = new Recordings(new TerminaliaProperties.Recordings(directory, key, LONG));
    return recordings.start(UUID.randomUUID().toString(), recordings.markStorage(), "tool", 80, 24);
  }

  @Test
  void endsEvenIfWhatIsLeftKeepsTheOutputOpen(@TempDir Path directory) throws Exception {
    Stubborn process = new Stubborn(99);
    process.output = open(process, true);
    RunningTerminal terminal = terminal(process, Duration.ofMillis(300), recorder(directory));
    terminal.start();
    process.exit();
    awaitEnd(terminal);
    assertTrue(process.closed);
    assertEquals(TerminalState.EXITED, terminal.state());
    // Nothing was missed: there was no output for a while
    assertEquals("exit code 7, 1 process left running", terminal.describeEnd());
  }

  @Test
  void aRecordingIsIncompleteIfItsOutputHadToBeCutOff(@TempDir Path directory) throws Exception {
    Stubborn process = new Stubborn(99);
    process.output = open(process, false);
    RunningTerminal terminal = terminal(process, Duration.ofMillis(300), recorder(directory));
    terminal.maxDrain = Duration.ofSeconds(2);
    terminal.start();
    process.exit();
    awaitEnd(terminal);
    assertEquals(TerminalState.TERMINATED, terminal.state());
    assertEquals(
        "RECORDING_FAILED, exit code 7, recording incomplete, 1 process left running", terminal.describeEnd());
  }

  /** Sends as much of its text as it's given room for, like the page. */
  private static final class Typist implements TerminalClient {
    private final byte letter;
    private RunningTerminal.@Nullable Attachment attachment;
    private int toSend;
    int room;
    int sent;
    boolean refused;

    Typist(char letter, int toSend) {
      this.letter = (byte) letter;
      this.toSend = toSend;
    }

    static Typist attach(RunningTerminal terminal, char letter, int toSend) {
      Typist typist = new Typist(letter, toSend);
      RunningTerminal.Attachment attachment = terminal.attach(typist);
      synchronized (typist) {
        typist.attachment = attachment;
        typist.send();
      }
      return typist;
    }

    private void send() {
      while (attachment != null && room > sent && toSend > 0) {
        byte[] data = new byte[Math.min(16 * 1024, Math.min(room - sent, toSend))];
        java.util.Arrays.fill(data, letter);
        refused |= !attachment.input(data);
        sent += data.length;
        toSend -= data.length;
      }
    }

    synchronized int room() {
      return room;
    }

    @Override
    public synchronized void inputRoom(int bytes) {
      room += bytes;
      send();
    }

    @Override
    public void output(byte[] data, int length) {}

    @Override
    public void ended(TerminalState state, @Nullable TerminationReason reason, @Nullable Integer exitCode) {}

    @Override
    public void replaced() {}

    @Override
    public void stalled() {}
  }

  /** While it hasn't ended yet, nobody can go on working with it. */
  @Test
  void takesNoInputWhileItEnds() throws Exception {
    Stubborn process = new Stubborn(1);
    ByteArrayOutputStream read = new ByteArrayOutputStream();
    process.input = read;
    RunningTerminal terminal = terminal(process, LONG);
    terminal.start();
    Typist.attach(terminal, 'a', 10);
    for (int i = 0; i < 100 && read.size() < 10; i++) {
      Thread.sleep(20);
    }
    terminal.terminate(TerminationReason.USER_REQUEST);
    Typist late = Typist.attach(terminal, 'b', 10);
    assertEquals(10, late.sent);
    assertEquals(false, late.refused);
    // What's dropped doesn't count as on its way
    assertEquals(late.room(), Typist.attach(terminal, 'c', 0).room());
    Thread.sleep(200);
    assertEquals("a".repeat(10), read.toString(java.nio.charset.StandardCharsets.US_ASCII));
    process.kill();
    awaitEnd(terminal);
  }

  /** The tool doesn't read, and one client after the other sends all it may. */
  @Test
  void clientsShareTheRoomForInput() throws Exception {
    Stubborn process = new Stubborn(1);
    CountDownLatch reads = new CountDownLatch(1);
    ByteArrayOutputStream read = new ByteArrayOutputStream();
    process.input =
        new OutputStream() {
          @Override
          public void write(int b) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void write(byte[] data, int offset, int length) throws IOException {
            try {
              reads.await();
            } catch (InterruptedException e) {
              throw new IOException(e);
            }
            synchronized (read) {
              read.write(data, offset, length);
            }
          }
        };
    RunningTerminal terminal = terminal(process, LONG);
    terminal.start();
    int window = RunningTerminal.INPUT_WINDOW;
    Typist first = Typist.attach(terminal, 'a', 100_000);
    assertEquals(window, first.room());
    // Some of it is being written already, which counts too
    Thread.sleep(200);
    Typist second = Typist.attach(terminal, 'b', 1_000_000);
    assertEquals(window - 100_000, second.room());
    Typist third = Typist.attach(terminal, 'c', 400_000);
    assertEquals(0, third.room());
    assertEquals(0, third.sent);

    reads.countDown();
    int all = 100_000 + second.sent + 400_000;
    for (int i = 0; i < 200 && third.room() < all; i++) {
      Thread.sleep(20);
    }
    // All the others' room, and its own again: with nothing outstanding, it has the whole window
    assertEquals(400_000 + window, third.room());
    assertEquals(400_000, third.sent);
    assertEquals(false, first.refused || second.refused || third.refused);
    String expected = "a".repeat(100_000) + "b".repeat(window - 100_000) + "c".repeat(400_000);
    synchronized (read) {
      assertEquals(expected, read.toString(java.nio.charset.StandardCharsets.US_ASCII));
    }
    assertEquals(window, Typist.attach(terminal, 'd', 0).room());
    process.kill();
    awaitEnd(terminal);
  }

  /** The browser takes the output, but never says so, and the tool's child has to be killed. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aStalledClientHoldsUpTheEndOnlyForAMoment(boolean endedByUser, @TempDir Path directory) throws Exception {
    Stubborn process = new Stubborn(1);
    byte[] printed = new byte[2_000_000];
    java.util.Arrays.fill(printed, (byte) 'x');
    process.output = new ByteArrayInputStream(printed);
    Recorder recorder = recorder(directory);
    RunningTerminal terminal = terminal(process, Duration.ofMillis(300), recorder);
    AtomicInteger sent = new AtomicInteger();
    CountDownLatch stalled = new CountDownLatch(1);
    terminal.attach(
        new TerminalClient() {
          @Override
          public void output(byte[] data, int length) {
            sent.addAndGet(length);
          }

          @Override
          public void inputRoom(int bytes) {}

          @Override
          public void ended(TerminalState state, @Nullable TerminationReason reason, @Nullable Integer exitCode) {}

          @Override
          public void replaced() {}

          @Override
          public void stalled() {
            stalled.countDown();
          }
        });
    terminal.start();
    process.exit();
    long start = System.nanoTime();
    while (terminal.endedAt() == null) {
      terminal.tick(limits(Duration.ofMillis(300)));
      if (endedByUser && process.remaining == 0 && System.nanoTime() - start > TimeUnit.SECONDS.toNanos(3)) {
        assertEquals(false, terminal.terminate(TerminationReason.USER_REQUEST));
      }
      Thread.sleep(20);
    }
    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    assertTrue(endedByUser ? millis < 5000 : millis >= 5000 && millis < 10_000, millis + " ms");
    assertTrue(stalled.await(5, TimeUnit.SECONDS));
    // It was given no more than before, but the recording has everything
    assertTrue(sent.get() < 600_000, sent + " bytes");
    assertTrue(Objects.requireNonNull(terminal.recordingEnd()).sizeBytes() > printed.length);
    assertEquals("exit code 7", terminal.describeEnd());
    assertEquals(1, process.kills.get());
  }
}
