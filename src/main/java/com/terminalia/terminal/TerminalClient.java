package com.terminalia.terminal;

import com.terminalia.api.model.TerminalState;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/** The browser attached to a terminal. */
interface TerminalClient {
  void output(byte[] data, int length) throws IOException;

  void ended(TerminalState state, @Nullable Integer exitCode) throws IOException;

  /** Another connection has taken this one's place. */
  void replaced();
}
