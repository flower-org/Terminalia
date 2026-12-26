package com.terminalia.terminal;

import com.terminalia.api.model.RecordingState;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.db.TerminalStore.NewTerminal;
import com.terminalia.db.TerminalStore.RecordingEnd;
import com.terminalia.recording.Recorder;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * One started tool. A thread reads its output, for the recorder, the replay buffer and the attached client; another
 * writes its input, so a tool that doesn't read never blocks a connection's thread. A third sees to the end, in three
 * steps, none of which can take forever: it ends what the tool left running, lets the rest of the output be read, and
 * then finishes the terminal, whatever the other threads are doing.
 */
final class RunningTerminal {
  private static final Logger LOGGER = LogManager.getLogger(RunningTerminal.class);

  static final int REPLAY_BYTES = 256 * 1024;
  /** How much a client may leave unacknowledged before reading stops, which in turn stops the tool. */
  static final int MAX_UNACKNOWLEDGED = 512 * 1024;

  /** What a tool leaves behind may still be ending by itself. */
  private static final Duration LEFTOVERS_GRACE = Duration.ofSeconds(1);

  /** How long a client can hold up the output once the tool has ended. */
  private static final Duration CLIENT_GRACE = Duration.ofSeconds(5);
  /** With nothing read for this long, the output's end won't come. Longer than sending to a client can block. */
  private static final Duration MAX_SILENCE = Duration.ofSeconds(30);
  /** The same if it's known that something still runs, which may be what keeps the output open. */
  private static final Duration LEFTOVERS_SILENCE = Duration.ofSeconds(1);

  /** How long the rest of the output may take in all. Not final for tests. */
  Duration maxDrain = Duration.ofSeconds(60);

  private static final int MAX_KILL_INTERVAL_SECONDS = 30;
  /**
   * How much input may be on its way to the tool, whichever clients it's from. Less than {@link InputQueue#MAX_BYTES},
   * so only a client that ignores it can fill the queue.
   */
  static final int INPUT_WINDOW = 256 * 1024;

  /** How much input is passed on before the client is told that there's room again, unless that was all of it. */
  private static final int GRANT_BYTES = 32 * 1024;

  interface Listener {
    void ended(RunningTerminal terminal);
  }

  final NewTerminal info;
  private final TerminalProcess process;
  private final InputStream output;
  private final Tool.Recording recording;
  private final @Nullable Recorder recorder;
  private final Duration killDelay;
  private final Listener listener;
  private final CountDownLatch outputDone = new CountDownLatch(1);
  /** The output thread waits for the tool, not for a client or the disk. */
  private volatile boolean reading;
  private volatile long readNanos = System.nanoTime();
  private final InputQueue input = new InputQueue();
  private final long startedNanos = System.nanoTime();

  // Guarded by this
  private final ReplayBuffer replay = new ReplayBuffer(REPLAY_BYTES);
  private @Nullable Attachment attachment;
  /** Input that clients have sent, and the tool hasn't been given yet. */
  private int inputOutstanding;
  private @Nullable TerminationReason reason;
  private long terminatedNanos;
  /** How often it was killed, and when that may be repeated if it still runs. */
  private int kills;
  private long nextKillNanos;
  private boolean killing;
  private int leftRunning;
  /** The tool has ended, and so has what it started, or that was given up: there's nothing left to kill. */
  private boolean over;
  /** The rest of the output no longer waits for the client. */
  private boolean hurrying;
  private long activeNanos = System.nanoTime();
  private long detachedNanos = System.nanoTime();
  private TerminalState state = TerminalState.DETACHED;
  private @Nullable Integer exitCode;
  private @Nullable RecordingEnd recordingEnd;
  private @Nullable Instant endedAt;

  RunningTerminal(
      NewTerminal info,
      TerminalProcess process,
      Masker masker,
      Tool.Recording recording,
      @Nullable Recorder recorder,
      Duration killDelay,
      Listener listener) {
    this.info = info;
    this.process = process;
    // Masked before anything else sees it: the client, the replay buffer and the recorder
    this.output =
        masker.isEmpty() ? process.output() : new MaskedInputStream(process.output(), masker, "terminal-mask-" + info.id());
    this.recording = recording;
    this.recorder = recorder;
    this.killDelay = killDelay;
    this.listener = listener;
  }

  void start() {
    thread("output", this::readOutput);
    thread("input", this::writeInput);
    thread("end", this::awaitEnd);
  }

  private void thread(String name, Runnable body) {
    Thread thread = new Thread(body, "terminal-" + name + "-" + info.id());
    thread.setDaemon(true);
    thread.start();
  }

  /** A client's connection. What it's sent is counted until the client has acknowledged it. */
  final class Attachment {
    private final TerminalClient client;
    // Guarded by RunningTerminal.this
    private long unacknowledged;
    /** Room for input that the client hasn't been told of. */
    private int inputRoom;

    private Attachment(TerminalClient client) {
      this.client = client;
    }

    void acknowledge(long bytes) {
      synchronized (RunningTerminal.this) {
        if (bytes > 0) {
          unacknowledged = Math.max(0, unacknowledged - bytes);
          RunningTerminal.this.notifyAll();
        }
      }
    }

    /** Whether the input was taken: not if the tool has left too much of it unread. */
    boolean input(byte[] data) {
      synchronized (RunningTerminal.this) {
        if (attachment != this || endedAt != null || reason != null) {
          return true;
        }
        activeNanos = System.nanoTime();
        // Still locked, so that a client that replaces this one is told of the room that's left after this
        if (!input.offer(data)) {
          return false;
        }
        inputOutstanding += data.length;
        return true;
      }
    }

    void resize(int cols, int rows) throws IOException {
      synchronized (RunningTerminal.this) {
        if (attachment != this || endedAt != null) {
          return;
        }
      }
      process.resize(cols, rows);
      record(r -> r.resize(cols, rows));
    }

    /** Whether this was still the attached client. */
    boolean detach() {
      synchronized (RunningTerminal.this) {
        if (attachment != this) {
          return false;
        }
        attachment = null;
        detachedNanos = System.nanoTime();
        if (endedAt == null) {
          state = TerminalState.DETACHED;
        }
        RunningTerminal.this.notifyAll();
        return true;
      }
    }

    private void grantInput(int bytes) {
      try {
        client.inputRoom(bytes);
      } catch (IOException | RuntimeException e) {
        LOGGER.debug("Client of {} is gone", info.id(), e);
        detach();
      }
    }

    /** Sends to the client, or detaches it if that fails. */
    private void send(byte[] data, int length) {
      try {
        client.output(data, length);
      } catch (IOException | RuntimeException e) {
        LOGGER.debug("Client of {} is gone", info.id(), e);
        detach();
      }
    }
  }

  /** Sends the recent output to {@code client}, and from then on what follows. It replaces an attached one. */
  Attachment attach(TerminalClient client) {
    Attachment added = new Attachment(client);
    Attachment previous;
    // Holding the new client's lock keeps the output thread's next send behind the recent output sent here
    synchronized (client) {
      byte[] recent;
      boolean ended;
      int inputRoom;
      synchronized (this) {
        previous = attachment;
        attachment = added;
        recent = replay.contents();
        added.unacknowledged = recent.length;
        // An earlier client's input takes up room until the tool has been given it
        inputRoom = Math.max(0, INPUT_WINDOW - inputOutstanding);
        ended = endedAt != null;
        if (!ended) {
          state = TerminalState.RUNNING;
          activeNanos = System.nanoTime();
        }
        notifyAll();
      }
      added.grantInput(inputRoom);
      if (recent.length > 0) {
        added.send(recent, recent.length);
      }
      if (ended) {
        sendEnd(added);
      }
    }
    if (previous != null) {
      previous.client.replaced();
    }
    return added;
  }

  private void readOutput() {
    byte[] buffer = new byte[16 * 1024];
    try {
      while (true) {
        reading = true;
        int length = output.read(buffer);
        readNanos = System.nanoTime();
        reading = false;
        if (length < 0) {
          break;
        }
        if (length == 0) {
          continue;
        }
        record(r -> r.output(buffer, length));
        Attachment current;
        synchronized (this) {
          if (endedAt != null) {
            break;
          }
          activeNanos = System.nanoTime();
          replay.append(buffer, length);
          current = attachment;
          if (current != null) {
            current.unacknowledged += length;
          }
        }
        if (current != null) {
          current.send(buffer, length);
          awaitAcknowledgement();
          if (isStalled(current)) {
            disconnect(current);
          }
        }
      }
    } catch (IOException e) {
      // A PTY's end is an error on some systems
      LOGGER.debug("Output of {} ended", info.id(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      LOGGER.error("Reading output of {} failed", info.id(), e);
      recordingFailed();
      kill();
    } finally {
      outputDone.countDown();
    }
  }

  private synchronized void awaitAcknowledgement() throws InterruptedException {
    while (attachment != null && attachment.unacknowledged > MAX_UNACKNOWLEDGED && reason == null
        && !hurrying) {
      wait();
    }
  }

  private synchronized boolean isStalled(Attachment client) {
    return hurrying && attachment == client && client.unacknowledged > MAX_UNACKNOWLEDGED;
  }

  /** It can connect again, for the recent output. */
  private void disconnect(Attachment stalled) {
    LOGGER.info("Client of {} doesn't keep up, and the tool has ended: disconnecting it", info.id());
    stalled.detach();
    // Closing a connection that's stuck can take long
    thread("disconnect", stalled.client::stalled);
  }

  private void awaitEnd() {
    int code = -1;
    try {
      code = process.waitFor();
      endLeftovers();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      LOGGER.error("Ending what {} left running failed", info.id(), e);
    }
    synchronized (this) {
      over = true;
    }
    try {
      drain();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    finish(code);
  }

  /** Waits until the rest of the output has been read, or closes it if that takes too long. */
  private void drain() throws InterruptedException {
    long since = System.nanoTime();
    while (!outputDone.await(50, TimeUnit.MILLISECONDS)) {
      boolean left;
      synchronized (this) {
        left = leftRunning > 0;
        if (!hurrying && passed(since, CLIENT_GRACE)) {
          hurry();
        }
      }
      long last = Math.max(readNanos - since, 0) + since;
      boolean silent = reading && passed(last, LEFTOVERS_SILENCE);
      if ((left && silent) || passed(last, MAX_SILENCE) || passed(since, maxDrain)) {
        LOGGER.warn("Output of {} doesn't end, so it's closed", info.id());
        process.close();
        boolean released = outputDone.await(5, TimeUnit.SECONDS);
        if (!released) {
          LOGGER.error("Reading output of {} doesn't end even so", info.id());
        }
        if (!silent && recorder != null) {
          // There was more to come
          recorder.fail();
        }
        return;
      }
    }
  }

  private synchronized void hurry() {
    hurrying = true;
    notifyAll();
  }

  private void endLeftovers() throws InterruptedException {
    if (awaitGone(LEFTOVERS_GRACE, true)) {
      return;
    }
    LOGGER.info("Tool of {} has ended, but left processes running: {}", info.id(), process.remaining());
    process.hangUp();
    if (awaitGone(killDelay, true)) {
      return;
    }
    // Often enough for a few tries
    long deadline = System.nanoTime() + killDelay.multipliedBy(2).toNanos();
    do {
      kill();
      if (awaitGone(Duration.ofMillis(200), false)) {
        return;
      }
    } while (System.nanoTime() - deadline < 0);
    int left = process.remaining();
    LOGGER.error("Gave up ending what the tool of {} left running. Processes: {}", info.id(), left);
    synchronized (this) {
      leftRunning = left;
    }
  }

  /** Whether nothing of the tool runs any more, after at most {@code time}, or once it was killed. */
  private boolean awaitGone(Duration time, boolean untilKilled) throws InterruptedException {
    long since = System.nanoTime();
    while (process.remaining() > 0) {
      synchronized (this) {
        if (passed(since, time) || (untilKilled && kills > 0)) {
          return false;
        }
      }
      Thread.sleep(50);
    }
    return true;
  }

  private void finish(int code) {
    process.close();
    RecordingEnd recorded = recorder == null ? null : recorder.finish();
    Attachment current;
    synchronized (this) {
      endedAt = Instant.now();
      recordingEnd = recorded;
      if (reason == null) {
        exitCode = code;
        if (recording == Tool.Recording.REQUIRED && isIncomplete(recorded)) {
          reason = TerminationReason.RECORDING_FAILED;
        }
      }
      if (reason == null) {
        state = TerminalState.EXITED;
      } else {
        state = TerminalState.TERMINATED;
      }
      detachedNanos = System.nanoTime();
      current = attachment;
    }
    input.close();
    listener.ended(this);
    if (current != null) {
      sendEnd(current);
    }
  }

  private void sendEnd(Attachment to) {
    TerminalState endState;
    TerminationReason endReason;
    Integer endCode;
    synchronized (this) {
      endState = state;
      endReason = reason;
      endCode = exitCode();
    }
    try {
      to.client.ended(endState, endReason, endCode);
    } catch (IOException | RuntimeException e) {
      LOGGER.debug("Client of {} is gone", info.id(), e);
    }
  }

  private void writeInput() {
    byte[] buffer = new byte[16 * 1024];
    try {
      while (true) {
        int length = input.take(buffer);
        if (length < 0) {
          return;
        }
        process.input().write(buffer, 0, length);
        process.input().flush();
        inputPassedOn(length);
      }
    } catch (IOException e) {
      LOGGER.debug("Input of {} ended", info.id(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void inputPassedOn(int length) {
    Attachment current;
    int room;
    synchronized (this) {
      int before = inputOutstanding;
      inputOutstanding -= length;
      current = attachment;
      if (current == null) {
        return;
      }
      // Nothing if a client has ignored its window, until there's less than that again
      current.inputRoom += Math.max(0, INPUT_WINDOW - inputOutstanding) - Math.max(0, INPUT_WINDOW - before);
      room = current.inputRoom;
      if (room == 0 || (room < GRANT_BYTES && inputOutstanding > 0)) {
        return;
      }
      current.inputRoom = 0;
    }
    current.grantInput(room);
  }

  private interface RecorderCall {
    void to(Recorder recorder) throws IOException;
  }

  private void record(RecorderCall what) {
    if (recorder == null) {
      return;
    }
    try {
      what.to(recorder);
    } catch (IOException | RuntimeException e) {
      LOGGER.error("Recording {} failed", info.id(), e);
      recordingFailed();
    }
  }

  private void recordingFailed() {
    if (recorder != null) {
      recorder.fail();
      if (recording == Tool.Recording.REQUIRED) {
        terminate(TerminationReason.RECORDING_FAILED);
      }
    }
  }

  private static boolean isIncomplete(@Nullable RecordingEnd recorded) {
    return recorded != null && recorded.state() != RecordingState.COMPLETE;
  }

  /** Asks the tool to end; {@link #tick} kills it if it doesn't. Returns whether this was what ends it. */
  boolean terminate(TerminationReason why) {
    synchronized (this) {
      if (over) {
        // It has ended by itself. Only its output is still being read
        hurry();
        return false;
      }
      if (reason != null) {
        return false;
      }
      reason = why;
      terminatedNanos = System.nanoTime();
      // Nobody can go on working with it while it ends. Still locked: once it's seen to be ending, that's so
      input.close();
      notifyAll();
    }
    process.hangUp();
    return true;
  }

  /**
   * Ends the tool and what it started; with Podman, it also removes the container. Does nothing if that's going on
   * already, or was done just now. If it didn't help, calling this again tries again, less and less often.
   */
  void kill() {
    int before;
    synchronized (this) {
      if (over || killing || (kills > 0 && System.nanoTime() - nextKillNanos < 0)) {
        return;
      }
      killing = true;
      before = kills;
    }
    if (before > 0) {
      LOGGER.warn("{} still runs after it was killed {} times. Trying again", info.id(), before);
    }
    try {
      process.kill();
    } finally {
      synchronized (this) {
        killing = false;
        kills++;
        nextKillNanos =
            System.nanoTime()
                + TimeUnit.SECONDS.toNanos(Math.min(1 << Math.min(before, 10), MAX_KILL_INTERVAL_SECONDS));
      }
    }
  }

  /** Called every second or so: enforces the limits. It never waits for the disk with the recordings. */
  void tick(com.terminalia.TerminaliaProperties.Terminals limits) {
    TerminationReason due = null;
    boolean kill = false;
    synchronized (this) {
      if (endedAt != null) {
        return;
      }
      if (kills > 0 || over) {
        kill = !over;
      } else if (reason != null) {
        kill = passed(terminatedNanos, limits.killDelay());
      } else if (passed(startedNanos, limits.maxDuration())) {
        due = TerminationReason.MAX_DURATION;
      } else if (attachment == null && passed(detachedNanos, limits.detachGrace())) {
        due = TerminationReason.DETACH_TIMEOUT;
      } else if (passed(activeNanos, limits.idleTimeout())) {
        due = TerminationReason.IDLE_TIMEOUT;
      }
    }
    process.observe();
    if (kill) {
      kill();
    }
    if (due != null) {
      terminate(due);
    }
  }

  /** Called every second or so: writes what's recorded to disk, which may block. */
  void flushRecording() {
    record(Recorder::flush);
  }

  /** Whether it ended long enough ago that nobody will come back for its last output. */
  synchronized boolean isForgotten(Duration grace) {
    return endedAt != null && attachment == null && passed(detachedNanos, grace);
  }

  private static boolean passed(long since, Duration time) {
    return System.nanoTime() - since > time.toNanos();
  }

  @Nullable Recorder recorder() {
    return recorder;
  }

  synchronized TerminalState state() {
    return state;
  }

  synchronized @Nullable TerminationReason reason() {
    return reason;
  }

  /** Only if it's EXITED: not if the tool ended by itself, but its required recording is incomplete. */
  synchronized @Nullable Integer exitCode() {
    return state == TerminalState.EXITED ? exitCode : null;
  }

  /** How the recording ended: null if there is none, or it hasn't. */
  synchronized @Nullable RecordingEnd recordingEnd() {
    return recordingEnd;
  }

  /** For the audit log. */
  synchronized String describeEnd() {
    List<String> parts = new ArrayList<>();
    if (reason != null) {
      parts.add(reason.getValue());
    }
    if (exitCode != null) {
      parts.add("exit code " + exitCode);
    }
    if (isIncomplete(recordingEnd)) {
      parts.add("recording incomplete");
    }
    if (leftRunning > 0) {
      parts.add(leftRunning + (leftRunning == 1 ? " process" : " processes") + " left running");
    }
    return String.join(", ", parts);
  }

  synchronized @Nullable Instant endedAt() {
    return endedAt;
  }
}
