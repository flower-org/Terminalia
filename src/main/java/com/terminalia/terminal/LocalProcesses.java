package com.terminalia.terminal;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import com.terminalia.TerminaliaProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/** Runs commands on this host as other accounts, through the launcher. */
final class LocalProcesses {
  private static final Logger LOGGER = LogManager.getLogger(LocalProcesses.class);
  private static final String KILL = "/bin/kill";
  /** Makes what follows it end when it's hung up, even if this process ignores that. */
  static final List<String> HEEDING_HANG_UPS = List.of("/usr/bin/env", "--default-signal=HUP");

  /** Does what's left to do after a tool was killed. */
  interface Cleanup {
    void run() throws IOException, InterruptedException;
  }

  private final TerminaliaProperties.Local config;
  private final @Nullable Cgroups cgroups;
  private final String gatewayAccount = System.getProperty("user.name");
  /** What every tool's command begins with. */
  private final List<String> prefix;

  /** Without {@code cgroups}, some of what a tool starts can go unnoticed. */
  LocalProcesses(TerminaliaProperties.Local config, @Nullable Cgroups cgroups) {
    this.config = config;
    this.cgroups = cgroups;
    prefix = ignoresHangUps() ? supported(HEEDING_HANG_UPS) : List.of();
  }

  /** As with nohup: what this process ignores, the tools it starts would ignore too, so they'd have to be killed. */
  private static boolean ignoresHangUps() {
    try {
      return Files.readAllLines(Path.of("/proc/self/status")).stream()
          .filter(line -> line.startsWith("SigIgn:"))
          .anyMatch(line -> (Long.parseUnsignedLong(line.substring("SigIgn:".length()).strip(), 16) & 1) != 0);
    } catch (IOException e) {
      // Not Linux
      return false;
    }
  }

  /** {@code prefix}, or nothing if commands can't be started with it here. */
  static List<String> supported(List<String> prefix) {
    List<String> command = new ArrayList<>(prefix);
    command.add("/bin/true");
    try {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
      try {
        if (process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0) {
          return prefix;
        }
      } finally {
        process.destroyForcibly();
      }
    } catch (IOException e) {
      LOGGER.debug("Can't start {}", command, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    LOGGER.warn(
        "The gateway ignores SIGHUP, as with nohup, so its tools do too: they'll only end when they're killed."
            + " Start it without that, or install GNU coreutils 8.31 or later");
    return List.of();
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
      String runAs, List<String> command, Map<String, String> env, int cols, int rows, Cleanup onKill)
      throws IOException {
    Map<String, String> environment = environment();
    environment.putAll(env);
    List<String> full = as(runAs, new TreeSet<>(env.keySet()), command);
    // Otherwise it would only fail once the terminal seems to have started
    Path executable = Path.of(full.get(0));
    if (executable.isAbsolute() && (Files.isDirectory(executable) || !Files.isExecutable(executable))) {
      throw new IOException("Can't execute " + executable);
    }
    full.addAll(0, prefix);
    Cgroups.Group group = cgroups == null ? null : cgroups.create();
    try {
      PtyProcess process =
          new PtyProcessBuilder((group == null ? full : group.entering(full)).toArray(new String[0]))
              .setEnvironment(environment)
              .setDirectory("/")
              .setInitialColumns(cols)
              .setInitialRows(rows)
              .start();
      return new PtyTerminal(process, runAs, onKill, group);
    } catch (IOException | RuntimeException e) {
      if (group != null) {
        group.remove();
      }
      throw e;
    }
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
    private final Cleanup onKill;
    private final Cgroups.@Nullable Group group;
    private final ProcessTracker tracker;
    /** What {@link #onKill} is for still has to be done. */
    private volatile boolean uncleaned;

    PtyTerminal(PtyProcess process, String runAs, Cleanup onKill, Cgroups.@Nullable Group group) {
      this.process = process;
      this.runAs = runAs;
      this.onKill = onKill;
      this.group = group;
      tracker = new ProcessTracker(process.pid());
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

    @Override
    public void observe() {
      tracker.observe();
    }

    /** Both ways: a launcher may move what it starts to another group. */
    private Set<Long> running() {
      Set<Long> pids = new TreeSet<>(tracker.running());
      if (group != null) {
        try {
          pids.addAll(group.pids());
        } catch (IOException e) {
          LOGGER.warn("Couldn't read a tool's cgroup", e);
        }
      }
      return pids;
    }

    @Override
    public int remaining() {
      int found = running().size();
      if (found == 0 && group != null && group.mayRun()) {
        // The kernel knows best, even if it can't be seen what it is
        found = 1;
      }
      return found + (uncleaned ? 1 : 0);
    }

    @Override
    public void hangUp() {
      signal("-HUP", running());
    }

    @Override
    public void kill() {
      uncleaned = true;
      if (group != null) {
        try {
          group.kill();
        } catch (IOException e) {
          LOGGER.warn("Couldn't kill a tool's cgroup", e);
        }
      }
      signal("-KILL", running());
      try {
        onKill.run();
        uncleaned = false;
      } catch (IOException e) {
        LOGGER.warn("Couldn't clean up after a tool", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public void close() {
      // Not with destroy(), which also signals the process id: it may be another's by now
      try {
        process.getInputStream().close();
        process.getOutputStream().close();
      } catch (IOException e) {
        LOGGER.debug("Closing a PTY", e);
      }
      if (group != null) {
        group.remove();
      }
    }

    private void signal(String signal, Set<Long> pids) {
      if (pids.isEmpty()) {
        return;
      }
      List<String> command = new ArrayList<>(List.of(KILL, signal));
      pids.forEach(pid -> command.add(Long.toString(pid)));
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
