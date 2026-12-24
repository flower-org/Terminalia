package com.terminalia.terminal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** A started tool and its PTY, wherever it runs. */
interface TerminalProcess {
  /** What the tool prints, until it has ended and closed its PTY. */
  InputStream output();

  OutputStream input();

  void resize(int cols, int rows) throws IOException;

  /** Waits for the tool to end. What it started may still run then: see {@link #remaining}. */
  int waitFor() throws InterruptedException;

  /** Asks the tool and what it started to end, as closing a terminal window does. */
  void hangUp();

  /** Ends the tool and what it started. That can fail, which only {@link #remaining} tells, and be repeated. */
  void kill();

  /** How many of the tool's processes still run, as far as that's known: 0 if they're on another host. */
  default int remaining() {
    return 0;
  }

  /** Called every second or so, to keep track of what the tool starts. Must not block. */
  default void observe() {}

  /** Closes the PTY, which ends its output. */
  default void close() {}
}
