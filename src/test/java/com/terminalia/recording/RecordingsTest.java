package com.terminalia.recording;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.model.RecordingProblem;
import com.terminalia.api.model.RecordingState;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore.RecordingEnd;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

class RecordingsTest {
  @TempDir Path directory;
  private Recordings recordings;
  private String storage;
  private final String id = UUID.randomUUID().toString();

  private Recordings with(int keyByte) throws IOException {
    return new Recordings(config(keyByte));
  }

  private TerminaliaProperties.Recordings config(int keyByte) {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) keyByte);
    return new TerminaliaProperties.Recordings(directory, Base64.getEncoder().encodeToString(key), Duration.ofDays(1));
  }

  @BeforeEach
  void open() throws IOException {
    recordings = with(1);
    storage = recordings.markStorage();
  }

  private String read() throws IOException {
    return read(recordings.recover(id).sizeBytes());
  }

  private String read(long size) throws IOException {
    try (var in = recordings.read(id, size)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void deletesNothingInAnotherDirectory() throws IOException {
    recordings.start(id, storage, "tool", 80, 24).finish();
    assertEquals(storage, recordings.markStorage());
    assertEquals(storage, with(1).storageId());

    Path marker = directory.resolve("storage-id");
    Path file = directory.resolve(id + ".cast.enc");
    for (String other : List.of("", "damaged", UUID.randomUUID().toString())) {
      Files.writeString(marker, other);
      assertThrows(IOException.class, () -> recordings.delete(id, storage), other);
    }
    Files.delete(marker);
    assertThrows(IOException.class, () -> recordings.delete(id, storage));
    assertTrue(Files.exists(file));

    Files.writeString(marker, storage);
    recordings.delete(id, storage);
    assertFalse(Files.exists(file));
    // It's certain to be gone, so this isn't an error
    recordings.delete(id, storage);
  }

  @Test
  void recordsNothingInAnotherDirectory() throws IOException {
    Path marker = directory.resolve("storage-id");
    for (String other : List.of("", "damaged", UUID.randomUUID().toString())) {
      Files.writeString(marker, other);
      assertThrows(IOException.class, () -> recordings.start(id, storage, "tool", 80, 24), other);
    }
    Files.delete(marker);
    assertNull(recordings.storageId());
    assertThrows(IOException.class, () -> recordings.start(id, storage, "tool", 80, 24));
    // Nor if it isn't known which one is right
    assertThrows(IOException.class, () -> recordings.start(id, null, "tool", 80, 24));
    try (var files = Files.list(directory)) {
      assertEquals(List.of(), files.toList());
    }

    Files.writeString(marker, storage);
    assertEquals(RecordingState.COMPLETE, recordings.start(id, storage, "tool", 80, 24).finish().state());
    assertEquals(
        PosixFilePermissions.fromString("rw-------"),
        Files.getPosixFilePermissions(directory.resolve(id + ".cast.enc")));
  }

  private interface Use {
    void of(Recordings recordings) throws IOException;
  }

  /**
   * Has the disk go while {@code use} runs: the marker is a pipe, so that's just after it has been opened, and before
   * it's read. The disk's content is in "disk" then, and "mounted" is empty. Returns whether {@code use} succeeded.
   */
  private boolean whileTheDiskGoes(Use use) throws Exception {
    Path disk = Files.createDirectory(directory.resolve("disk"));
    Path mounted = Files.createDirectory(directory.resolve("mounted"));
    Path file = directory.resolve(id + ".cast.enc");
    if (Files.exists(file)) {
      Files.move(file, mounted.resolve(file.getFileName()));
    }
    Path marker = mounted.resolve("storage-id");
    assertEquals(0, new ProcessBuilder("mkfifo", marker.toString()).start().waitFor());
    var there = new Recordings(new TerminaliaProperties.Recordings(mounted, config(1).key(), Duration.ofDays(1)));
    var succeeded =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                use.of(there);
                return true;
              } catch (IOException e) {
                return false;
              }
            });
    // Waits until it's opened for reading
    try (var pipe = Files.newOutputStream(marker, StandardOpenOption.WRITE)) {
      Files.move(mounted, disk, StandardCopyOption.REPLACE_EXISTING);
      Files.createDirectory(mounted);
      pipe.write(storage.getBytes(StandardCharsets.UTF_8));
    }
    return succeeded.get(10, TimeUnit.SECONDS);
  }

  @Test
  void noticesThatTheDiskGoesWhileDeleting() throws Exception {
    recordings.start(id, storage, "tool", 80, 24).finish();
    boolean deleted = whileTheDiskGoes(there -> there.delete(id, storage));
    // Either is fine, but not to say that it's deleted while it's still on the disk
    assertEquals(deleted, !Files.exists(directory.resolve("disk").resolve(id + ".cast.enc")));
  }

  @Test
  void neverRecordsBesideTheDiskThatGoes() throws Exception {
    boolean recorded = whileTheDiskGoes(there -> there.start(id, storage, "tool", 80, 24).finish());
    assertEquals(recorded, Files.exists(directory.resolve("disk").resolve(id + ".cast.enc")));
    try (var files = Files.list(directory.resolve("mounted"))) {
      assertEquals(List.of(), files.toList());
    }
  }

  @Test
  void keepsCharactersSplitAcrossReadsWhole() throws IOException {
    Recorder recorder = recordings.start(id, storage, "tool", 80, 24);
    byte[] text = "a€😀z".getBytes(StandardCharsets.UTF_8);
    for (byte b : text) {
      recorder.output(new byte[] {b}, 1);
    }
    recorder.resize(100, 30);
    RecordingEnd end = recorder.finish();
    assertEquals(RecordingState.COMPLETE, end.state());
    assertEquals(end, recordings.recover(id));
    List<String> all = read(end.sizeBytes()).lines().toList();
    JsonNode last = Json.MAPPER.readTree(all.get(all.size() - 1));
    assertEquals("", last.get(2).asString());
    assertEquals(end.durationMillis(), Math.round(last.get(0).asDouble() * 1000));
    List<String> lines = all.subList(0, all.size() - 1);
    assertEquals(80, Json.MAPPER.readTree(lines.get(0)).get("width").asInt());
    StringBuilder output = new StringBuilder();
    lines.subList(1, lines.size() - 1).forEach(l -> output.append(Json.MAPPER.readTree(l).get(2).asString()));
    assertEquals("a€😀z", output.toString());
    assertEquals("100x30", Json.MAPPER.readTree(lines.get(lines.size() - 1)).get(2).asString());
  }

  @Test
  void encryptsAndDetectsChanges() throws IOException {
    Recorder recorder = recordings.start(id, storage, "tool", 80, 24);
    byte[] secret = "secret ".repeat(30_000).getBytes(StandardCharsets.UTF_8);
    recorder.output(secret, secret.length);
    RecordingEnd end = recorder.finish();
    Path file = file();
    byte[] stored = Files.readAllBytes(file);
    assertEquals(stored.length, end.sizeBytes());
    assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("secret"));
    assertTrue(read().contains("secret secret"));

    // With another key nothing can be read, and nothing is changed
    assertThrows(IOException.class, () -> with(2).read(id, end.sizeBytes()).readAllBytes());
    assertThrows(IOException.class, () -> with(2).recover(id));
    assertEquals(end, recordings.recover(id));
    assertArrayEquals(stored, Files.readAllBytes(file));

    // One that was complete doesn't just seem shorter
    Files.write(file, Arrays.copyOf(stored, stored.length - 10));
    assertThrows(IOException.class, () -> read(end.sizeBytes()));
    int middle = stored.length / 2;
    stored[middle] = (byte) (stored[middle] ^ 1);
    Files.write(file, stored);
    assertThrows(IOException.class, () -> read(end.sizeBytes()));
  }

  private Path file() throws IOException {
    try (var files = Files.list(directory)) {
      return files.findFirst().orElseThrow();
    }
  }

  private static void output(Recorder recorder, String text) throws IOException {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    recorder.output(bytes, bytes.length);
  }

  /** Every line of what can be replayed has to be whole: the player can't read half of one. */
  private void assertRecovered(RecordingState state, String output) throws IOException {
    RecordingEnd end = recordings.recover(id);
    assertEquals(state, end.state());
    StringBuilder found = new StringBuilder();
    read(end.sizeBytes()).lines().skip(1).forEach(l -> found.append(Json.MAPPER.readTree(l).get(2).asString()));
    assertEquals(output, found.toString());
  }

  @Test
  void recoversWhatACrashLeft() throws IOException {
    Recorder recorder = recordings.start(id, storage, "tool", 80, 24);
    assertRecovered(RecordingState.INCOMPLETE, "");
    output(recorder, "first");
    recorder.flush();
    byte[] first = Files.readAllBytes(file());
    assertRecovered(RecordingState.INCOMPLETE, "first");
    // Longer than a chunk, so that a crash can leave part of the line
    String longLine = "x".repeat(EncryptedFile.MAX_CHUNK * 2);
    output(recorder, longLine);
    recorder.close();
    byte[] stored = Files.readAllBytes(file());
    assertRecovered(RecordingState.INCOMPLETE, "first" + longLine);

    Files.write(file(), Arrays.copyOf(stored, first.length + EncryptedFile.MAX_CHUNK + 1000));
    assertRecovered(RecordingState.INCOMPLETE, "first");
    // After a power failure a file can end in zeros
    Files.write(file(), Arrays.copyOf(first, first.length + 5000));
    assertRecovered(RecordingState.INCOMPLETE, "first");
    Files.write(file(), new byte[10]);
    assertEquals(RecordingState.FAILED, recordings.recover(id).state());
    Files.write(file(), new byte[1000]);
    assertEquals(new RecordingEnd(RecordingState.FAILED, RecordingProblem.GATEWAY_STOPPED, 0, 0), recordings.recover(id));

    // Not known to have failed: its disk may not be mounted, or the file not be accessible
    Files.write(file(), first);
    Path original = file();
    Path elsewhere = Files.move(original, directory.resolve("elsewhere"));
    assertThrows(IOException.class, () -> recordings.recover(id));
    Files.move(elsewhere, original);
    assertRecovered(RecordingState.INCOMPLETE, "first");
  }

  /** The disk is full from the nth write on, or when it's synced: then the gateway crashes before saving that. */
  @ParameterizedTest
  @CsvSource({
    "2, '', INCOMPLETE",
    "3, first, INCOMPLETE",
    "4, firstsecond, INCOMPLETE",
    "sync1, firstsecond, INCOMPLETE",
    // The marker is there, which it is only if everything before it is on the disk
    "sync2, firstsecond, COMPLETE",
  })
  void isNeverCompleteAfterAnError(String failing, String kept, RecordingState recovered) throws IOException {
    recordings = new Recordings(config(1), file -> new FailingFile(file, failing));
    Recorder recorder = recordings.start(id, storage, "tool", 80, 24);
    int errors = 0;
    for (String text : List.of("first", "second")) {
      output(recorder, text);
      try {
        recorder.flush();
      } catch (IOException e) {
        errors++;
      }
    }
    assertEquals(failing.equals("2") || failing.equals("3") ? 1 : 0, errors);
    RecordingEnd end = recorder.finish();
    assertEquals(RecordingState.INCOMPLETE, end.state());
    assertEquals(RecordingProblem.WRITE_FAILED, end.problem());
    StringBuilder found = new StringBuilder();
    read(end.sizeBytes()).lines().skip(1).forEach(l -> found.append(Json.MAPPER.readTree(l).get(2).asString()));
    assertEquals(kept, found.toString());
    assertRecovered(recovered, kept);
  }
}
