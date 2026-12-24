package com.terminalia.terminal;

import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/** The browser attached to a terminal. */
interface TerminalClient {
  void output(byte[] data, int length) throws IOException;

  /** It may send so much more input than before: nothing until this is first called. */
  void inputRoom(int bytes) throws IOException;

  /** {@code reason} is why it was ended, or null if the tool ended by itself. */
  void ended(TerminalState state, @Nullable TerminationReason reason, @Nullable Integer exitCode)
      throws IOException;

  /** Another connection has taken this one's place. */
  void replaced();

  /** It doesn't take the output, and the tool has ended, so nobody waits for it any longer. */
  void stalled();
}
