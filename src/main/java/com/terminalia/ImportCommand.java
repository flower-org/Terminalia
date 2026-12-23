package com.terminalia;

import com.terminalia.db.Database;
import com.terminalia.db.ToolStore;
import com.terminalia.tool.ImportFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import tools.jackson.core.JacksonException;

/** {@code import FILE}: makes users, roles, tools and permissions in the database match the file. */
final class ImportCommand {
  /** Only the settings: the import runs beside a running gateway, and mustn't start another. */
  @EnableConfigurationProperties(TerminaliaProperties.class)
  static class Settings {}

  private ImportCommand() {}

  static int run(String... args) throws IOException {
    if (args.length < 2) {
      System.err.println("Usage: import FILE");
      return 2;
    }
    ImportFile file;
    try {
      file = ImportFile.parse(Files.readString(Path.of(args[1])));
    } catch (ImportFile.InvalidFileException | JacksonException e) {
      System.err.println(args[1] + " isn't valid; nothing was changed:\n" + e.getMessage());
      return 1;
    }
    try (var context =
            new SpringApplicationBuilder(Settings.class).web(WebApplicationType.NONE).logStartupInfo(false).run();
        Database database = new Database(context.getBean(TerminaliaProperties.class).database(), Runnable::run)) {
      if (context.getBean(TerminaliaProperties.class).database().createSchema()) {
        database.createSchema().join();
      }
      System.out.println("Imported " + new ToolStore(database).replaceAll(file).join());
      return 0;
    } catch (CompletionException e) {
      System.err.println("The import failed; nothing was changed: " + e.getCause());
      return 1;
    }
  }
}
