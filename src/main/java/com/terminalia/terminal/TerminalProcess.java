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

  /** Waits for the tool to end. */
  int waitFor() throws InterruptedException;

  /** Asks the tool to end, as closing a terminal window does. */
  void hangUp();

  /** Ends the tool. */
  void kill();
}
