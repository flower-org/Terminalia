package com.terminalia.terminal;

/** The last bytes of a terminal's output, for a client that attaches later. */
final class ReplayBuffer {
  private final byte[] bytes;
  private long written;

  ReplayBuffer(int capacity) {
    bytes = new byte[capacity];
  }

  void append(byte[] data, int length) {
    for (int from = Math.max(0, length - bytes.length); from < length; ) {
      int at = (int) ((written + from) % bytes.length);
      int count = Math.min(length - from, bytes.length - at);
      System.arraycopy(data, from, bytes, at, count);
      from += count;
    }
    written += length;
  }

  byte[] contents() {
    int size = (int) Math.min(written, bytes.length);
    byte[] contents = new byte[size];
    int start = (int) ((written - size) % bytes.length);
    int first = Math.min(size, bytes.length - start);
    System.arraycopy(bytes, start, contents, 0, first);
    System.arraycopy(bytes, 0, contents, first, size - first);
    return contents;
  }
}
