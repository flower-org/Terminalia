package com.terminalia.recording;

/** For tests outside this package. */
public final class TestReads {
  public static final int MAX = RecordingReads.MAX;

  private TestReads() {}

  /** How many recordings are being read, or wait for the disk. */
  public static int active(RecordingReads reads) {
    return MAX - reads.free.availablePermits();
  }

  /** How many of them aren't open yet. */
  public static int opening(RecordingReads reads) {
    return reads.threads.getActiveCount();
  }
}
