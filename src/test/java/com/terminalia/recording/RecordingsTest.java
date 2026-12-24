package com.terminalia.recording;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

class RecordingsTest {
  @TempDir Path directory;
  private Recordings recordings;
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
  void keepsCharactersSplitAcrossReadsWhole() throws IOException {
    Recorder recorder = recordings.start(id, "tool", 80, 24);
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
    Recorder recorder = recordings.start(id, "tool", 80, 24);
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
    Recorder recorder = recordings.start(id, "tool", 80, 24);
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
    Recorder recorder = recordings.start(id, "tool", 80, 24);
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
