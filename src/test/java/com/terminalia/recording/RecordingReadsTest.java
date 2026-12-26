package com.terminalia.recording;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.web.ApiException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordingReadsTest {
  @TempDir Path directory;
  private RecordingReads reads;
  private final List<RecordingReads.Read> open = new ArrayList<>();
  private final String id = UUID.randomUUID().toString();
  private Path file;
  private byte[] stored;

  @BeforeEach
  void record() throws IOException {
    String key = Base64.getEncoder().encodeToString(new byte[32]);
    var recordings = new Recordings(new TerminaliaProperties.Recordings(directory, key, Duration.ofDays(1)));
    recordings.start(id, recordings.markStorage(), "tool", 80, 24).finish();
    file = directory.resolve(id + ".cast.enc");
    stored = Files.readAllBytes(file);
    reads = new RecordingReads(recordings);
  }

  @AfterEach
  void close() {
    open.forEach(RecordingReads.Read::close);
    reads.close();
  }

  private void open() throws Exception {
    RecordingReads.Read read = reads.forRequest();
    open.add(read);
    read.open(id, stored.length).get(10, TimeUnit.SECONDS);
  }

  private void awaitActive(int count) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (TestReads.active(reads) != count) {
      assertTrue(System.nanoTime() < deadline, TestReads.active(reads) + " are active, not " + count);
      Thread.sleep(10);
    }
  }

  @Test
  void refusesMoreThanItMayReadUntilOneIsClosed() throws Exception {
    for (int i = 0; i < TestReads.MAX; i++) {
      open();
    }
    RecordingReads.Read another = reads.forRequest();
    assertEquals("busy", assertThrows(ApiException.class, () -> another.open(id, stored.length)).code());
    // It had no place that it could give back
    another.close();
    assertEquals(TestReads.MAX, TestReads.active(reads));

    // Only once, even if it's closed twice
    open.get(0).close();
    open.get(0).close();
    assertEquals(TestReads.MAX - 1, TestReads.active(reads));
    open();
  }

  @Test
  void keepsNoPlaceForWhatCannotBeOpened() throws Exception {
    Files.delete(file);
    for (int i = 0; i <= TestReads.MAX; i++) {
      try (RecordingReads.Read read = reads.forRequest()) {
        var opened = read.open(id, stored.length);
        var error = assertThrows(ExecutionException.class, () -> opened.get(10, TimeUnit.SECONDS));
        assertInstanceOf(UncheckedIOException.class, error.getCause());
      }
    }
    assertEquals(0, TestReads.active(reads));
  }

  @Test
  void keepsNoPlaceWhileShuttingDown() {
    reads.close();
    RecordingReads.Read read = reads.forRequest();
    assertThrows(RejectedExecutionException.class, () -> read.open(id, stored.length));
    assertEquals(0, TestReads.active(reads));
  }

  /** As when its client goes. The file is a pipe, so opening it waits until there's a writer. */
  @Test
  void closesWhatIsOpenedOnlyAfterTheRequest() throws Exception {
    Files.delete(file);
    assertEquals(0, new ProcessBuilder("mkfifo", file.toString()).start().waitFor());
    RecordingReads.Read read = reads.forRequest();
    var opened = read.open(id, stored.length);
    read.close();
    // It still has a thread that waits for the disk
    Thread.sleep(200);
    assertEquals(1, TestReads.active(reads));
    assertFalse(opened.isDone());

    try (var pipe = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
      pipe.write(ByteBuffer.wrap(stored));
      awaitActive(0);
      assertThrows(ExecutionException.class, () -> opened.get(10, TimeUnit.SECONDS));
      // Nothing has the other end open any more
      assertThrows(IOException.class, () -> pipe.write(ByteBuffer.wrap(stored)));
    }
  }
}
