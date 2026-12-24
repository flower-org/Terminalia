package com.terminalia.terminal;

import com.terminalia.tool.Tool;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** A place tools run. Starting one may block. */
interface TerminalBackend {
  record Launch(String terminalId, Tool tool, List<String> args, Map<String, String> env, int cols, int rows) {}

  /** Tells a start that nobody wants the tool any more. */
  interface Cancellation {
    Cancellation NEVER = abort -> {};

    /**
     * {@code abort} makes what blocks from now on fail soon. It runs at most once, on any thread, and must not block. It
     * replaces the one before.
     *
     * @throws IOException if it's cancelled already: then {@code abort} won't run
     */
    void onCancel(Runnable abort) throws IOException;

    default void check() throws IOException {
      onCancel(() -> {});
    }
  }

  /** May return a tool even if it's cancelled meanwhile: the caller has to end it then. */
  TerminalProcess start(Launch launch, Cancellation cancellation) throws IOException;
}
