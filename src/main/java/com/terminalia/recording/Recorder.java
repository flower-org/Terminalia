package com.terminalia.recording;

import com.terminalia.db.Json;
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

/** Writes one terminal's output and resizes as asciicast v2. Safe for use by several threads. */
public final class Recorder {
  private static final int FLUSH_BYTES = 32 * 1024;

  private final EncryptedFile.Writer file;
  private final long startNanos = System.nanoTime();
  private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
  // Output is recorded as text, and a character may be split across reads: its first bytes wait here
  private final CharsetDecoder decoder =
      StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPLACE)
          .onUnmappableCharacter(CodingErrorAction.REPLACE);
  private byte[] undecoded = new byte[0];
  private boolean closed;

  Recorder(EncryptedFile.Writer file, String title, int cols, int rows) throws IOException {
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
    if (closed) {
      return;
    }
    ByteBuffer in = ByteBuffer.allocate(undecoded.length + length).put(undecoded).put(data, 0, length).flip();
    CharBuffer out = CharBuffer.allocate(in.remaining() + 1);
    decoder.decode(in, out, false);
    undecoded = new byte[in.remaining()];
    in.get(undecoded);
    if (out.flip().hasRemaining()) {
      event("o", out.toString());
    }
  }

  public synchronized void resize(int cols, int rows) throws IOException {
    if (!closed) {
      event("r", cols + "x" + rows);
    }
  }

  private void event(String type, String data) throws IOException {
    line(List.of(millis() / 1000.0, type, data));
  }

  private void line(Object value) throws IOException {
    pending.writeBytes((Json.write(value) + "\n").getBytes(StandardCharsets.UTF_8));
    if (pending.size() >= FLUSH_BYTES) {
      flush();
    }
  }

  public synchronized void flush() throws IOException {
    if (pending.size() > 0 && !closed) {
      file.write(pending.toByteArray());
      pending.reset();
    }
  }

  public long millis() {
    return (System.nanoTime() - startNanos) / 1_000_000;
  }

  public synchronized long size() {
    return file.size();
  }

  public synchronized void close() throws IOException {
    if (!closed) {
      try {
        flush();
      } finally {
        closed = true;
        file.close();
      }
    }
  }
}
