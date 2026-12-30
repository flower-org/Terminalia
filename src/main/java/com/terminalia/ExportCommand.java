package com.terminalia;

import com.terminalia.db.Database;
import com.terminalia.db.Export;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * {@code export FILE}: writes users, roles, tools and permissions as an import file. Only the file's owner can read it,
 * as definitions may have credentials in them.
 */
final class ExportCommand {
  private ExportCommand() {}

  static int run(String... args) throws IOException {
    if (args.length < 2) {
      System.err.println("Usage: export FILE");
      return 2;
    }
    Path file = Path.of(args[1]);
    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      System.err.println(file + " exists already. Nothing was exported");
      return 1;
    }
    try (var context =
            new SpringApplicationBuilder(ImportCommand.Settings.class)
                .web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .run();
        Database database = new Database(context.getBean(TerminaliaProperties.class).database(), Runnable::run)) {
      try {
        database.prepare(false).join();
      } catch (CompletionException e) {
        System.err.println("Nothing was exported: " + e.getCause());
        return 1;
      }
      return export(database, file, System.out, System.err);
    }
  }

  /** Returns the exit code: 1 if nothing was written. */
  static int export(Database database, Path file, PrintStream out, PrintStream err) {
    String yaml;
    try {
      yaml = Export.of(database).join();
    } catch (CompletionException e) {
      Throwable cause = e.getCause();
      err.println(
          "Nothing was exported: "
              + (cause instanceof Export.DamagedException damaged ? damaged.getMessage() : String.valueOf(cause)));
      return 1;
    }
    return write(file, yaml, out, err);
  }

  /** Returns the exit code: 1 if the file wasn't written, whole. */
  static int write(Path file, String yaml, PrintStream out, PrintStream err) {
    byte[] bytes = yaml.getBytes(StandardCharsets.UTF_8);
    @Nullable Object created = null;
    // One open, so that what's written is the file made here: not over a file, or a link, that has appeared since
    try (SeekableByteChannel channel =
        Files.newByteChannel(
            file,
            Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
      created = identity(file);
      ByteBuffer buffer = ByteBuffer.wrap(bytes);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
    } catch (FileAlreadyExistsException e) {
      err.println(file + " exists already. Nothing was exported");
      return 1;
    } catch (IOException e) {
      err.println("Nothing was exported: " + e + ". " + removed(file, created));
      return 1;
    }
    // The top-level key, wherever it is: the export writes format first
    String revision = yaml.lines().filter(line -> line.startsWith("revision: ")).findFirst().orElse("a file");
    out.println("Exported " + revision + " to " + file);
    return 0;
  }

  /** Null if it isn't known, or not there: CREATE_NEW may have failed before making it. */
  private static @Nullable Object identity(Path file) {
    try {
      return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    } catch (IOException e) {
      return null;
    }
  }

  /**
   * What became of the incomplete file. It's deleted only if it still seems to be the one made here; something could
   * replace it between that look and the deletion, so this isn't a guarantee.
   */
  private static String removed(Path file, @Nullable Object created) {
    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      return "There's no " + file;
    }
    if (created == null || !created.equals(identity(file))) {
      return "It can't be told whether " + file + " is the incomplete file, so it was left: check it and delete it";
    }
    try {
      Files.delete(file);
      return "The incomplete " + file + " was deleted";
    } catch (IOException e) {
      return "The incomplete " + file + " couldn't be deleted (" + e + "): delete it";
    }
  }
}
