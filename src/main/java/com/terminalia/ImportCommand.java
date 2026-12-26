package com.terminalia;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.db.Database;
import com.terminalia.db.ToolStore;
import com.terminalia.tool.ImportFile;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;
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
      try {
        database.prepare(context.getBean(TerminaliaProperties.class).database().createSchema()).join();
      } catch (CompletionException e) {
        System.err.println("Nothing was imported: " + e.getCause());
        return 1;
      }
      return load(
          database, file, context.getBean(TerminaliaProperties.class).identity().admin(), System.out, System.err);
    }
  }

  /** Returns the exit code: 1 if nothing was changed, 3 if that isn't known. */
  static int load(Database database, ImportFile file, @Nullable String admin, PrintStream out, PrintStream err) {
    try {
      ToolStore.Imported imported = new ToolStore(database).replaceAll(file.withAdmin(admin)).join();
      out.println(
          imported.summary() == null
              ? "Already current: nothing was changed. Revision: " + imported.revision()
              : "Imported " + imported.summary() + "\nRevision: " + imported.revision());
      return 0;
    } catch (ImportFile.InvalidFileException e) {
      err.println("Nothing was imported: " + e.getMessage());
      return 1;
    } catch (CompletionException e) {
      if (e.getCause() instanceof CommitOutcomeUnknownException) {
        err.println(
            "The connection was lost while the import was being saved, so it may or may not have taken effect."
                + " Import the same file again: that's safe either way. " + e.getCause());
        return 3;
      }
      Object why =
          e.getCause() instanceof ToolStore.RejectedImportException rejected ? rejected.getMessage() : e.getCause();
      err.println("The import failed; nothing was changed: " + why);
      return 1;
    }
  }
}
