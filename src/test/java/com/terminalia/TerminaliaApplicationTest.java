package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Only {@code import} and {@code export} are commands: anything else that isn't a setting is refused before Spring
 * starts, as Spring would ignore it and start the gateway, which may make the tables and takes the lease.
 */
class TerminaliaApplicationTest {
  @TempDir Path dir;

  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private Integer command(String... args) throws Exception {
    return TerminaliaApplication.command(args, new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  @ParameterizedTest
  @ValueSource(strings = {"upgrade", "upgrade --preview", "upgrade --roll-back", "serve", "--server.port=0 upgrade"})
  void refusesWhatIsNotACommandOrASetting(String args) throws Exception {
    assertEquals(2, command(args.split(" ")));
    String said = err.toString(StandardCharsets.UTF_8);
    assertTrue(said.contains("nothing was changed"), said);
    assertTrue(said.contains(TerminaliaApplication.USAGE), said);
    assertEquals(args.contains("upgrade"), said.contains("There's no upgrade command"), said);
  }

  @Test
  void runsTheGatewayWithOnlySettings() throws Exception {
    assertNull(command());
    assertNull(command("--server.port=8443", "--terminalia.database.create-schema=true"));
    assertEquals("", err.toString(StandardCharsets.UTF_8));
  }

  /** The real entry point, in a process of its own, with a database that may be created: it never gets connected to. */
  @ParameterizedTest
  @ValueSource(strings = {"upgrade", "upgrade --preview", "upgrade --roll-back", "serve"})
  void exitsWithoutConnectingToTheDatabase(String args) throws Exception {
    try (ServerSocket database = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Path output = dir.resolve("output.log");
      List<String> command =
          new ArrayList<>(
              List.of(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-cp", System.getProperty("java.class.path"), TerminaliaApplication.class.getName()));
      command.addAll(List.of(args.split(" ")));
      command.addAll(
          List.of(
              "--terminalia.database.hosts=127.0.0.1:" + database.getLocalPort(),
              "--terminalia.database.create-schema=true",
              "--server.port=0"));
      Process process =
          new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
      try {
        assertTrue(process.waitFor(40, TimeUnit.SECONDS), "It's still running");
        String said = Files.readString(output);
        assertEquals(2, process.exitValue(), said);
        assertTrue(said.contains("nothing was changed"), said);
      } finally {
        process.destroyForcibly();
      }
      database.setSoTimeout(1);
      try {
        database.accept().close();
        throw new AssertionError("It connected to the database");
      } catch (SocketTimeoutException expected) {
        // Nobody connected
      }
    }
  }
}
