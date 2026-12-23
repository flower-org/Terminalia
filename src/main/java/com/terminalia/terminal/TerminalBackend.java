package com.terminalia.terminal;

import com.terminalia.tool.Tool;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** A place tools run. Starting one may block. */
interface TerminalBackend {
  record Launch(String terminalId, Tool tool, List<String> args, Map<String, String> env, int cols, int rows) {}

  TerminalProcess start(Launch launch) throws IOException;
}
