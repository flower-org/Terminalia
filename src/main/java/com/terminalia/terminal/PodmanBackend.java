package com.terminalia.terminal;

import com.terminalia.tool.Tool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Runs a tool in a rootless Podman container on the gateway's host, on a local PTY.
 *
 * <p>Images are never pulled, only used if they're installed for the account the tool runs as.
 *
 * <p>A prototype: tested only as far as the command it builds, not yet with Podman itself.
 */
final class PodmanBackend implements TerminalBackend {
  private static final Logger LOGGER = LogManager.getLogger(PodmanBackend.class);
  private static final String LABEL = "terminalia.terminal";

  private final LocalProcesses processes;
  private final String podman;

  PodmanBackend(LocalProcesses processes, String podman) {
    this.processes = processes;
    this.podman = podman;
  }

  @Override
  public TerminalProcess start(Launch launch, Cancellation cancellation) throws IOException {
    String runAs = launch.tool().runAs();
    String image = Objects.requireNonNull(launch.tool().container()).image();
    try {
      processes.run(runAs, List.of(podman, "image", "exists", image), cancellation);
    } catch (IOException e) {
      cancellation.check();
      throw new IOException("Image " + image + " isn't installed for " + runAs, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    cancellation.check();
    // Killing podman's processes leaves the container running, so it's removed too
    return processes.start(
        runAs,
        command(launch),
        launch.env(),
        launch.cols(),
        launch.rows(),
        () -> remove(runAs, List.of(name(launch.terminalId()))));
  }

  private static String name(String terminalId) {
    return "terminalia-" + terminalId;
  }

  List<String> command(Launch launch) {
    Tool tool = launch.tool();
    Tool.Container container = Objects.requireNonNull(tool.container());
    List<String> command = new ArrayList<>(List.of(
        podman, "run", "--rm", "--interactive", "--tty", "--init",
        "--name=" + name(launch.terminalId()),
        "--label=" + LABEL + "=" + launch.terminalId(),
        // An administrator installs images: the gateway must never pull one
        "--pull=never",
        // Otherwise Ctrl+P Ctrl+Q would leave the container running without its terminal
        "--detach-keys=",
        "--network=" + container.network(),
        "--cap-drop=all",
        "--security-opt=no-new-privileges"));
    if (!container.writable()) {
      command.addAll(List.of("--read-only", "--tmpfs=/tmp"));
    }
    if (container.memory() != null) {
      command.add("--memory=" + container.memory());
    }
    if (container.pids() != null) {
      command.add("--pids-limit=" + container.pids());
    }
    // Only the names: podman takes the values from its own environment, so they aren't in its arguments
    launch.env().keySet().forEach(name -> command.add("--env=" + name));
    for (Tool.Mount mount : container.mounts()) {
      command.add("--volume=" + mount.source() + ":" + mount.target() + ":" + (mount.writable() ? "rw" : "ro"));
    }
    if (tool.executable() != null) {
      command.add("--entrypoint=" + tool.executable());
    }
    command.add(container.image());
    command.addAll(launch.args());
    return command;
  }

  /** Removes containers an earlier run of the gateway left behind. */
  void removeLeftovers(String runAs) {
    try {
      String ids = processes.run(runAs, List.of(podman, "ps", "--all", "--quiet", "--filter=label=" + LABEL));
      List<String> leftovers = ids.lines().map(String::strip).filter(id -> !id.isEmpty()).toList();
      if (!leftovers.isEmpty()) {
        remove(runAs, leftovers);
      }
    } catch (IOException e) {
      LOGGER.warn("Couldn't look for containers of {} left behind", runAs, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void remove(String runAs, List<String> containers) {
    List<String> command = new ArrayList<>(List.of(podman, "rm", "--force", "--ignore"));
    command.addAll(containers);
    try {
      processes.run(runAs, command);
    } catch (IOException e) {
      LOGGER.warn("Couldn't remove containers {}", containers, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
