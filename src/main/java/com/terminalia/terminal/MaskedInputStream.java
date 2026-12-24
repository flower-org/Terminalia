package com.terminalia.terminal;

import com.terminalia.tool.Masker;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A tool's output with sensitive values masked, also those split across reads. The last few bytes are held back until
 * more output follows, or none has for a moment. Another thread reads the tool's output: a blocking read can't wait
 * for just a moment.
 */
final class MaskedInputStream extends InputStream {
  private static final long HOLD_MILLIS = 20;
  private static final byte[] END = new byte[0];

  private final Masker masker;
  // Small, so a tool whose output isn't read is still held up
  private final BlockingQueue<byte[]> chunks = new ArrayBlockingQueue<>(4);
  private byte[] held = new byte[0];
  private byte[] ready = new byte[0];
  private int position;
  private boolean ended;

  MaskedInputStream(InputStream in, Masker masker, String name) {
    this.masker = masker;
    Thread thread = new Thread(() -> pump(in), name);
    thread.setDaemon(true);
    thread.start();
  }

  private void pump(InputStream in) {
    byte[] buffer = new byte[16 * 1024];
    try {
      try {
        for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
          if (n > 0) {
            chunks.put(Arrays.copyOf(buffer, n));
          }
        }
      } catch (IOException e) {
        // A PTY's end is an error on some systems
      } finally {
        chunks.put(END);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public int read(byte[] target, int offset, int length) throws IOException {
    if (length == 0) {
      return 0;
    }
    try {
      while (position == ready.length) {
        if (ended) {
          return -1;
        }
        byte[] chunk = held.length == 0 ? chunks.take() : chunks.poll(HOLD_MILLIS, TimeUnit.MILLISECONDS);
        ended = chunk == END;
        byte[] data = held;
        if (chunk != null && chunk.length > 0) {
          data = Arrays.copyOf(held, held.length + chunk.length);
          System.arraycopy(chunk, 0, data, held.length, chunk.length);
        }
        Masker.Masked masked = masker.mask(data, chunk == null || ended);
        ready = masked.output();
        held = masked.rest();
        position = 0;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    int count = Math.min(length, ready.length - position);
    System.arraycopy(ready, position, target, offset, count);
    position += count;
    return count;
  }

  @Override
  public int read() throws IOException {
    byte[] one = new byte[1];
    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
  }
}
