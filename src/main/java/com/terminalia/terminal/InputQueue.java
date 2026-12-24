package com.terminalia.terminal;

/**
 * Input the tool hasn't read yet. It's kept as bytes in one buffer, not as the messages it came in, so its size limits
 * the memory it takes however small they are. What was taken from it is up to who took it.
 */
final class InputQueue {
  static final int MAX_BYTES = 512 * 1024;
  private static final int MIN_BYTES = 1024;

  // Guarded by this. The content begins at start, and goes on at the front once it reaches the end
  private byte[] buffer = new byte[MIN_BYTES];
  private int start;
  private int size;
  private boolean closed;

  /** Adds all of {@code data}, or nothing and returns false if there's no room for it. */
  synchronized boolean offer(byte[] data) {
    if (closed) {
      return true;
    }
    if (data.length > MAX_BYTES - size) {
      return false;
    }
    if (size + data.length > buffer.length) {
      resize(Math.min(MAX_BYTES, Math.max(size + data.length, 2 * buffer.length)));
    }
    int end = (start + size) % buffer.length;
    int first = Math.min(data.length, buffer.length - end);
    System.arraycopy(data, 0, buffer, end, first);
    System.arraycopy(data, first, buffer, 0, data.length - first);
    size += data.length;
    notifyAll();
    return true;
  }

  /** Waits for input, and moves as much as fits to {@code target}. Returns how much, or -1 once it's closed. */
  synchronized int take(byte[] target) throws InterruptedException {
    while (size == 0 && !closed) {
      wait();
    }
    if (closed) {
      return -1;
    }
    int length = Math.min(size, target.length);
    copy(target, length);
    start = (start + length) % buffer.length;
    size -= length;
    if (size == 0 && buffer.length > MIN_BYTES) {
      resize(MIN_BYTES);
    }
    return length;
  }

  private void copy(byte[] target, int length) {
    int first = Math.min(length, buffer.length - start);
    System.arraycopy(buffer, start, target, 0, first);
    System.arraycopy(buffer, 0, target, first, length - first);
  }

  private void resize(int length) {
    byte[] resized = new byte[length];
    copy(resized, size);
    buffer = resized;
    start = 0;
  }

  /** Drops what's left, and takes nothing more. */
  synchronized void close() {
    closed = true;
    buffer = new byte[0];
    start = 0;
    size = 0;
    notifyAll();
  }
}
