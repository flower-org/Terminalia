package com.terminalia.recording;

import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore.RecordingEnd;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Writes one terminal's output and resizes as asciicast v2. Safe for use by several threads.
 *
 * <p>The last event of a complete recording is an output of nothing: it holds the duration, and tells after a crash
 * that nothing is missing. It's written only once everything before it is on the disk, so wherever it's found, the
 * recording is complete: even if writing it seemed to fail, and the recording was called incomplete for that. After an error nothing more is written, so there's never a gap in a recording, only a
 * missing end.
 */
public final class Recorder {
  private static final Logger LOGGER = LogManager.getLogger(Recorder.class);

  static final String OUTPUT = "o";
  private static final int FLUSH_BYTES = 32 * 1024;

  private final RecordingFile file;
  private final long startNanos = System.nanoTime();
  private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
  // Output is recorded as text, and a character may be split across reads: its first bytes wait here
  private final CharsetDecoder decoder =
      StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPLACE)
          .onUnmappableCharacter(CodingErrorAction.REPLACE);
  private byte[] undecoded = new byte[0];
  private long lastMillis;
  // What was written in full: this much can be replayed, whatever happens next
  private long writtenBytes;
  private long writtenMillis;
  private boolean failed;
  private boolean closed;

  Recorder(RecordingFile file, String title, int cols, int rows) throws IOException {
    this.file = file;
    Map<String, Object> header = new LinkedHashMap<>();
    header.put("version", 2);
    header.put("width", cols);
    header.put("height", rows);
    header.put("timestamp", Instant.now().getEpochSecond());
    header.put("title", title);
    line(header);
    flush();
  }

  public synchronized void output(byte[] data, int length) throws IOException {
    if (closed || failed) {
      return;
    }
    ByteBuffer in = ByteBuffer.allocate(undecoded.length + length).put(undecoded).put(data, 0, length).flip();
    CharBuffer out = CharBuffer.allocate(in.remaining() + 1);
    decoder.decode(in, out, false);
    undecoded = new byte[in.remaining()];
    in.get(undecoded);
    if (out.flip().hasRemaining()) {
      event(OUTPUT, out.toString());
    }
  }

  public synchronized void resize(int cols, int rows) throws IOException {
    if (!closed && !failed) {
      event("r", cols + "x" + rows);
    }
  }

  private void event(String type, String data) throws IOException {
    lastMillis = (System.nanoTime() - startNanos) / 1_000_000;
    line(List.of(lastMillis / 1000.0, type, data));
  }

  private void line(Object value) throws IOException {
    pending.writeBytes((Json.write(value) + "\n").getBytes(StandardCharsets.UTF_8));
    if (pending.size() >= FLUSH_BYTES) {
      flush();
    }
  }

  /** Fails only once: after that the recording has failed, and nothing more is written. */
  public synchronized void flush() throws IOException {
    if (pending.size() > 0 && !closed && !failed) {
      try {
        file.write(pending.toByteArray());
      } catch (IOException e) {
        failed = true;
        throw e;
      }
      pending.reset();
      writtenBytes = file.size();
      writtenMillis = lastMillis;
    }
  }

  /** Something that belongs in the recording is lost, so it can't become complete any more. */
  public synchronized void fail() {
    try {
      flush();
    } catch (IOException e) {
      LOGGER.error("Couldn't write the last of a recording that failed", e);
    }
    failed = true;
  }

  /** Writes what's left, and tells whether the recording has everything. */
  public synchronized RecordingEnd finish() {
    if (!closed && !failed) {
      try {
        if (undecoded.length > 0) {
          event(OUTPUT, new String(undecoded, StandardCharsets.UTF_8));
        }
        flush();
        file.sync();
        long bytes = writtenBytes;
        long millis = writtenMillis;
        try {
          event(OUTPUT, "");
          flush();
          file.sync();
        } catch (IOException e) {
          writtenBytes = bytes;
          writtenMillis = millis;
          throw e;
        }
      } catch (IOException | RuntimeException e) {
        LOGGER.error("Couldn't finish a recording", e);
        failed = true;
      }
    }
    try {
      close();
    } catch (IOException e) {
      // What was written has been synced, or the recording has failed anyway
      LOGGER.warn("Couldn't close a recording", e);
    }
    return failed
        ? new RecordingEnd(RecordingState.INCOMPLETE, RecordingProblem.WRITE_FAILED, writtenBytes, writtenMillis)
        : new RecordingEnd(RecordingState.COMPLETE, null, writtenBytes, writtenMillis);
  }

  /** Without finishing it. */
  public synchronized void close() throws IOException {
    if (!closed) {
      closed = true;
      file.close();
    }
  }
}
