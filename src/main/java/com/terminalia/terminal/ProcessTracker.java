package com.terminalia.terminal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Finds the processes a tool has started, also after the tool itself has ended: those below one that's known, and those
 * in a session that one of them began. One that detaches itself from both is only found if it was seen before it did, so
 * {@link #observe} should be called often. {@link Cgroups} have no such gap.
 */
final class ProcessTracker {
  /** The start time tells a process from a later one with the same id. */
  private record Seen(long pid, long parent, long session, long started) {}

  private static final long SHARED_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

  // Guarded by the class: all tools share a look at the system's processes that's recent enough
  private static Map<Long, Seen> last = Map.of();
  private static @Nullable Long lastNanos;

  private final long root;
  // Guarded by this
  private Map<Long, Seen> known = new HashMap<>();
  private final Set<Long> sessions = new HashSet<>();
  /** Those of the sessions that nothing was seen in the last time. */
  private Set<Long> empty = new HashSet<>();

  ProcessTracker(long root) {
    Map<Long, Seen> all = processes(0);
    Seen process = all.get(root);
    if (process != null) {
      known.put(root, process);
    }
    // A PTY's process begins a session, whose id is its own. It may not have yet, so update() mustn't drop it
    sessions.add(root);
    this.root = root;
    update(all);
  }

  /** Remembers what's running now. */
  void observe() {
    update(processes(SHARED_NANOS));
  }

  /** Those that run now. */
  synchronized List<Long> running() {
    update(processes(0));
    if (known.isEmpty()) {
      // A look isn't of one moment: a process can end during it, after starting another that's too new to be in it
      update(processes(0));
    }
    return List.copyOf(known.keySet());
  }

  private synchronized void update(Map<Long, Seen> all) {
    Map<Long, Seen> found = new HashMap<>();
    for (Seen process : all.values()) {
      Seen before = known.get(process.pid);
      if ((before != null && before.started == process.started)
          || sessions.contains(process.session)) {
        found.put(process.pid, process);
      }
    }
    boolean more = true;
    while (more) {
      more = false;
      for (Seen process : all.values()) {
        if (!found.containsKey(process.pid)
            && (found.containsKey(process.parent) || sessions.contains(process.session))) {
          found.put(process.pid, process);
          more = true;
        }
        // Not one it's only a member of: just after its start, that can still be the gateway's own
        if (found.containsKey(process.pid) && process.session == process.pid) {
          more |= sessions.add(process.pid);
        }
      }
    }
    known = found;
    // Once a session is empty, its id can be used for another. Twice, for the reason given in running()
    Set<Long> unseen = new HashSet<>(sessions);
    found.values().forEach(p -> unseen.remove(p.session));
    if (found.containsKey(root)) {
      unseen.remove(root);
    }
    Set<Long> still = new HashSet<>(unseen);
    still.retainAll(empty);
    sessions.removeAll(still);
    empty = unseen;
  }

  private static synchronized Map<Long, Seen> processes(long maxAgeNanos) {
    long now = System.nanoTime();
    if (lastNanos == null || now - lastNanos >= maxAgeNanos) {
      last = processes();
      lastNanos = now;
    }
    return last;
  }

  private static Map<Long, Seen> processes() {
    Map<Long, Seen> found = new HashMap<>();
    try (DirectoryStream<Path> directories = Files.newDirectoryStream(Path.of("/proc"), "[0-9]*")) {
      for (Path directory : directories) {
        Seen process = read(directory);
        if (process != null) {
          found.put(process.pid, process);
        }
      }
    } catch (IOException e) {
      // Not Linux: without sessions
      ProcessHandle.allProcesses()
          .forEach(
              p ->
                  found.put(
                      p.pid(),
                      new Seen(
                          p.pid(), p.parent().map(ProcessHandle::pid).orElse(0L), 0,
                          p.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L))));
    }
    return found;
  }

  private static @Nullable Seen read(Path directory) {
    String stat;
    try {
      stat = Files.readString(directory.resolve("stat"), StandardCharsets.ISO_8859_1);
    } catch (IOException e) {
      // It has ended
      return null;
    }
    // "pid (name) state parent group session ...": the name may contain anything
    List<String> fields = new ArrayList<>(List.of(stat.substring(stat.lastIndexOf(')') + 2).split(" ", -1)));
    if (fields.get(0).equals("Z") || fields.get(0).equals("X")) {
      return null;
    }
    return new Seen(
        Long.parseLong(directory.getFileName().toString()), Long.parseLong(fields.get(1)),
        Long.parseLong(fields.get(3)), Long.parseLong(fields.get(19)));
  }
}
