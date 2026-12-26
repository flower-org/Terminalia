package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A gateway that has lost its claim to the database exits in time, in a process of its own. */
class GatewayStopTest {
  /** Stands for the gateway: its shutdown takes as long as the argument says. */
  public static final class Main {
    public static void main(String[] args) throws InterruptedException {
      long shutdown = Long.parseLong(args[0]);
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    try {
                      Thread.sleep(shutdown);
                    } catch (InterruptedException e) {
                      // Nothing interrupts it
                    }
                  }));
      GatewayConfig.stop(2000);
      // As the web server's threads would
      Thread.sleep(60_000);
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 60_000})
  void exitsEvenIfShuttingDownHangs(long shutdownMillis) throws Exception {
    Process gateway =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), "" + shutdownMillis)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      assertTrue(gateway.waitFor(20, TimeUnit.SECONDS));
      assertEquals(1, gateway.exitValue());
    } finally {
      gateway.destroyForcibly();
    }
  }
}
