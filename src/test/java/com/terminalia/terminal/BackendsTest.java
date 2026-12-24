package com.terminalia.terminal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.shell.InvertedShellWrapper;
import org.apache.sshd.server.shell.ProcessShell;
import org.jspecify.annotations.Nullable;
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
        new Tool("t", "t", null, backend, host, ME, executable, args, ENV, container, List.of(), Tool.Recording.OFF);
    return new TerminalBackend.Launch("id-1", tool, args, ENV, 90, 30);
  }

  private static LocalProcesses processes(List<String> launcher, boolean allowed) {
    return new LocalProcesses(new TerminaliaProperties.Local(launcher, allowed));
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
    TerminalProcess process = backend.start(launch(Tool.Backend.LOCAL, "/bin/sh", args, null, null));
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
    TerminalProcess process = backend.start(launch(Tool.Backend.LOCAL, "/bin/sh", List.of("-c", script), null, null));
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
    var process = backend.start(launch(Tool.Backend.PODMAN, "/bin/tool", List.of("--flag", "x"), null, installed));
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
            () -> backend.start(launch(Tool.Backend.PODMAN, "/bin/tool", List.of(), null, missing)));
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
        TerminalProcess process = backend.start(launch);
        assertEquals(brackets(AWKWARD).replace("\r", ""), output(process).replace("\r", ""));
        assertEquals(0, process.waitFor());
      }

      Files.writeString(knownHosts, host + PublicKeyEntry.toString(userKey.getPublic()) + "\n");
      try (var backend = new SshBackend(config)) {
        assertThrows(IOException.class, () -> backend.start(launch));
      }
      Files.writeString(knownHosts, "");
      try (var backend = new SshBackend(config)) {
        assertThrows(IOException.class, () -> backend.start(launch));
      }
    }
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
}
