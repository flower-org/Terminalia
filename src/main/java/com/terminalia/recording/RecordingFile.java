package com.terminalia.recording;

import java.io.Closeable;
import java.io.IOException;

/** Where a {@link Recorder} writes. */
public interface RecordingFile extends Closeable {
  void write(byte[] data) throws IOException;

  /** Returns once everything written is on the disk: some errors only show then. */
  void sync() throws IOException;

  /** Of what was written in full. */
  long size();
}
