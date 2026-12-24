package com.terminalia.terminal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Runs a tool on the gateway's host. */
final class LocalBackend implements TerminalBackend {
  private final LocalProcesses processes;

  LocalBackend(LocalProcesses processes) {
    this.processes = processes;
  }

  @Override
  public TerminalProcess start(Launch launch, Cancellation cancellation) throws IOException {
    cancellation.check();
    List<String> command = new ArrayList<>();
    command.add(Objects.requireNonNull(launch.tool().executable()));
    command.addAll(launch.args());
    return processes.start(launch.tool().runAs(), command, launch.env(), launch.cols(), launch.rows(), () -> {});
  }
}
