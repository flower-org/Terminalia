package com.terminalia.terminal;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import com.terminalia.TerminaliaProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/** Runs commands on this host as other accounts, through the launcher. */
final class LocalProcesses {
  private static final Logger LOGGER = LogManager.getLogger(LocalProcesses.class);
  private static final String KILL = "/bin/kill";

  private final TerminaliaProperties.Local config;
  private final String gatewayAccount = System.getProperty("user.name");

  LocalProcesses(TerminaliaProperties.Local config) {
    this.config = config;
  }

  /** {@code command} with what makes it run as {@code runAs}, and passes the variables {@code env} on, before it. */
  List<String> as(String runAs, Collection<String> env, List<String> command) throws IOException {
    List<String> full = new ArrayList<>();
    if (!runAs.equals(gatewayAccount)) {
      if (!env.isEmpty() && config.launcher().stream().noneMatch(part -> part.contains("{env}"))) {
        throw new IOException("terminalia.local.launcher can't pass environment variables on: it has no {env}");
      }
      config.launcher().stream()
          .filter(part -> !env.isEmpty() || !part.contains("{env}"))
          .forEach(part -> full.add(part.replace("{runAs}", runAs).replace("{env}", String.join(",", env))));
    } else if (!config.allowGatewayAccount()) {
      throw new IOException("Tools may not run as the gateway's own account, " + runAs);
    }
    full.addAll(command);
    return full;
  }

  /** The gateway's own environment holds secrets: tools get only this. */
  private static Map<String, String> environment() {
    Map<String, String> environment = new HashMap<>();
    environment.put("TERM", "xterm-256color");
    environment.put("LANG", "C.UTF-8");
    environment.put("PATH", "/usr/local/bin:/usr/bin:/bin");
    environment.put("HOME", System.getProperty("user.home"));
    return environment;
  }

  /** Starts {@code command} on a new PTY; {@code onKill} runs after its processes have been killed. */
  TerminalProcess start(
      String runAs, List<String> command, Map<String, String> env, int cols, int rows, Runnable onKill)
      throws IOException {
    Map<String, String> environment = environment();
    environment.putAll(env);
    PtyProcess process =
        new PtyProcessBuilder(as(runAs, new TreeSet<>(env.keySet()), command).toArray(new String[0]))
            .setEnvironment(environment)
            .setDirectory("/")
            .setInitialColumns(cols)
            .setInitialRows(rows)
            .start();
    return new PtyTerminal(process, runAs, onKill);
  }

  /** Runs {@code command} without a terminal, e.g. to clean up, and returns what it printed. */
  String run(String runAs, List<String> command) throws IOException, InterruptedException {
    return run(runAs, command, TerminalBackend.Cancellation.NEVER);
  }

  String run(String runAs, List<String> command, TerminalBackend.Cancellation cancellation)
      throws IOException, InterruptedException {
    CompletableFuture<@Nullable Void> cancelled = new CompletableFuture<>();
    cancellation.onCancel(() -> cancelled.complete(null));
    ProcessBuilder builder = new ProcessBuilder(as(runAs, List.of(), command)).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().putAll(environment());
    Process process = builder.start();
    process.getOutputStream().close();
    try {
      CompletableFuture.anyOf(process.onExit(), cancelled).get(30, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      process.destroyForcibly();
      throw new IOException("Timed out: " + command, e);
    } catch (ExecutionException e) {
      throw new IOException(e);
    }
    if (process.isAlive()) {
      // This can't end what the launcher runs as another account, but nothing waits for that
      process.destroyForcibly();
      throw new IOException("Cancelled: " + command);
    }
    String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    if (process.exitValue() != 0) {
      throw new IOException(command + " exited with " + process.exitValue() + ": " + output.strip());
    }
    return output;
  }

  private final class PtyTerminal implements TerminalProcess {
    private final PtyProcess process;
    private final String runAs;
    private final Runnable onKill;
    private List<ProcessHandle> hungUp = List.of();

    PtyTerminal(PtyProcess process, String runAs, Runnable onKill) {
      this.process = process;
      this.runAs = runAs;
      this.onKill = onKill;
    }

    @Override
    public InputStream output() {
      return process.getInputStream();
    }

    @Override
    public OutputStream input() {
      return process.getOutputStream();
    }

    @Override
    public void resize(int cols, int rows) {
      process.setWinSize(new WinSize(cols, rows));
    }

    @Override
    public int waitFor() throws InterruptedException {
      return process.waitFor();
    }

    private List<ProcessHandle> tree() {
      return ProcessHandle.of(process.pid())
          .map(root -> Stream.concat(Stream.of(root), root.descendants()).collect(Collectors.toList()))
          .orElse(List.of());
    }

    @Override
    public synchronized void hangUp() {
      // Remembered: children of a parent that ends now would no longer be found under it by kill()
      hungUp = tree();
      signal("-HUP", hungUp);
    }

    @Override
    public synchronized void kill() {
      List<ProcessHandle> remaining = new ArrayList<>(tree());
      hungUp.stream().filter(p -> p.isAlive() && !remaining.contains(p)).forEach(remaining::add);
      signal("-KILL", remaining);
      onKill.run();
    }

    private void signal(String signal, List<ProcessHandle> processes) {
      List<String> pids =
          processes.stream().filter(ProcessHandle::isAlive).map(p -> Long.toString(p.pid())).toList();
      if (pids.isEmpty()) {
        return;
      }
      List<String> command = new ArrayList<>(List.of(KILL, signal));
      command.addAll(pids);
      try {
        run(runAs, command);
      } catch (IOException e) {
        // One that has just ended is an error too, as is the launcher itself, which runs as root
        LOGGER.debug("Sending {} to {}", signal, pids, e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
