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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * One started tool. A thread reads its output, for the recorder, the replay buffer and the attached client; another
 * writes its input, so a tool that doesn't read never blocks a connection's thread.
 */
final class RunningTerminal {
  private static final Logger LOGGER = LogManager.getLogger(RunningTerminal.class);

  static final int REPLAY_BYTES = 256 * 1024;
  /** How much a client may leave unacknowledged before reading stops, which in turn stops the tool. */
  static final int MAX_UNACKNOWLEDGED = 512 * 1024;

  private static final int MAX_QUEUED_INPUTS = 1024;
  private static final byte[] END_OF_INPUT = new byte[0];

  interface Listener {
    void ended(RunningTerminal terminal);
  }

  final NewTerminal info;
  private final TerminalProcess process;
  private final InputStream output;
  private final Tool.Recording recording;
  private final @Nullable Recorder recorder;
  private final Listener listener;
  private final BlockingQueue<byte[]> input = new ArrayBlockingQueue<>(MAX_QUEUED_INPUTS);
  private final long startedNanos = System.nanoTime();

  // Guarded by this
  private final ReplayBuffer replay = new ReplayBuffer(REPLAY_BYTES);
  private @Nullable Attachment attachment;
  private @Nullable TerminationReason reason;
  private long terminatedNanos;
  private boolean killed;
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
      Listener listener) {
    this.info = info;
    this.process = process;
    // Masked before anything else sees it: the client, the replay buffer and the recorder
    this.output =
        masker.isEmpty() ? process.output() : new MaskedInputStream(process.output(), masker, "terminal-mask-" + info.id());
    this.recording = recording;
    this.recorder = recorder;
    this.listener = listener;
  }

  void start() {
    thread("output", this::readOutput);
    thread("input", this::writeInput);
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
        if (attachment != this || endedAt != null) {
          return true;
        }
        activeNanos = System.nanoTime();
      }
      return data.length == 0 || input.offer(data);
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
      synchronized (this) {
        previous = attachment;
        attachment = added;
        recent = replay.contents();
        added.unacknowledged = recent.length;
        ended = endedAt != null;
        if (!ended) {
          state = TerminalState.RUNNING;
          activeNanos = System.nanoTime();
        }
        notifyAll();
      }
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
        int length = output.read(buffer);
        if (length < 0) {
          break;
        }
        if (length == 0) {
          continue;
        }
        record(r -> r.output(buffer, length));
        Attachment current;
        synchronized (this) {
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
    }
    finish();
  }

  private synchronized void awaitAcknowledgement() throws InterruptedException {
    while (attachment != null && attachment.unacknowledged > MAX_UNACKNOWLEDGED && reason == null) {
      wait();
    }
  }

  private void finish() {
    int code;
    try {
      code = process.waitFor();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      code = -1;
    }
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
    input.clear();
    input.offer(END_OF_INPUT);
    listener.ended(this);
    if (current != null) {
      sendEnd(current);
    }
  }

  private void sendEnd(Attachment to) {
    TerminalState endState;
    Integer endCode;
    synchronized (this) {
      endState = state;
      endCode = exitCode();
    }
    try {
      to.client.ended(endState, endCode);
    } catch (IOException | RuntimeException e) {
      LOGGER.debug("Client of {} is gone", info.id(), e);
    }
  }

  private void writeInput() {
    try {
      while (true) {
        byte[] data = input.take();
        if (data == END_OF_INPUT) {
          return;
        }
        process.input().write(data);
        process.input().flush();
      }
    } catch (IOException e) {
      LOGGER.debug("Input of {} ended", info.id(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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
      if (reason != null || endedAt != null) {
        return false;
      }
      reason = why;
      terminatedNanos = System.nanoTime();
      notifyAll();
    }
    process.hangUp();
    return true;
  }

  /** Ends the tool, unless that was done already: with Podman, it also removes the container. */
  void kill() {
    synchronized (this) {
      if (endedAt != null || killed) {
        return;
      }
      killed = true;
    }
    process.kill();
  }

  /** Called every second or so: enforces the limits, and writes what's recorded to disk. */
  void tick(com.terminalia.TerminaliaProperties.Terminals limits) {
    TerminationReason due = null;
    boolean kill = false;
    synchronized (this) {
      if (endedAt != null) {
        return;
      }
      if (reason != null) {
        kill = passed(terminatedNanos, limits.killDelay());
      } else if (passed(startedNanos, limits.maxDuration())) {
        due = TerminationReason.MAX_DURATION;
      } else if (attachment == null && passed(detachedNanos, limits.detachGrace())) {
        due = TerminationReason.DETACH_TIMEOUT;
      } else if (passed(activeNanos, limits.idleTimeout())) {
        due = TerminationReason.IDLE_TIMEOUT;
      }
    }
    if (kill) {
      kill();
    }
    if (due != null) {
      terminate(due);
    }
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
    return String.join(", ", parts);
  }

  synchronized @Nullable Instant endedAt() {
    return endedAt;
  }
}
