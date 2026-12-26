package com.terminalia.recording;

import com.terminalia.web.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Recordings that are being replayed or downloaded. Their disk may stall, so files are opened on threads of their own,
 * and only {@link #MAX} are read at a time: the web server's threads that send them are far more than that, so there
 * are always some left.
 */
public final class RecordingReads implements AutoCloseable {
  private static final Logger LOGGER = LogManager.getLogger(RecordingReads.class);

  static final int MAX = 32;

  private final Recordings recordings;
  final Semaphore free = new Semaphore(MAX);
  /** One for each that may be read, so none waits for another. */
  final ThreadPoolExecutor threads;

  public RecordingReads(Recordings recordings) {
    this.recordings = recordings;
    threads =
        new ThreadPoolExecutor(
            MAX, MAX, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            body -> {
              Thread thread = new Thread(body, "recording-read");
              // Exiting doesn't wait for the disk
              thread.setDaemon(true);
              return thread;
            });
    threads.allowCoreThreadTimeOut(true);
  }

  /** For one request, which closes it when it's over: whether it was answered, failed, or its client is gone. */
  public Read forRequest() {
    return new Read();
  }

  @Override
  public void close() {
    threads.shutdown();
  }

  public final class Read implements AutoCloseable {
    // Both guarded by this
    private boolean closed;
    private @Nullable InputStream file;

    private Read() {}

    /**
     * Opens the recording, once. This never waits for the disk; reading from the result may.
     *
     * @throws ApiException if too many are being read
     */
    public CompletableFuture<InputStream> open(String id, long sizeBytes) {
      if (!free.tryAcquire()) {
        throw new ApiException(
            HttpStatus.SERVICE_UNAVAILABLE, "busy", "Too many recordings are being read. Please try again later");
      }
      try {
        return CompletableFuture.supplyAsync(() -> opened(id, sizeBytes), threads);
      } catch (RejectedExecutionException e) {
        // Shutting down
        free.release();
        throw e;
      }
    }

    private InputStream opened(String id, long sizeBytes) {
      InputStream in;
      try {
        in = recordings.read(id, sizeBytes);
      } catch (IOException e) {
        free.release();
        throw new UncheckedIOException(e);
      } catch (RuntimeException | Error e) {
        free.release();
        throw e;
      }
      synchronized (this) {
        if (!closed) {
          file = in;
          return in;
        }
      }
      release(in);
      throw new IllegalStateException("The request was over before the recording was open");
    }

    /** Its place is free only once the disk has answered: until then, it holds a thread. */
    @Override
    public void close() {
      InputStream in;
      synchronized (this) {
        closed = true;
        in = file;
        file = null;
      }
      if (in != null) {
        release(in);
      }
    }

    private void release(InputStream in) {
      try {
        in.close();
      } catch (IOException e) {
        LOGGER.warn("Couldn't close a recording that was read", e);
      } finally {
        free.release();
      }
    }
  }
}
