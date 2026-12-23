package com.terminalia.recording;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.db.Json;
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

class RecordingsTest {
  @TempDir Path directory;
  private Recordings recordings;
  private final String id = UUID.randomUUID().toString();

  private Recordings with(int keyByte) throws IOException {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) keyByte);
    return new Recordings(
        new TerminaliaProperties.Recordings(directory, Base64.getEncoder().encodeToString(key), Duration.ofDays(1)));
  }

  @BeforeEach
  void open() throws IOException {
    recordings = with(1);
  }

  private String read() throws IOException {
    try (var in = recordings.read(id)) {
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
    recorder.close();
    List<String> lines = read().lines().toList();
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
    recorder.close();
    Path file;
    try (var files = Files.list(directory)) {
      file = files.findFirst().orElseThrow();
    }
    byte[] stored = Files.readAllBytes(file);
    assertEquals(stored.length, recorder.size());
    assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("secret"));
    assertTrue(read().contains("secret secret"));
    assertThrows(IOException.class, () -> with(2).read(id).readAllBytes());

    // Cut short by a crash: readable up to there
    Files.write(file, Arrays.copyOf(stored, stored.length - 10));
    assertTrue(read().contains("secret"));
    int middle = stored.length / 2;
    stored[middle] = (byte) (stored[middle] ^ 1);
    Files.write(file, stored);
    assertThrows(IOException.class, this::read);
  }
}
