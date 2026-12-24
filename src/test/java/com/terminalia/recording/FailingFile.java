package com.terminalia.recording;

import java.io.IOException;

/** As on a disk that's full from the nth write on (the 1st is the header), or for "sync1" and "sync2" at that sync. */
public final class FailingFile implements RecordingFile {
  private final RecordingFile file;
  private final String failing;
  private int writes;
  private int syncs;

  public FailingFile(RecordingFile file, String failing) {
    this.file = file;
    this.failing = failing;
  }

  @Override
  public void write(byte[] data) throws IOException {
    writes++;
    if (!failing.startsWith("sync") && writes >= Integer.parseInt(failing)) {
      throw new IOException("No space left on device");
    }
    file.write(data);
  }

  @Override
  public void sync() throws IOException {
    syncs++;
    if (failing.equals("sync" + syncs)) {
      throw new IOException("No space left on device");
    }
    file.sync();
  }

  @Override
  public long size() {
    return file.size();
  }

  @Override
  public void close() throws IOException {
    file.close();
  }
}
