package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The file is made by the export, only for its owner, and written in one go: never over another, or through a link. */
class ExportCommandTest {
  private static final String YAML =
      "format: 2\nrevision: 1-87ec6580-4a48-4430-a8dc-7b697df2f592\nusers: []\n😀 é\n";

  @TempDir Path dir;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private int write(Path file) {
    return ExportCommand.write(
        file, YAML, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  @Test
  void writesAFileOnlyItsOwnerCanRead() throws Exception {
    Path file = dir.resolve("export.yaml");
    assertEquals(0, write(file), err.toString(StandardCharsets.UTF_8));
    assertEquals(YAML, Files.readString(file, StandardCharsets.UTF_8));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals(
        "Exported revision: 1-87ec6580-4a48-4430-a8dc-7b697df2f592 to " + file + System.lineSeparator(),
        out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void leavesAFileThatsThereAsItIs() throws Exception {
    Path file = Files.writeString(dir.resolve("export.yaml"), "mine");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertEquals(1, write(file));
    assertEquals("mine", Files.readString(file));
    assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertTrue(err.toString(StandardCharsets.UTF_8).contains("exists already"), err.toString(StandardCharsets.UTF_8));
  }

  /** Even if it leads nowhere yet. */
  @Test
  void writesNothingThroughALink() throws Exception {
    Path target = dir.resolve("target");
    Path link = Files.createSymbolicLink(dir.resolve("export.yaml"), target);
    assertEquals(1, write(link));
    assertTrue(Files.notExists(target));
    assertTrue(Files.isSymbolicLink(link));

    Files.writeString(target, "mine");
    assertEquals(1, write(link));
    assertEquals("mine", Files.readString(target));
  }

  @Test
  void saysSoIfTheFileCantBeMade() {
    Path file = dir.resolve("missing").resolve("export.yaml");
    assertEquals(1, write(file));
    assertTrue(Files.notExists(file, LinkOption.NOFOLLOW_LINKS));
    String said = err.toString(StandardCharsets.UTF_8);
    assertTrue(said.startsWith("Nothing was exported: ") && said.contains("There's no " + file), said);
  }
}
