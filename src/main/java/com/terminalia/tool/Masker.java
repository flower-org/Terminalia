package com.terminalia.tool;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/** Replaces sensitive values in what a tool prints. */
public final class Masker {
  /**
   * Of a sensitive value, in characters. Shorter ones would turn up in ordinary output, and masking them there would
   * tell what they are. They're refused, never left unmasked.
   */
  public static final int MIN_LENGTH = 8;

  static final String MASK = "****";
  private static final byte[] MASK_BYTES = MASK.getBytes(StandardCharsets.UTF_8);

  private final List<byte[]> values;
  private final int longest;

  /** Fails for a value shorter than {@link #MIN_LENGTH}: whoever accepts sensitive values has to refuse those. */
  public Masker(Collection<String> sensitive) {
    if (sensitive.stream().anyMatch(v -> v.length() < MIN_LENGTH)) {
      throw new IllegalArgumentException("A sensitive value is too short to mask");
    }
    values =
        sensitive.stream()
            .distinct()
            .map(v -> v.getBytes(StandardCharsets.UTF_8))
            .sorted(Comparator.comparingInt((byte[] v) -> v.length).reversed())
            .toList();
    longest = values.isEmpty() ? 0 : values.get(0).length;
  }

  public boolean isEmpty() {
    return values.isEmpty();
  }

  public String mask(String text) {
    return new String(mask(text.getBytes(StandardCharsets.UTF_8), true).output(), StandardCharsets.UTF_8);
  }

  /** What can be shown, and the bytes to put before the next ones, as a value may start in them. */
  public static final class Masked {
    private final byte[] output;
    private final byte[] rest;

    private Masked(byte[] output, byte[] rest) {
      this.output = output;
      this.rest = rest;
    }

    public byte[] output() {
      return output;
    }

    public byte[] rest() {
      return rest;
    }
  }

  /**
   * How much is kept as the rest never depends on what the bytes are. If it did, a user could guess a value
   * character by character, by typing and watching which are held back.
   */
  public Masked mask(byte[] data, boolean all) {
    int end = all ? data.length : Math.max(0, data.length - Math.max(0, longest - 1));
    ByteArrayOutputStream output = new ByteArrayOutputStream(data.length);
    int at = 0;
    while (at < end) {
      int length = matchAt(data, at);
      if (length == 0) {
        output.write(data[at++]);
      } else {
        output.writeBytes(MASK_BYTES);
        at += length;
      }
    }
    return new Masked(output.toByteArray(), Arrays.copyOfRange(data, at, data.length));
  }

  private int matchAt(byte[] data, int at) {
    for (byte[] value : values) {
      if (data.length - at >= value.length
          && Arrays.equals(data, at, at + value.length, value, 0, value.length)) {
        return value.length;
      }
    }
    return 0;
  }
}
