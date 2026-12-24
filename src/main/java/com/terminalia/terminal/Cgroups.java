package com.terminalia.terminal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * Linux control groups (v2) for tools, one each, below the gateway's own. What a tool starts is in its group too, however
 * it detaches itself, and the kernel can kill a whole group, whatever account its processes run as.
 *
 * <p>Needs the gateway's group to belong to its account: with systemd, by {@code Delegate=yes} in its unit.
 */
final class Cgroups {
  private static final Logger LOGGER = LogManager.getLogger(Cgroups.class);

  private final Path parent;

  private Cgroups(Path parent) {
    this.parent = parent;
  }

  /** Null if they can't be used here. */
  static @Nullable Cgroups find() {
    try {
      String own =
          Files.readAllLines(Path.of("/proc/self/cgroup")).stream()
              .filter(line -> line.startsWith("0::/"))
              .findFirst()
              .orElseThrow(() -> new IOException("No cgroup v2"))
              .substring("0::/".length());
      Cgroups found = new Cgroups(Path.of("/sys/fs/cgroup").resolve(own));
      // Whether everything needed is permitted is easiest to find out by doing it
      Group group = found.create();
      try {
        Process process = new ProcessBuilder(group.entering(List.of("/bin/sleep", "60"))).start();
        try {
          for (int i = 0; i < 100 && group.isEmpty() && process.isAlive(); i++) {
            Thread.sleep(10);
          }
          group.kill();
          if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 128 + 9) {
            throw new IOException("Processes can't be put into a group and killed there");
          }
        } finally {
          process.destroyForcibly();
        }
      } finally {
        group.remove();
      }
      return found;
    } catch (IOException e) {
      LOGGER.debug("No cgroups", e);
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  Group create() throws IOException {
    return new Group(Files.createDirectory(parent.resolve("terminalia-" + UUID.randomUUID())));
  }

  static final class Group {
    private final Path directory;

    private Group(Path directory) {
      this.directory = directory;
    }

    /** {@code command}, entering this group before it does anything else. */
    List<String> entering(List<String> command) {
      List<String> full = new ArrayList<>();
      full.addAll(List.of("/bin/sh", "-c", "echo 0 > \"$0\" && exec \"$@\"", directory + "/cgroup.procs"));
      full.addAll(command);
      return full;
    }

    boolean isEmpty() throws IOException {
      return Files.readAllLines(directory.resolve("cgroup.events")).contains("populated 0");
    }

    /** Also of groups that were made below it. */
    List<Long> pids() throws IOException {
      List<Long> pids = new ArrayList<>();
      for (Path each : directories()) {
        try {
          Files.readAllLines(each.resolve("cgroup.procs")).forEach(pid -> pids.add(Long.valueOf(pid)));
        } catch (NoSuchFileException e) {
          LOGGER.debug("{} is gone", each);
        }
      }
      return pids;
    }

    /** This one first. */
    private List<Path> directories() throws IOException {
      try (Stream<Path> found = Files.walk(directory)) {
        return found.filter(Files::isDirectory).toList();
      } catch (UncheckedIOException e) {
        throw e.getCause();
      }
    }

    /** Whether something runs in it or below it, or that can't be told. */
    boolean mayRun() {
      try {
        return !isEmpty();
      } catch (NoSuchFileException e) {
        // It can't be removed as long as something runs in it
        return false;
      } catch (IOException e) {
        LOGGER.warn("Couldn't tell whether something runs in {}", directory, e);
        return true;
      }
    }

    /** Kills all of it at once, so that nothing can be started meanwhile. */
    void kill() throws IOException {
      // Not created if it's missing, as it is before Linux 5.14
      Files.write(directory.resolve("cgroup.kill"), new byte[] {'1'}, java.nio.file.StandardOpenOption.WRITE);
    }

    void remove() {
      try {
        List<Path> all = new ArrayList<>(directories());
        Collections.reverse(all);
        for (Path each : all) {
          Files.deleteIfExists(each);
        }
      } catch (NoSuchFileException e) {
        LOGGER.debug("{} is gone", directory);
      } catch (IOException e) {
        LOGGER.warn("Couldn't remove {}", directory, e);
      }
    }
  }
}
