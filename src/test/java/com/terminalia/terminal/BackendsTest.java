package com.terminalia.terminal;

import static com.terminalia.terminal.TerminalBackend.Cancellation.NEVER;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.shell.InvertedShellWrapper;
import org.apache.sshd.server.shell.ProcessShell;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class BackendsTest {
  private static final String ME = System.getProperty("user.name");
  private static final Map<String, String> ENV = Map.of("TOKEN", "token-value");
  private static final List<String> AWKWARD = List.of("a b", "it's", "$(id)", "`id`", "; exit 9", "\"", "\\", "*", "");

  private static final List<String> SUDO = List.of("sudo", "-u", "{runAs}", "--preserve-env={env}", "--");

  private static TerminalBackend.Launch launch(
      Tool.Backend backend, String executable, List<String> args, @Nullable String host, Tool.@Nullable Container container) {
    Tool tool =
        new Tool("t", "t", null, backend, host, ME, executable,
            args.stream().map(Tool.Arg::text).toList(), ENV, container, List.of(), Tool.Recording.OFF, false,
            null, null);
    return new TerminalBackend.Launch("id-1", tool, args, ENV, 90, 30);
  }

  private static LocalProcesses processes(List<String> launcher, boolean allowed) {
    return new LocalProcesses(new TerminaliaProperties.Local(launcher, allowed, false), null);
  }

  private static String output(TerminalProcess process) {
    StringBuilder text = new StringBuilder();
    byte[] buffer = new byte[4096];
    try {
      for (int n = process.output().read(buffer); n >= 0; n = process.output().read(buffer)) {
        text.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
      }
    } catch (IOException e) {
      // How a PTY ends on some systems
    }
    return text.toString();
  }

  private static String brackets(List<String> args) {
    StringBuilder expected = new StringBuilder();
    args.forEach(a -> expected.append('[').append(a).append("]\r\n"));
    return expected.toString();
  }

  @Test
  void localPassesArgumentsSizeAndExitCodeAndNotTheGatewaysEnvironment() throws Exception {
    var backend = new LocalBackend(processes(List.of(), true));
    String script = "stty size; env | cut -d= -f1 | sort | tr '\\n' ' '; printf '[%s]\\n' \"$@\"; exit 7";
    List<String> args = new java.util.ArrayList<>(List.of("-c", script, "sh"));
    args.addAll(AWKWARD);
    TerminalProcess process = backend.start(launch(Tool.Backend.LOCAL, "/bin/sh", args, null, null), NEVER);
    String output = output(process);
    assertTrue(output.startsWith("30 90\r\n"), output);
    assertTrue(output.endsWith(brackets(AWKWARD)), output);
    assertTrue(output.contains("HOME LANG PATH PWD TERM TOKEN "), output);
    assertEquals(7, process.waitFor());
  }

  @Test
  void localRefusesTheGatewaysAccountAndUsesTheLauncherForOthers() throws Exception {
    assertThrows(IOException.class, () -> processes(List.of(), false).as(ME, List.of(), List.of("/bin/true")));
    assertEquals(
        List.of("sudo", "-u", "other", "--", "/bin/true"),
        processes(SUDO, false).as("other", List.of(), List.of("/bin/true")));
    assertEquals(
        List.of("sudo", "-u", "other", "--preserve-env=A,B", "--", "/bin/true"),
        processes(SUDO, false).as("other", List.of("A", "B"), List.of("/bin/true")));
    assertThrows(
        IOException.class, () -> processes(List.of("sudo"), false).as("other", List.of("A"), List.of("/bin/true")));
  }

  @Test
  void killEndsWhatIgnoresHangingUpAndItsChildren() throws Exception {
    var backend = new LocalBackend(processes(List.of(), true));
    String script = "trap '' HUP; sleep 1000 & echo pid $!; wait; sleep 1000";
    TerminalProcess process = backend.start(launch(Tool.Backend.LOCAL, "/bin/sh", List.of("-c", script), null, null), NEVER);
    byte[] buffer = new byte[100];
    int length = process.output().read(buffer);
    long child = Long.parseLong(new String(buffer, 0, length, StandardCharsets.UTF_8).replaceAll("\\D", ""));
    process.hangUp();
    Thread.sleep(300);
    assertTrue(ProcessHandle.of(child).isPresent());
    process.kill();
    assertEquals(137, process.waitFor());
    for (int i = 0; i < 50 && ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false); i++) {
      Thread.sleep(20);
    }
    assertTrue(ProcessHandle.of(child).filter(ProcessHandle::isAlive).isEmpty());
  }

  private static void awaitRemaining(TerminalProcess process, int count) throws InterruptedException {
    for (int i = 0; i < 100 && process.remaining() != count; i++) {
      Thread.sleep(50);
    }
    assertEquals(count, process.remaining());
  }

  private static TerminalProcess start(@Nullable Cgroups cgroups, String script) throws IOException {
    var local = new LocalProcesses(new TerminaliaProperties.Local(List.of(), true, false), cgroups);
    return new LocalBackend(local)
        .start(launch(Tool.Backend.LOCAL, "/bin/sh", List.of("-c", script), null, null), NEVER);
  }

  /** The tool has ended, so its children have another parent, and they ignore being asked to end. */
  @RepeatedTest(10)
  void killsWhatIsLeftOnceTheToolHasEnded() throws Exception {
    TerminalProcess process = start(null, "trap '' HUP; sleep 1000 & sleep 1000 >/dev/null 2>&1 </dev/null & exit 3");
    assertEquals(3, process.waitFor());
    process.hangUp();
    Thread.sleep(50);
    assertEquals(2, process.remaining());
    process.kill();
    awaitRemaining(process, 0);
    process.close();
  }

  /** As sudo does it: the tool runs in a session of its own, below the one that was started. */
  @Test
  void killsWhatIsLeftInASessionItHasSeen() throws Exception {
    TerminalProcess process = start(null, "setsid -w sh -c '(sleep 1000 &); sleep 1'");
    Thread.sleep(500);
    process.observe();
    assertEquals(0, process.waitFor());
    assertEquals(1, process.remaining());
    process.kill();
    awaitRemaining(process, 0);
    process.close();
  }

  /** Detached at once, and only ever seen by the cgroup. Skipped where the test can't have any: see README.md. */
  @Test
  void killsWhatDetachesItselfInACgroup() throws Exception {
    Cgroups cgroups = Cgroups.find();
    assumeTrue(cgroups != null);
    TerminalProcess process = start(cgroups, "setsid sh -c 'trap \"\" HUP; sleep 1000 & sleep 1000 &'; exit 3");
    assertEquals(3, process.waitFor());
    assertEquals(2, process.remaining());
    process.hangUp();
    Thread.sleep(200);
    assertEquals(2, process.remaining());
    process.kill();
    awaitRemaining(process, 0);
    process.close();
  }

  /** As a container engine may do it. */
  @Test
  void killsWhatIsInACgroupBelowItsOwn() throws Exception {
    Cgroups cgroups = Cgroups.find();
    assumeTrue(cgroups != null);
    String below = "g=/sys/fs/cgroup$(sed -n 's/^0:://p' /proc/self/cgroup)/below; mkdir $g; ";
    TerminalProcess process =
        start(cgroups, below + "setsid sh -c \"echo 0 > $g/cgroup.procs; sleep 1000 & sleep 1000 &\"; exit 3");
    assertEquals(3, process.waitFor());
    assertEquals(2, process.remaining());
    process.kill();
    awaitRemaining(process, 0);
    process.close();
  }

  @Test
  void podmanRemovesTheContainerAgainIfThatFailed(@TempDir Path directory) throws Exception {
    Path fake = directory.resolve("podman");
    Path tried = directory.resolve("tried");
    Files.writeString(
        fake,
        "#!/bin/sh\ncase $1 in image) exit 0;; run) exec sleep 1000;; esac\n[ -e " + tried + " ] && exit 0\ntouch "
            + tried + "\nexit 1\n");
    assertTrue(fake.toFile().setExecutable(true));
    var container = new Tool.Container("localhost/installed", "none", List.of(), null, null, false);
    TerminalProcess process =
        new PodmanBackend(processes(List.of(), true), fake.toString())
            .start(launch(Tool.Backend.PODMAN, "/bin/tool", List.of(), null, container), NEVER);
    process.kill();
    process.waitFor();
    awaitRemaining(process, 1);
    process.kill();
    awaitRemaining(process, 0);
    process.close();
  }

  @Test
  void podmanNeverPullsAndIsLockedDown(@TempDir Path directory) throws Exception {
    // Stands in for podman: prints how it's called, and knows only one image
    Path fake = directory.resolve("podman");
    Files.writeString(
        fake,
        "#!/bin/sh\n[ \"$1 $2\" = 'image exists' ] && { [ \"$3\" = localhost/installed ]; exit; }\nprintf '%s\\n' \"$@\"\n");
    assertTrue(fake.toFile().setExecutable(true));
    var backend = new PodmanBackend(processes(List.of(), true), fake.toString());
    var mounts = List.of(new Tool.Mount("/srv/data", "/data", false));
    var installed = new Tool.Container("localhost/installed", "none", mounts, "64m", 10, false);
    var process = backend.start(launch(Tool.Backend.PODMAN, "/bin/tool", List.of("--flag", "x"), null, installed), NEVER);
    List<String> called = output(process).lines().toList();
    assertEquals("run", called.get(0));
    assertFalse(called.toString().contains("token-value"));
    assertTrue(
        called.containsAll(
            List.of(
                "--pull=never", "--network=none", "--cap-drop=all", "--read-only", "--security-opt=no-new-privileges",
                "--volume=/srv/data:/data:ro", "--memory=64m", "--pids-limit=10", "--name=terminalia-id-1", "--env=TOKEN")),
        called.toString());
    assertEquals(
        List.of("--entrypoint=/bin/tool", "localhost/installed", "--flag", "x"),
        called.subList(called.size() - 4, called.size()));

    var missing = new Tool.Container("localhost/missing", "none", List.of(), null, null, false);
    var error =
        assertThrows(
            IOException.class,
            () -> backend.start(launch(Tool.Backend.PODMAN, "/bin/tool", List.of(), null, missing), NEVER));
    assertTrue(error.getMessage().contains("isn't installed"));
  }

  @Test
  void sshQuotesArgumentsAndPinsHostKeys(@TempDir Path directory) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair hostKey = generator.generateKeyPair();
    KeyPair userKey = generator.generateKeyPair();
    try (SshServer server = SshServer.setUpDefaultServer()) {
      server.setHost("127.0.0.1");
      server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
      server.setPublickeyAuthenticator(
          (user, key, session) -> user.equals(ME) && KeyUtils.compareKeys(key, userKey.getPublic()));
      // Runs the command through a shell, as sshd does
      server.setCommandFactory((channel, command) -> new InvertedShellWrapper(
          new ProcessShell("/bin/sh", "-c", command)));
      server.start();

      try (var out = Files.newOutputStream(directory.resolve(ME + "@127.0.0.1"))) {
        OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(userKey, "", null, out);
      }
      Path knownHosts = directory.resolve("known_hosts");
      String host = "[127.0.0.1]:" + server.getPort() + " ";
      Files.writeString(knownHosts, host + PublicKeyEntry.toString(hostKey.getPublic()) + "\n");
      var config = new TerminaliaProperties.Ssh(knownHosts, directory, Duration.ofSeconds(10));
      List<String> args = new java.util.ArrayList<>(List.of("[%s]\\n"));
      args.addAll(AWKWARD);
      var launch = launch(Tool.Backend.SSH, "/usr/bin/printf", args, "127.0.0.1:" + server.getPort(), null);
      try (var backend = new SshBackend(config)) {
        TerminalProcess process = backend.start(launch, NEVER);
        assertEquals(brackets(AWKWARD).replace("\r", ""), output(process).replace("\r", ""));
        assertEquals(0, process.waitFor());
      }

      Files.writeString(knownHosts, host + PublicKeyEntry.toString(userKey.getPublic()) + "\n");
      try (var backend = new SshBackend(config)) {
        assertThrows(IOException.class, () -> backend.start(launch, NEVER));
      }
      Files.writeString(knownHosts, "");
      try (var backend = new SshBackend(config)) {
        assertThrows(IOException.class, () -> backend.start(launch, NEVER));
      }
    }
  }

  /** Starts, cancels once that blocks, and expects it to fail long before any timeout. */
  private static void assertCancelled(TerminalBackend backend, TerminalBackend.Launch launch) throws Exception {
    Startup startup = new Startup("user");
    assertTrue(startup.queue(() -> {}));
    assertTrue(startup.begin());
    var start = CompletableFuture.supplyAsync(() -> assertThrows(Exception.class, () -> backend.start(launch, startup)));
    Thread.sleep(500);
    assertFalse(start.isDone());
    assertTrue(startup.cancel(TerminationReason.USER_REQUEST));
    start.get(3, TimeUnit.SECONDS);
    // Nor does it begin if it's cancelled already
    assertThrows(IOException.class, () -> backend.start(launch, startup));
  }

  @Test
  void cancelsConnectingToAndAuthenticatingWithAnSshHost(@TempDir Path directory) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    try (var out = Files.newOutputStream(directory.resolve(ME + "@127.0.0.1"))) {
      OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(generator.generateKeyPair(), "", null, out);
    }
    var config = new TerminaliaProperties.Ssh(null, directory, Duration.ofSeconds(60));
    InetAddress local = InetAddress.getLoopbackAddress();
    List<Socket> waiting = new java.util.ArrayList<>();
    try (var backend = new SshBackend(config);
        ServerSocket silent = new ServerSocket(0, 1, local)) {
      var launch = launch(Tool.Backend.SSH, "/bin/true", List.of(), "127.0.0.1:" + silent.getLocalPort(), null);
      // The kernel accepts the connection, but nobody ever answers
      assertCancelled(backend, launch);
      // Once its queue is full, it doesn't even do that
      boolean full = false;
      while (!full && waiting.size() < 20) {
        Socket socket = new Socket();
        waiting.add(socket);
        try {
          socket.connect(silent.getLocalSocketAddress(), 300);
        } catch (SocketTimeoutException e) {
          full = true;
        }
      }
      assertTrue(full);
      assertCancelled(backend, launch);
    } finally {
      for (Socket socket : waiting) {
        socket.close();
      }
    }
  }

  @Test
  void cancelsPodmansCheckAndRunsNothing(@TempDir Path directory) throws Exception {
    Path fake = directory.resolve("podman");
    Path ran = directory.resolve("ran");
    Files.writeString(fake, "#!/bin/sh\n[ \"$1\" = image ] && exec sleep 60\ntouch " + ran + "\n");
    assertTrue(fake.toFile().setExecutable(true));
    var container = new Tool.Container("localhost/installed", "none", List.of(), null, null, false);
    assertCancelled(
        new PodmanBackend(processes(List.of(), true), fake.toString()),
        launch(Tool.Backend.PODMAN, "/bin/tool", List.of(), null, container));
    assertFalse(Files.exists(ran));
  }

  @Test
  void aStartupIsCancelledOnceAndOnlyUntilItsOver() {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    Startup early = new Startup("user");
    assertTrue(early.cancel(TerminationReason.USER_REQUEST));
    assertFalse(early.cancel(TerminationReason.GATEWAY_RESTART));
    assertEquals(0, calls.get());
    assertFalse(early.queue(calls::incrementAndGet));
    assertEquals(1, calls.get());
    assertFalse(early.begin());
    assertEquals(TerminationReason.USER_REQUEST, early.reason());

    Startup queued = new Startup("user");
    assertTrue(queued.queue(calls::incrementAndGet));
    assertTrue(queued.cancel(TerminationReason.USER_DISABLED));
    assertEquals(2, calls.get());
    assertFalse(queued.begin());

    Startup waiting = new Startup("user");
    assertTrue(waiting.queue(() -> {}));
    assertTrue(waiting.cancelUnlessStarting(TerminationReason.GATEWAY_RESTART));
    assertFalse(waiting.begin());

    Startup over = new Startup("user");
    assertTrue(over.queue(calls::incrementAndGet));
    assertTrue(over.begin());
    assertFalse(over.cancelUnlessStarting(TerminationReason.GATEWAY_RESTART));
    assertEquals(null, over.reason());
    over.finish();
    assertFalse(over.cancel(TerminationReason.USER_REQUEST));
    assertEquals(2, calls.get());
  }

  @Test
  void masksValuesHoweverTheyAreSplit() throws Exception {
    Masker masker = new Masker(List.of("sesame-open", "sesame-open-2"));
    String text = "a sesame-open b sesame-open-2 short sesame-ope sesame-opensesame-open";
    String expected = "a **** b **** short sesame-ope ********";
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    for (int size = 1; size <= bytes.length; size++) {
      int step = size;
      // Returns at most step bytes at a time
      InputStream slow =
          new ByteArrayInputStream(bytes) {
            @Override
            public synchronized int read(byte[] target, int offset, int length) {
              return super.read(target, offset, Math.min(step, length));
            }
          };
      try (var masked = new MaskedInputStream(slow, masker, "mask")) {
        assertEquals(expected, new String(masked.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
  }

  /** The limit docs/DESIGN.md describes: output isn't held back for longer than a moment. */
  @Test
  void doesNotMaskAValuePrintedWithAPauseInIt() throws Exception {
    PipedOutputStream tool = new PipedOutputStream();
    try (var masked = new MaskedInputStream(new PipedInputStream(tool), new Masker(List.of("sesame-open")), "mask")) {
      tool.write("sesame".getBytes(StandardCharsets.UTF_8));
      tool.flush();
      // Returns only once the pause was long enough
      assertEquals("sesame", new String(masked.readNBytes(6), StandardCharsets.UTF_8));
      tool.write("-open sesame-open".getBytes(StandardCharsets.UTF_8));
      tool.close();
      assertEquals("-open ****", new String(masked.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void replayBufferKeepsTheLastBytes() {
    ReplayBuffer buffer = new ReplayBuffer(5);
    assertEquals(0, buffer.contents().length);
    StringBuilder all = new StringBuilder();
    for (String part : List.of("ab", "cd", "efghijkl", "", "m", "nopqr", "s")) {
      buffer.append(part.getBytes(StandardCharsets.UTF_8), part.length());
      all.append(part);
      String last = all.substring(Math.max(0, all.length() - 5));
      assertArrayEquals(last.getBytes(StandardCharsets.UTF_8), buffer.contents());
    }
  }

  @Test
  void toolsStartWithoutWhatIsNotSupported() {
    assertEquals(List.of(), LocalProcesses.supported(List.of("/usr/bin/env", "--no-such-option")));
    assertEquals(List.of(), LocalProcesses.supported(List.of("/no/such/env")));
    assertEquals(List.of("/usr/bin/env"), LocalProcesses.supported(List.of("/usr/bin/env")));
  }

  /** A gateway started with nohup ignores hang-ups, and so would its tools. */
  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void toolsHeedHangUpsEvenIfTheGatewayDoesNot() throws Exception {
    for (boolean heeding : new boolean[] {false, true}) {
      List<String> command = new ArrayList<>(List.of("/bin/sh", "-c", "trap '' HUP; exec \"$@\"", "sh"));
      if (heeding) {
        command.addAll(LocalProcesses.HEEDING_HANG_UPS);
      }
      command.addAll(List.of("/bin/grep", "SigIgn", "/proc/self/status"));
      Process process = new ProcessBuilder(command).start();
      String ignored = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      assertEquals(heeding ? 0 : 1, Long.parseUnsignedLong(ignored.substring(ignored.length() - 16), 16) & 1, ignored);
    }
  }

  /** Run by the test below in a process of its own, which ignores hang-ups. */
  static final class HungUp {
    private HungUp() {}

    public static void main(String... args) throws Exception {
      var local = new LocalProcesses(new TerminaliaProperties.Local(List.of(), true, false), null);
      TerminalProcess process =
          local.start(System.getProperty("user.name"), List.of("/bin/cat"), Map.of(), 80, 24, () -> {});
      process.input().write("x\n".getBytes(StandardCharsets.UTF_8));
      process.input().flush();
      // Once from the terminal, and once from the tool, which runs then
      for (int seen = 0; seen < 2; ) {
        if (process.output().read() == 'x') {
          seen++;
        }
      }
      process.hangUp();
      Thread killer =
          new Thread(
              () -> {
                try {
                  Thread.sleep(5000);
                  process.kill();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              });
      killer.setDaemon(true);
      killer.start();
      System.out.println("ended with " + process.waitFor());
      System.exit(0);
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void aGatewayThatIgnoresHangUpsCanStillHangUpItsTools() throws Exception {
    Process gateway =
        new ProcessBuilder(
                "/bin/sh", "-c", "trap '' HUP; exec \"$@\"", "sh",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), HungUp.class.getName())
            .redirectErrorStream(true)
            .start();
    try {
      String output = new String(gateway.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(output.contains("ended with 129"), output);
    } finally {
      gateway.destroyForcibly();
    }
  }
}
