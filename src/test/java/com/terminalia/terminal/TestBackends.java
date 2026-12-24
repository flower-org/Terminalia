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
}
