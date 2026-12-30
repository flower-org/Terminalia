package com.terminalia;

import com.flower.mysql.transactions.CommitOutcomeUnknownException;
import com.terminalia.db.Database;
import com.terminalia.db.ImportPlan;
import com.terminalia.db.ToolStore;
import com.terminalia.tool.ImportFile;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import tools.jackson.core.JacksonException;

/**
 * {@code import FILE}: makes users, roles, tools and permissions in the database match the file. With {@code --preview}
 * it only says what that would do, and writes nothing, not even the tables.
 */
final class ImportCommand {
  /** Only the settings: the import runs beside a running gateway, and mustn't start another. */
  @EnableConfigurationProperties(TerminaliaProperties.class)
  static class Settings {}

  private ImportCommand() {}

  static int run(String... args) throws IOException {
    List<String> rest = new ArrayList<>(Arrays.asList(args).subList(1, args.length));
    boolean preview = rest.remove("--preview");
    if (rest.size() != 1) {
      System.err.println("Usage: import FILE [--preview]");
      return 2;
    }
    String name = rest.get(0);
    ImportFile file;
    try {
      file = ImportFile.parse(Files.readString(Path.of(name)));
    } catch (ImportFile.InvalidFileException | JacksonException e) {
      System.err.println(name + " isn't valid; nothing was changed:\n" + e.getMessage());
      return 1;
    }
    try (var context =
            new SpringApplicationBuilder(Settings.class).web(WebApplicationType.NONE).logStartupInfo(false).run();
        Database database = new Database(context.getBean(TerminaliaProperties.class).database(), Runnable::run)) {
      TerminaliaProperties properties = context.getBean(TerminaliaProperties.class);
      if (preview) {
        return preview(
            database, file, properties.identity().admin(), properties.database().createSchema(), System.out,
            System.err);
      }
      try {
        database.prepare(properties.database().createSchema()).join();
      } catch (CompletionException e) {
        System.err.println("Nothing was imported: " + e.getCause());
        return 1;
      }
      return load(database, file, properties.identity().admin(), System.out, System.err);
    }
  }

  /**
   * Says what importing the file would do now, also if the import would refuse it. Writes nothing. Returns the exit
   * code: 1 if the import would refuse the file, or fail.
   *
   * @param create whether an import would create the tables, if there are none
   */
  static int preview(
      Database database, ImportFile file, @Nullable String admin, boolean create, PrintStream out, PrintStream err) {
    ImportFile withAdmin = file.withAdmin(admin);
    Database.Schema schema;
    ToolStore.Preview preview;
    try {
      schema = database.inspect().join();
      preview =
          schema == Database.Schema.EMPTY
              ? new ToolStore.Preview(ImportPlan.ofEmpty(withAdmin), 0, List.of())
              : new ToolStore(database).preview(withAdmin).join();
    } catch (CompletionException e) {
      err.println("Nothing can be previewed: " + e.getCause());
      return 1;
    }
    ImportPlan plan = preview.plan();
    if (plan.verdict() == ImportPlan.Verdict.CURRENT) {
      out.println("Already current: importing it would change nothing. Revision: " + plan.revision());
      return 0;
    }
    String against =
        schema == Database.Schema.EMPTY ? "an empty database" : "revision " + plan.revision();
    out.println("Compared with " + against + ":\n" + preview.report());
    if (plan.verdict() == ImportPlan.Verdict.REFUSED) {
      err.println("The import would refuse it, so nothing would change: " + String.join("\n", plan.problems()));
      return 1;
    }
    if (schema == Database.Schema.EMPTY && !create) {
      err.println(
          "The import would fail: the database is empty, and terminalia.database.create-schema isn't set to create the"
              + " tables");
      return 1;
    }
    out.println(
        "Nothing has been changed. Importing the file would do that"
            + (schema == Database.Schema.EMPTY ? ", after creating the tables" : "")
            + ", unless the configuration changes before");
    return 0;
  }

  /** Returns the exit code: 1 if nothing was changed, 3 if that isn't known. */
  static int load(Database database, ImportFile file, @Nullable String admin, PrintStream out, PrintStream err) {
    try {
      ToolStore.Imported imported = new ToolStore(database).replaceAll(file.withAdmin(admin)).join();
      out.println(
          imported.report() == null
              ? "Already current: nothing was changed. Revision: " + imported.revision()
              : "Imported:\n" + imported.report() + "\nRevision: " + imported.revision());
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
