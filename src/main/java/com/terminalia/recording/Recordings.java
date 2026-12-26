package com.terminalia.recording;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore.RecordingEnd;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** The recordings' files: encrypted, one per recording, named by its id. */
public final class Recordings {
  private static final Logger LOGGER = LogManager.getLogger(Recordings.class);

  /** Tells this directory from an empty one that is there while its disk is not mounted. */
  private static final String MARKER = "storage-id";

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

  /** The directory's own id, or null if it has none: a new one, or not the right one. */
  public @Nullable String storageId() throws IOException {
    return storageId(() -> Files.newByteChannel(directory.resolve(MARKER)));
  }

  private interface Opening {
    ReadableByteChannel open() throws IOException;
  }

  private @Nullable String storageId(Opening marker) throws IOException {
    try (InputStream in = Channels.newInputStream(marker.open())) {
      return UUID.fromString(new String(in.readAllBytes(), StandardCharsets.UTF_8).strip()).toString();
    } catch (NoSuchFileException e) {
      return null;
    } catch (IllegalArgumentException e) {
      throw new IOException(directory.resolve(MARKER) + " is damaged", e);
    }
  }

  /** The directory's own id. It gets one if it has none. */
  public String markStorage() throws IOException {
    String id = storageId();
    if (id == null) {
      id = UUID.randomUUID().toString();
      // Moved there when it's complete, so a crash leaves none rather than a damaged one
      Path written = Files.writeString(directory.resolve(MARKER + ".new"), id + "\n");
      Files.move(written, directory.resolve(MARKER), StandardCopyOption.ATOMIC_MOVE);
    }
    return id;
  }

  /**
   * Deletes a recording that may be old.
   *
   * @param storageId the id of the directory it's in. If this isn't that one, a missing file doesn't mean that it's
   *     deleted: it may be back once the disk is mounted
   * @throws IOException if it may still exist
   */
  public void delete(String id, String storageId) throws IOException {
    try (DirectoryStream<Path> opened = Files.newDirectoryStream(directory)) {
      if (opened instanceof SecureDirectoryStream<Path> same) {
        // Both in the directory that's open, whatever is mounted or unmounted meanwhile
        check(storageId, storageId(() -> same.newByteChannel(Path.of(MARKER), Set.of(StandardOpenOption.READ))));
        try {
          same.deleteFile(path(id).getFileName());
        } catch (NoSuchFileException e) {
          // It's deleted already
        }
        return;
      }
    }
    // Not on Linux
    check(storageId, storageId());
    if (!Files.deleteIfExists(path(id))) {
      check(storageId, storageId());
    }
  }

  private void check(String expected, @Nullable String storageId) throws IOException {
    if (!expected.equals(storageId)) {
      throw new IOException(directory + " isn't the directory with this recording. Its disk may not be mounted");
    }
  }

  /** Deletes the recording of a launch that has just failed. */
  public void discard(String id) throws IOException {
    Files.deleteIfExists(path(id));
  }
}
