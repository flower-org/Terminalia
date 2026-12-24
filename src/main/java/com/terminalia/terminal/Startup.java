package com.terminalia.terminal;

import com.terminalia.api.model.TerminationReason;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * A terminal from its request until its tool runs, or won't. It remembers being cancelled, at whatever moment that
 * happens: a queued tool never starts, a blocked start is aborted, and a tool that starts nevertheless is ended by
 * who started it.
 */
final class Startup implements TerminalBackend.Cancellation {
  private enum Phase {
    /** Until the database has it. */
    SAVING,
    QUEUED,
    STARTING,
    /** Whoever took it there is responsible for what follows. */
    DONE
  }

  final String userId;

  // Guarded by this
  private Phase phase = Phase.SAVING;
  private @Nullable TerminationReason reason;
  private Runnable onCancel = () -> {};

  Startup(String userId) {
    this.userId = userId;
  }

  /** Returns whether this is what cancels it: not if it was cancelled before, or the start is over. */
  boolean cancel(TerminationReason why) {
    return cancel(why, true);
  }

  /** Like {@link #cancel}, but does nothing if a thread is starting it. */
  boolean cancelUnlessStarting(TerminationReason why) {
    return cancel(why, false);
  }

  private boolean cancel(TerminationReason why, boolean abort) {
    Runnable run;
    synchronized (this) {
      if (phase == Phase.DONE || reason != null || (phase == Phase.STARTING && !abort)) {
        return false;
      }
      reason = why;
      if (phase == Phase.QUEUED) {
        phase = Phase.DONE;
      }
      run = onCancel;
      onCancel = () -> {};
    }
    run.run();
    return true;
  }

  /**
   * It's saved, and waits for a thread. {@code ifCancelled} runs if it's cancelled while it waits, or has been already:
   * then this returns false, and it must not be queued.
   */
  boolean queue(Runnable ifCancelled) {
    synchronized (this) {
      if (reason == null) {
        phase = Phase.QUEUED;
        onCancel = ifCancelled;
        return true;
      }
      phase = Phase.DONE;
    }
    ifCancelled.run();
    return false;
  }

  /** A thread is there. Returns whether to start: not if it was cancelled in the queue. */
  synchronized boolean begin() {
    if (phase != Phase.QUEUED) {
      return false;
    }
    phase = Phase.STARTING;
    onCancel = () -> {};
    return true;
  }

  @Override
  public synchronized void onCancel(Runnable abort) throws IOException {
    if (reason != null) {
      throw new IOException("Cancelled: " + reason.getValue());
    }
    onCancel = abort;
  }

  /** The start is over, one way or the other. From now on {@link #cancel} does nothing. */
  synchronized void finish() {
    phase = Phase.DONE;
    onCancel = () -> {};
  }

  synchronized @Nullable TerminationReason reason() {
    return reason;
  }
}
