package com.terminalia.recording;

import com.terminalia.TerminaliaProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** The recordings' files: encrypted, one per recording, named by its id. */
public final class Recordings {
  private final Path directory;
  private final byte[] key;

  public Recordings(TerminaliaProperties.Recordings config) throws IOException {
    if (config.key() == null || config.key().isBlank()) {
      throw new IllegalArgumentException("terminalia.recordings.key is not set: 32 random bytes in Base64");
    }
    key = EncryptedFile.parseKey(config.key());
    directory = config.directory().toAbsolutePath();
    Files.createDirectories(directory);
  }

  private Path path(String id) {
    // Only ever a UUID, so never a path out of the directory
    return directory.resolve(UUID.fromString(id) + ".cast.enc");
  }

  public Recorder start(String id, String title, int cols, int rows) throws IOException {
    return new Recorder(new EncryptedFile.Writer(path(id), key), title, cols, rows);
  }

  public InputStream read(String id) throws IOException {
    return EncryptedFile.read(path(id), key);
  }

  public void delete(String id) throws IOException {
    Files.deleteIfExists(path(id));
  }
}
