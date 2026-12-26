package com.terminalia.terminal;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.db.Audit;
import com.terminalia.db.Audit.Actor;
import com.terminalia.db.Audit.Outcome;
import com.terminalia.db.Database;
import com.terminalia.db.Json;
import com.terminalia.db.Page;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.TerminalStore.NewTerminal;
import com.terminalia.db.TerminalStore.RecordingEnd;
import com.terminalia.db.TerminalStore.TerminalEnd;
import com.terminalia.db.TerminalStore.TerminalRow;
import com.terminalia.db.ToolStore;
import com.terminalia.db.UserStore;
import com.terminalia.recording.Recorder;
import com.terminalia.recording.Recordings;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.Secrets;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.web.ApiException;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Starts, tracks and ends terminals.
 *
 * <p>Tasks on the executors never wait for the database: its results are completed on one of them, so with all of its
 * threads waiting, nothing would ever continue. Starting a tool may block for long, e.g. for an SSH host that doesn't
 * answer, so that has an executor of its own. So has the recordings' disk, which may stall: the timer and the shared
 * executor go on enforcing limits then, so they never touch it.
 */
public final class TerminalManager implements AutoCloseable {
  private static final Logger LOGGER = LogManager.getLogger(TerminalManager.class);

  /** How long a client may have to wait to be told of the end, if the database is slow, and shutting down as well. */
  private static final int SAVE_SECONDS = 5;

  /** How long shutting down waits for the tools it has killed, and for starts that haven't stopped yet. */
  private static final int KILL_SECONDS = 2;

  private final TerminaliaProperties config;
  private final ToolStore tools;
  private final UserStore users;
  private final TerminalStore store;
  final Saves saves;
  private final Audit audit;
  private final Recordings recordings;
  private final Executor executor;
  private final ThreadPoolExecutor launchExecutor;
  private final Secrets secrets;
  final Map<Tool.Backend, TerminalBackend> backends = new EnumMap<>(Tool.Backend.class);
  private final PodmanBackend podman;
  private final SshBackend ssh;
  final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "terminal-timer"));
  /** One thread writes what's recorded, while the other may be deleting what has expired. */
  private final ScheduledThreadPoolExecutor disk =
      new ScheduledThreadPoolExecutor(2, r -> daemon(r, "recordings-disk"));

  /** By id: the running ones, and those that ended a moment ago, for a client that's about to attach. */
  final Map<String, RunningTerminal> terminals = new ConcurrentHashMap<>();

  /**
   * By id: those whose tool doesn't run yet. A start that succeeds is added to the terminals before it's removed here,
   * so looking here first and there second always finds it.
   */
  private final Map<String, Startup> starting = new ConcurrentHashMap<>();

  // Guarded by itself
  private final Map<String, Integer> slots = new HashMap<>();
  /** The id of the directory that the recordings are in. Null if that could not be decided at the start. */
  private volatile @Nullable String recordingStorage;

  private volatile boolean started;
  private volatile boolean closing;
  /** Shutting down has waited long enough: whatever still runs, or starts only now, is killed. */
  private volatile boolean killing;

  public TerminalManager(
      TerminaliaProperties config,
      ToolStore tools,
      UserStore users,
      TerminalStore store,
      Audit audit,
      Recordings recordings,
      Executor executor,
      ThreadPoolExecutor launchExecutor) {
    this.config = config;
    this.tools = tools;
    this.users = users;
    this.store = store;
    this.saves = new Saves(store::ended);
    this.audit = audit;
    this.recordings = recordings;
    this.executor = executor;
    this.launchExecutor = launchExecutor;
    this.secrets = new Secrets(config.secrets().directory());
    LocalProcesses processes = new LocalProcesses(config.local(), cgroups(config.local().requireCgroups()));
    podman = new PodmanBackend(processes, config.podman().executable());
    ssh = new SshBackend(config.ssh());
    backends.put(Tool.Backend.LOCAL, new LocalBackend(processes));
    backends.put(Tool.Backend.PODMAN, podman);
    backends.put(Tool.Backend.SSH, ssh);
  }

  private static @Nullable Cgroups cgroups(boolean required) {
    Cgroups found = Cgroups.find();
    if (found == null) {
      String problem = "Tools can't have cgroups of their own: set Delegate=yes in the gateway's systemd unit";
      if (required) {
        throw new IllegalStateException(problem);
      }
      LOGGER.warn("{}. What a tool starts and detaches at once can outlive it unnoticed", problem);
    }
    return found;
  }

  private static Thread daemon(Runnable body, String name) {
    Thread thread = new Thread(body, name);
    thread.setDaemon(true);
    return thread;
  }

  /** Cleans up after an earlier run, then allows launches and starts enforcing limits. */
  public void start() {
    int leftovers = store.endLeftovers().join();
    if (leftovers > 0) {
      LOGGER.info("Marked {} terminals of an earlier run as terminated", leftovers);
    }
    // Those of this run aren't among them yet. Reading them may take long, so launches don't wait for it
    List<String> unfinished = store.unfinishedRecordings().join();
    tools.podmanAccounts().join().forEach(podman::removeLeftovers);
    findRecordingStorage();
    started = true;
    var unusedRecovery = recoverRecordings(unfinished);
    var unused = timer.scheduleWithFixedDelay(guarded(this::tick), 1, 1, TimeUnit.SECONDS);
    unused = timer.scheduleWithFixedDelay(guarded(this::endThoseOfDisabledUsers), 5, 5, TimeUnit.SECONDS);
    unused = timer.scheduleWithFixedDelay(guarded(this::startDeletingExpiredRecordings), 1, 60, TimeUnit.MINUTES);
    unused = timer.scheduleWithFixedDelay(guarded(this::startEndingUnknown), 5, 5, TimeUnit.MINUTES);
    unused = disk.scheduleWithFixedDelay(guarded(this::flushRecordings), 1, 1, TimeUnit.SECONDS);
  }

  private CompletableFuture<Void> recoverRecordings(List<String> ids) {
    CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
    for (String id : ids) {
      done =
          done.thenComposeAsync(ignored -> recoverRecording(id), launchExecutor)
              .exceptionally(
                  error -> {
                    LOGGER.error("Couldn't recover recording {}", id, error);
                    return null;
                  });
    }
    return done;
  }

  private CompletableFuture<Void> recoverRecording(String id) {
    RecordingEnd end;
    try {
      end = recordings.recover(id);
    } catch (IOException e) {
      LOGGER.error("Recording {} of an earlier run can't be read. The next start of the gateway tries again", id, e);
      return saves.save("that recording " + id + " is unreadable", () -> store.recordingUnreadable(id));
    }
    LOGGER.info("Recording {} of an earlier run is {}", id, end.state());
    return saves.save("the state of recording " + id, () -> store.recordingRecovered(id, end));
  }

  private void startEndingUnknown() {
    var unused = endUnknown();
  }

  /**
   * Ends the rows of terminals that this gateway doesn't have: those whose launch failed because it wasn't known
   * whether they had been saved, but they had. Runs every 5 minutes, and soon after such a launch.
   */
  public CompletableFuture<Void> endUnknown() {
    return store
        .unfinished()
        .thenCompose(
            rows -> {
              CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
              for (TerminalStore.Unfinished row : rows) {
                String id = row.id();
                // A launch is in one of these from before its row exists until its end is saved. They're looked at after
                // the rows were read, and in the order it moves through them, so it's never missed
                if (starting.containsKey(id) || terminals.containsKey(id) || saves.end(id) != null) {
                  continue;
                }
                LOGGER.warn("Terminal {} was saved, but never started", id);
                Audit.Event event =
                    new Audit.Event(
                        Audit.Type.END, Outcome.FAILED, Actor.GATEWAY, id, row.toolId(),
                        "Never started: it wasn't known whether its launch had been saved");
                TerminalEnd end =
                    new TerminalEnd(
                        id, TerminalState.FAILED, null, null, Instant.now(), row.recordingId(),
                        new RecordingEnd(RecordingState.FAILED, RecordingProblem.NOT_STARTED, 0, 0), event);
                done = done.thenCompose(ignored -> saves.saveEnd(end));
              }
              return done;
            })
        .exceptionally(
            error -> {
              LOGGER.warn("Couldn't look for terminals that never started", error);
              return null;
            });
  }

  private void endUnknownSoon() {
    try {
      var unused = timer.schedule(guarded(this::startEndingUnknown), 5, TimeUnit.SECONDS);
    } catch (RejectedExecutionException e) {
      LOGGER.debug("Stopping: the next start ends them", e);
    }
  }

  /** A scheduled task that throws wouldn't run again. */
  private static Runnable guarded(Runnable task) {
    return () -> {
      try {
        task.run();
      } catch (RuntimeException e) {
        LOGGER.error("Scheduled task failed", e);
      }
    };
  }

  public record User(String id, boolean manageTerminals, Actor actor) {}

  /** Starts a tool, if one of the user's permissions allows it. */
  public CompletableFuture<TerminalRow> launch(User user, String toolId, Map<String, ?> params, int cols, int rows) {
    return tools
        .permitted(user.id(), toolId)
        .thenCompose(
            access -> {
              try {
                ToolAccess found = access.orElseThrow(() -> ApiException.denied("You may not run this tool"));
                return launch(user, found, CommandResolver.resolve(found, params, secrets), cols, rows);
              } catch (IOException e) {
                LOGGER.error("Secrets of tool {} can't be read", toolId, e);
                throw startFailed();
              } catch (ApiException e) {
                audit.record(
                    new Audit.Event(Audit.Type.LAUNCH, Outcome.DENIED, user.actor(), null, toolId, e.getMessage()));
                throw e;
              }
            });
  }

  private CompletableFuture<TerminalRow> launch(
      User user, ToolAccess access, CommandResolver.Resolved command, int cols, int rows) {
    Tool tool = access.tool();
    String id = UUID.randomUUID().toString();
    Instant now = Instant.now();
    boolean recorded = tool.recording() != Tool.Recording.OFF;
    List<String> masked = new ArrayList<>();
    if (tool.executable() != null) {
      masked.add(tool.executable());
    }
    masked.addAll(command.maskedArgs());
    String commandText = Json.write(masked);
    NewTerminal terminal =
        new NewTerminal(
            id, user.id(), tool.id(), tool.name(), access.version(), tool.backend().name().toLowerCase(Locale.ROOT),
            tool.host(), commandText, now, recorded ? UUID.randomUUID().toString() : null,
            now.plus(config.recordings().retention()), access.path(), tool.recording() == Tool.Recording.REQUIRED);

    Startup startup = takeSlot(user.id(), id);
    return store
        .insert(terminal, new Audit.Event(Audit.Type.LAUNCH, Outcome.ALLOWED, user.actor(), id, tool.id(), commandText))
        .whenComplete(
            (ignored, error) -> {
              if (error != null) {
                startup.finish();
                starting.remove(id);
                releaseSlot(user.id());
                Throwable cause = error instanceof CompletionException ? error.getCause() : error;
                if (cause instanceof CommitOutcomeUnknownException) {
                  endUnknownSoon();
                }
              }
            })
        .thenCompose(ignored -> queue(startup, terminal, tool, command, cols, rows))
        .thenCompose(
            running ->
                // Written before the threads start, so the row's end can't be written first
                saves.save("the start of terminal " + id, () -> store.started(id, running.recorder() != null))
                    .thenApply(
                        ignored -> {
                          running.start();
                          if (startup.reason() != null) {
                            throw cancelled();
                          }
                          return row(running, running.info.recordingId());
                        }));
  }

  /** Starts it once there's a thread for that, or ends it if it's cancelled while it waits. */
  private CompletableFuture<RunningTerminal> queue(
      Startup startup, NewTerminal info, Tool tool, CommandResolver.Resolved command, int cols, int rows) {
    CompletableFuture<RunningTerminal> result = new CompletableFuture<>();
    Runnable task =
        () -> {
          if (startup.begin()) {
            try {
              result.complete(start(startup, info, tool, command, cols, rows));
            } catch (RuntimeException e) {
              result.completeExceptionally(e);
            }
          }
        };
    boolean queued =
        startup.queue(
            () -> {
              // It holds the command and its secrets, and the limits don't count it any more
              launchExecutor.remove(task);
              releaseSlot(info.userId());
              if (info.recordingId() != null) {
                // It has no file yet, so the disk isn't needed
                forgetRecording(info.recordingId());
              }
              var unused =
                  endCancelled(startup, info)
                      .whenComplete((ignored, error) -> result.completeExceptionally(cancelled()));
            });
    if (queued) {
      launchExecutor.execute(task);
      if (startup.reason() != null) {
        // Cancelled before it was in the queue, perhaps. If a thread has it already, this does nothing
        launchExecutor.remove(task);
      }
    }
    return result;
  }

  /** Saves the end of a start that was cancelled before there was a tool. */
  private CompletableFuture<Void> endCancelled(Startup startup, NewTerminal info) {
    TerminationReason reason = java.util.Objects.requireNonNull(startup.reason());
    Audit.Event event =
        new Audit.Event(
            Audit.Type.END, Outcome.ALLOWED, Actor.GATEWAY, info.id(), info.toolId(),
            reason.getValue() + ", before it started");
    return saves
        .saveEnd(new TerminalEnd(info.id(), TerminalState.TERMINATED, reason, null, Instant.now(), null, null, event))
        // Only now, as shutting down waits for it
        .whenComplete((ignored, error) -> starting.remove(info.id()));
  }

  private static ApiException cancelled() {
    return new ApiException(HttpStatus.CONFLICT, "cancelled", "The terminal was ended while it was starting");
  }

  /**
   * Blocks until the tool has started; its output isn't read yet. The slot and the database row are cleaned up if it
   * fails to.
   */
  private RunningTerminal start(
      Startup startup, NewTerminal info, Tool tool, CommandResolver.Resolved command, int cols, int rows) {
    Recorder recorder = null;
    boolean unrecordable = false;
    String recordingId = info.recordingId();
    try {
      if (recordingId != null) {
        try {
          recorder = recordings.start(recordingId, recordingStorage, tool.name(), cols, rows);
        } catch (IOException e) {
          if (tool.recording() == Tool.Recording.REQUIRED) {
            unrecordable = true;
            throw e;
          }
          LOGGER.error("Terminal {} isn't recorded", info.id(), e);
          deleteFile(recordingId);
          Audit.Event event =
              new Audit.Event(
                  Audit.Type.RECORD, Outcome.FAILED, Actor.GATEWAY, info.id(), tool.id(), "Not recorded: " + e);
          Instant now = Instant.now();
          var unused =
              saves.save(
                  "that terminal " + info.id() + " isn't recorded",
                  () -> store.recordingNotStarted(recordingId, event, now));
        }
      }
      TerminalBackend backend = java.util.Objects.requireNonNull(backends.get(tool.backend()));
      TerminalProcess process = backend.start(
              new TerminalBackend.Launch(info.id(), tool, command.args(), command.env(), cols, rows), startup);
      RunningTerminal running =
          new RunningTerminal(info, process, command.masker(), tool.recording(), recorder, config.terminals().killDelay(),
              this::ended);
      terminals.put(info.id(), running);
      startup.finish();
      starting.remove(info.id());
      TerminationReason cancelled = startup.reason();
      if (cancelled != null) {
        // Too late to not start it, so it ends like any other
        running.terminate(cancelled);
      }
      if (killing) {
        running.kill();
      }
      return running;
    } catch (IOException | RuntimeException e) {
      startup.finish();
      releaseSlot(info.userId());
      if (recordingId != null) {
        discardRecording(recordingId, recorder);
      }
      if (startup.reason() != null) {
        LOGGER.debug("Start of terminal {} was cancelled", info.id());
        var unused = endCancelled(startup, info);
        throw cancelled();
      }
      // The message may quote the command. Its cause isn't logged, as it can't be masked
      String message = command.masker().mask(String.valueOf(e));
      LOGGER.error("Tool {} failed to start: {}", tool.id(), message);
      Audit.Event event =
          new Audit.Event(Audit.Type.END, Outcome.FAILED, Actor.GATEWAY, info.id(), tool.id(), message);
      var unused =
          saves.saveEnd(new TerminalEnd(info.id(), TerminalState.FAILED, null, null, Instant.now(), null, null, event));
      // Only now, so endUnknown() always finds it in one of them
      starting.remove(info.id());
      throw unrecordable ? cannotBeRecorded() : startFailed();
    }
  }

  private static ApiException startFailed() {
    return new ApiException(HttpStatus.BAD_GATEWAY, "start_failed", "The tool could not be started");
  }

  private static ApiException cannotBeRecorded() {
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE, "recording_unavailable",
        "This tool has to be recorded, but recordings can't be saved at the moment. Please tell an administrator");
  }

  /** The row goes only if the file certainly has. Otherwise both expire like those of any other recording. */
  private void discardRecording(String id, @Nullable Recorder recorder) {
    if (recorder != null) {
      try {
        recorder.close();
      } catch (IOException e) {
        LOGGER.warn("Couldn't close recording {}", id, e);
      }
    }
    if (deleteFile(id)) {
      forgetRecording(id);
    } else {
      RecordingEnd nothing = new RecordingEnd(RecordingState.FAILED, RecordingProblem.NOT_STARTED, 0, 0);
      var unused = saves.save("the state of recording " + id, () -> store.recordingEnded(id, nothing));
    }
  }

  private void forgetRecording(String id) {
    var unused = saves.save("that recording " + id + " is gone", () -> store.deleteRecording(id));
  }

  private boolean deleteFile(String recordingId) {
    try {
      recordings.delete(recordingId, recordingStorage);
      return true;
    } catch (IOException e) {
      LOGGER.warn("Couldn't delete recording {}", recordingId, e);
      return false;
    }
  }

  /** Also registers the start, so shutting down either refuses it here or finds it. */
  private Startup takeSlot(String userId, String terminalId) {
    synchronized (slots) {
      if (closing || !started) {
        throw new ApiException(
            HttpStatus.SERVICE_UNAVAILABLE, "not_ready", "The gateway is starting or shutting down");
      }
      int own = slots.getOrDefault(userId, 0);
      int total = slots.values().stream().mapToInt(Integer::intValue).sum();
      if (own >= config.terminals().maxPerUser()) {
        throw new ApiException(
            HttpStatus.TOO_MANY_REQUESTS, "too_many_terminals", "You already have " + own + " terminals running");
      }
      if (total >= config.terminals().maxTotal()) {
        throw new ApiException(
            HttpStatus.TOO_MANY_REQUESTS, "gateway_full", "The gateway is running as many terminals as it can");
      }
      slots.put(userId, own + 1);
      Startup startup = new Startup(userId);
      starting.put(terminalId, startup);
      return startup;
    }
  }

  private void releaseSlot(String userId) {
    synchronized (slots) {
      slots.computeIfPresent(userId, (id, count) -> count == 1 ? null : count - 1);
    }
  }

  private void ended(RunningTerminal terminal) {
    NewTerminal info = terminal.info;
    releaseSlot(info.userId());
    TerminationReason reason = terminal.reason();
    Instant endedAt = java.util.Objects.requireNonNull(terminal.endedAt());
    Audit.Event event =
        new Audit.Event(
            Audit.Type.END, Outcome.ALLOWED, Actor.GATEWAY, info.id(), info.toolId(),
            terminal.describeEnd());
    CompletableFuture<Void> saved =
        saves.saveEnd(
            new TerminalEnd(
                info.id(), terminal.state(), reason, terminal.exitCode(), endedAt, info.recordingId(),
                terminal.recordingEnd(), event));
    // The client is told next, and may ask for the recording at once. This is the terminal's own thread, so it may wait
    try {
      saved.get(SAVE_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      LOGGER.warn("Saving the end of terminal {} takes long", info.id());
    } catch (ExecutionException e) {
      LOGGER.error("Couldn't save the end of terminal {}", info.id(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void tick() {
    saves.tick();
    terminals.values().removeIf(t -> t.isForgotten(config.terminals().detachGrace()));
    // Signals wait for a process, and must not delay the other terminals
    terminals.values().forEach(t -> executor.execute(() -> t.tick(config.terminals())));
  }

  private void flushRecordings() {
    terminals.values().forEach(RunningTerminal::flushRecording);
  }

  private List<RunningTerminal> running() {
    return terminals.values().stream().filter(t -> t.endedAt() == null).toList();
  }

  private void endThoseOfDisabledUsers() {
    Set<String> owners = running().stream().map(t -> t.info.userId()).collect(Collectors.toSet());
    starting.values().forEach(s -> owners.add(s.userId));
    if (owners.isEmpty()) {
      return;
    }
    users
        .disabled(owners)
        .thenAccept(
            disabled -> {
              cancelStarts(s -> disabled.contains(s.userId), TerminationReason.USER_DISABLED);
              running().stream()
                  .filter(t -> disabled.contains(t.info.userId()))
                  .forEach(t -> t.terminate(TerminationReason.USER_DISABLED));
            })
        .exceptionally(
            error -> {
              LOGGER.warn("Couldn't check for disabled users", error);
              return null;
            });
  }

  private void cancelStarts(Predicate<Startup> which, TerminationReason why) {
    List<Startup> startups = starting.values().stream().filter(which).toList();
    // First those in the queue: a thread that an aborted start frees would begin with the next of them
    startups.forEach(s -> s.cancelUnlessStarting(why));
    startups.forEach(s -> s.cancel(why));
  }

  void startDeletingExpiredRecordings() {
    var unused = deleteExpiredRecordings();
  }

  /** The first start decides which directory the recordings are in. */
  private void findRecordingStorage() {
    String storageId = store.recordingStorage().join().orElse(null);
    if (storageId != null) {
      recordingStorage = storageId;
      isRecordingStorage(storageId);
      return;
    }
    try {
      String marked = recordings.markStorage();
      store.setRecordingStorage(marked).join();
      recordingStorage = marked;
    } catch (IOException e) {
      LOGGER.error("The recordings directory can't be marked. Nothing can be recorded until a start can do it", e);
    }
  }

  /** Whether the recordings are there. If not, logs that. */
  private boolean isRecordingStorage(String storageId) {
    try {
      if (storageId.equals(recordings.storageId())) {
        return true;
      }
      LOGGER.error(
          "The recordings directory isn't the one with this database's recordings. Is its disk mounted?"
              + " Until it's back, nothing can be recorded, and recordings don't expire");
    } catch (IOException e) {
      LOGGER.error(
          "The recordings directory can't be read. Until it can, nothing can be recorded, and recordings don't expire",
          e);
    }
    return false;
  }

  /** Deletes what has expired or is marked as deleted, one after the other. Runs every hour. */
  public CompletableFuture<Void> deleteExpiredRecordings() {
    String storageId = recordingStorage;
    if (storageId == null) {
      return CompletableFuture.completedFuture(null);
    }
    return CompletableFuture.supplyAsync(() -> isRecordingStorage(storageId), disk)
        .thenCompose(there -> there ? deleteExpiredRecordings(storageId) : CompletableFuture.completedFuture(null))
        .exceptionally(
            error -> {
              LOGGER.warn("Couldn't look for expired recordings", error);
              return null;
            });
  }

  private CompletableFuture<Void> deleteExpiredRecordings(String storageId) {
    return store
        .deletedWithFiles()
        .thenCompose(ids -> each(ids, id -> deleteRecording(id, storageId, store::fileDeleted)))
        .thenCompose(ignored -> store.expiredRecordings())
        .thenCompose(ids -> each(ids, id -> deleteRecording(id, storageId, store::deleteRecording)));
  }

  private CompletableFuture<Void> each(List<String> ids, Function<String, CompletableFuture<Void>> action) {
    CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
    for (String id : ids) {
      done = done.thenComposeAsync(ignored -> action.apply(id), disk);
    }
    return done;
  }

  /**
   * Deletes the file of a recording that's marked as deleted, and says whether that's done. It may take longer than this,
   * or fail: then the hourly clean-up tries again.
   */
  public CompletableFuture<Boolean> deleteMarkedRecording(String id) {
    return CompletableFuture.supplyAsync(() -> deleteFile(id), disk)
        .thenCompose(
            gone -> gone ? store.fileDeleted(id).thenApply(x -> true) : CompletableFuture.completedFuture(false))
        .exceptionally(
            error -> {
              LOGGER.error("Couldn't save that the file of recording {} is deleted", id, error);
              return false;
            })
        .completeOnTimeout(false, 2, TimeUnit.SECONDS);
  }

  private CompletableFuture<Void> deleteRecording(
      String id, String storageId, Function<String, CompletableFuture<Void>> save) {
    try {
      recordings.delete(id, storageId);
    } catch (IOException e) {
      LOGGER.error("Couldn't delete recording {}", id, e);
      return CompletableFuture.completedFuture(null);
    }
    return save.apply(id)
        .exceptionally(
            error -> {
              LOGGER.error("Couldn't save that recording {} is deleted", id, error);
              return null;
            });
  }

  /** The user's terminal; to those who may manage terminals, anyone's. Otherwise it's as if it didn't exist. */
  public CompletableFuture<TerminalRow> get(User user, String id) {
    return store
        .get(id)
        .thenApply(
            found ->
                found
                    .filter(t -> t.userId().equals(user.id()) || user.manageTerminals())
                    .map(this::current)
                    .orElseThrow(ApiException::notFound));
  }

  public CompletableFuture<Page<TerminalRow>> list(
      User user, Set<TerminalState> states, Page.@Nullable Cursor after, int limit) {
    // The database doesn't know who's attached: the three states of an unfinished terminal are told apart here
    Set<TerminalState> unfinished =
        EnumSet.of(TerminalState.STARTING, TerminalState.RUNNING, TerminalState.DETACHED);
    Set<TerminalState> stored = EnumSet.noneOf(TerminalState.class);
    stored.addAll(states);
    // Nor of ends that couldn't be saved yet
    if (!states.isEmpty() && (saves.hasEnds() || states.stream().anyMatch(unfinished::contains))) {
      stored.addAll(unfinished);
    }
    return store
        .list(user.id(), stored, after, limit)
        .thenApply(
            page ->
                new Page<>(
                    page.items().stream()
                        .map(this::current)
                        .filter(t -> states.isEmpty() || states.contains(t.state()))
                        .toList(),
                    page.next()));
  }

  private TerminalRow current(TerminalRow stored) {
    RunningTerminal running = terminals.get(stored.id());
    if (running != null) {
      return row(running, stored.recordingId());
    }
    Startup startup = starting.get(stored.id());
    TerminationReason cancelled = startup == null ? null : startup.reason();
    if (cancelled != null && stored.endedAt() == null) {
      return new TerminalRow(
          stored.id(), stored.userId(), stored.toolId(), stored.toolName(), stored.state(), cancelled, null,
          stored.createdAt(), null, stored.recordingId(), stored.recorded(), stored.path());
    }
    TerminalEnd end = saves.end(stored.id());
    if (end == null) {
      return stored;
    }
    boolean replayable = end.recording() != null && end.recording().state() != RecordingState.FAILED;
    return new TerminalRow(
        stored.id(), stored.userId(), stored.toolId(), stored.toolName(), end.state(), end.reason(), end.exitCode(),
        stored.createdAt(), Database.utc(end.endedAt()), replayable ? stored.recordingId() : null, stored.recorded(),
        stored.path());
  }

  private static TerminalRow row(RunningTerminal t, @Nullable String recordingId) {
    NewTerminal info = t.info;
    Instant endedAt = t.endedAt();
    return new TerminalRow(
        info.id(), info.userId(), info.toolId(), info.toolName(), t.state(), t.reason(),
        t.exitCode(), Database.utc(info.createdAt()), endedAt == null ? null : Database.utc(endedAt),
        t.recorder() == null ? null : recordingId, t.recorder() != null, info.path());
  }

  /** Asks the terminal to end, also if it's still starting, and returns without waiting for that. */
  public CompletableFuture<TerminalRow> terminate(User user, String id) {
    return get(user, id)
        .thenApplyAsync(
            row -> {
              TerminationReason why =
                  row.userId().equals(user.id()) ? TerminationReason.USER_REQUEST : TerminationReason.ADMIN_REQUEST;
              Startup startup = starting.get(id);
              boolean ends = startup != null && startup.cancel(why);
              if (!ends) {
                RunningTerminal running = terminals.get(id);
                ends = running != null && running.terminate(why);
              }
              if (ends) {
                audit.record(
                    new Audit.Event(Audit.Type.TERMINATE, Outcome.ALLOWED, user.actor(), id, row.toolId(), null));
              }
              return current(row);
            },
            executor);
  }

  /** Attaches to the user's own terminal: not even those who may manage terminals can attach to others'. */
  Optional<RunningTerminal.Attachment> attach(User user, String id, TerminalClient client) {
    RunningTerminal running = terminals.get(id);
    if (running == null || !running.info.userId().equals(user.id())) {
      audit.record(
          new Audit.Event(Audit.Type.ATTACH, Outcome.DENIED, user.actor(), null, null, "terminal " + id));
      return Optional.empty();
    }
    RunningTerminal.Attachment attachment = running.attach(client);
    audit.record(
        new Audit.Event(Audit.Type.ATTACH, Outcome.ALLOWED, user.actor(), id, running.info.toolId(), null));
    return Optional.of(attachment);
  }

  void detached(User user, String id) {
    audit.record(new Audit.Event(Audit.Type.DETACH, Outcome.ALLOWED, user.actor(), id, null, null));
  }

  /** Ends all terminals: asks them to first, and after a moment kills those that are left. */
  @Override
  public void close() throws InterruptedException {
    synchronized (slots) {
      closing = true;
    }
    timer.shutdownNow();
    // Without interrupting it: that would close the file it's writing to
    disk.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    disk.shutdown();
    cancelStarts(s -> true, TerminationReason.GATEWAY_RESTART);
    running().forEach(t -> t.terminate(TerminationReason.GATEWAY_RESTART));
    long deadline = System.nanoTime() + config.terminals().killDelay().toNanos();
    while (!(starting.isEmpty() && running().isEmpty()) && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    // Set first: a tool that starts now is either found here, or finds this
    killing = true;
    running().forEach(RunningTerminal::kill);
    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(KILL_SECONDS);
    while (!(starting.isEmpty() && running().isEmpty()) && System.nanoTime() < deadline) {
      // Again, for those where that failed
      running().forEach(RunningTerminal::kill);
      Thread.sleep(50);
    }
    // The threads of the last ones are about to save them
    Thread.sleep(100);
    saves.finish(SAVE_SECONDS);
    ssh.close();
  }
}
