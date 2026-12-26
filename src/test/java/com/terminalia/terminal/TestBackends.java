package com.terminalia.terminal;

import com.terminalia.tool.Tool;

/** For tests outside this package. */
public final class TestBackends {
  private TestBackends() {}

  /** Runs {@code action} once a local tool runs, but before the manager knows that. */
  public static void onceStarted(TerminalManager manager, Runnable action) {
    manager.backends.computeIfPresent(
        Tool.Backend.LOCAL,
        (key, backend) ->
            (launch, cancellation) -> {
              TerminalProcess process = backend.start(launch, cancellation);
              action.run();
              return process;
            });
  }

  /** How many changes couldn't be saved, and wait to be tried again. */
  public static int failedSaves(TerminalManager manager) {
    return manager.saves.failed();
  }

  /** As the manager does by itself every hour, on the same thread. */
  public static void deleteExpiredRecordingsSoon(TerminalManager manager) {
    manager.timer.execute(manager::startDeletingExpiredRecordings);
  }

  /** Whether the terminal is no longer in the manager's memory. */
  public static boolean isForgotten(TerminalManager manager, String id) {
    return !manager.terminals.containsKey(id);
  }
}
