package com.terminalia.recording;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore.RecordingEnd;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tools.jackson.databind.JsonNode;

/** The recordings' files: encrypted, one per recording, named by its id. */
public final class Recordings {
  private static final Logger LOGGER = LogManager.getLogger(Recordings.class);

  private final Path directory;
  private final byte[] key;
  private final UnaryOperator<RecordingFile> wrapper;

  public Recordings(TerminaliaProperties.Recordings config) throws IOException {
    this(config, file -> file);
  }

  /** With a {@code wrapper} for the files that are written, so tests can make them fail. */
  public Recordings(TerminaliaProperties.Recordings config, UnaryOperator<RecordingFile> wrapper) throws IOException {
    this.wrapper = wrapper;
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
    RecordingFile file = wrapper.apply(new EncryptedFile.Writer(path(id), key));
    try {
      return new Recorder(file, title, cols, rows);
    } catch (IOException | RuntimeException e) {
      file.close();
      throw e;
    }
  }

  /** The recording's first {@code sizeBytes}, which is what {@link RecordingEnd} says can be replayed. */
  public InputStream read(String id, long sizeBytes) throws IOException {
    return EncryptedFile.read(path(id), key, sizeBytes);
  }

  /**
   * Finds out how much of a recording that wasn't finished can be replayed. The file isn't changed.
   *
   * @throws IOException if that can't be told now, but maybe later: the key may be wrong, or the file missing because
   *     its disk isn't mounted
   */
  public RecordingEnd recover(String id) throws IOException {
    long bytes = 0;
    byte[] lastLine = new byte[0];
    try (EncryptedFile.Reader in = EncryptedFile.read(path(id), key, EncryptedFile.UNKNOWN_SIZE)) {
      ByteArrayOutputStream unusable = new ByteArrayOutputStream();
      for (byte[] chunk = in.next(); chunk != null; chunk = in.next()) {
        unusable.writeBytes(chunk);
        // Only whole lines can be replayed, and a long one spans chunks
        if (chunk.length > 0 && chunk[chunk.length - 1] == '\n') {
          bytes = in.consumed();
          lastLine = lastLine(unusable.toByteArray());
          unusable.reset();
        }
      }
    } catch (EncryptedFile.DamagedException e) {
      if (e.maybeWrongKey) {
        throw e;
      }
      LOGGER.warn("Recording {} can be read only up to byte {}", id, bytes, e);
    }
    if (bytes == 0) {
      return new RecordingEnd(RecordingState.FAILED, RecordingProblem.GATEWAY_STOPPED, 0, 0);
    }
    JsonNode last = Json.MAPPER.readTree(lastLine);
    // The first line is the header, an object
    long millis = last.isArray() ? Math.round(last.get(0).asDouble() * 1000) : 0;
    boolean complete =
        last.isArray() && last.get(1).asString().equals(Recorder.OUTPUT) && last.get(2).asString().isEmpty();
    return complete
        ? new RecordingEnd(RecordingState.COMPLETE, null, bytes, millis)
        : new RecordingEnd(RecordingState.INCOMPLETE, RecordingProblem.GATEWAY_STOPPED, bytes, millis);
  }

  private static byte[] lastLine(byte[] lines) {
    int start = lines.length - 1;
    while (start > 0 && lines[start - 1] != '\n') {
      start--;
    }
    return Arrays.copyOfRange(lines, start, lines.length);
  }

  public void delete(String id) throws IOException {
    Files.deleteIfExists(path(id));
  }
}
