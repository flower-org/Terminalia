package com.terminalia;

import com.terminalia.db.Database;
import com.terminalia.db.Upgrade;
import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * {@code upgrade [--preview | --roll-back]}: brings the tables from version 8 to 9, with every gateway stopped. See
 * README. {@code --preview} only reports what it would write; {@code --roll-back} undoes an upgrade that hasn't written
 * its data yet.
 */
final class UpgradeCommand {
  private UpgradeCommand() {}

  static int run(String... args) {
    List<String> options = List.of(args).subList(1, args.length);
    if (options.size() > 1 || (options.size() == 1 && !List.of("--preview", "--roll-back").contains(options.get(0)))) {
      System.err.println("Usage: upgrade [--preview | --roll-back]");
      return 2;
    }
    try (var context =
            new SpringApplicationBuilder(ImportCommand.Settings.class)
                .web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .run();
        Database database = new Database(context.getBean(TerminaliaProperties.class).database(), Runnable::run)) {
      return run(new Upgrade(database, System.out), options.isEmpty() ? "" : options.get(0), System.err);
    }
  }

  /** Returns the exit code: 1 if it stopped. What was done until then stays, and running it again continues. */
  static int run(Upgrade upgrade, String option, PrintStream err) {
    try {
      switch (option) {
        case "--preview" -> upgrade.preview();
        case "--roll-back" -> upgrade.rollBack();
        default -> upgrade.run();
      }
      return 0;
    } catch (Upgrade.StoppedException e) {
      err.println("Stopped: " + e.getMessage());
      return 1;
    } catch (CompletionException e) {
      err.println("Stopped: " + e.getCause() + ". Run it again to continue, once that's fixed");
      return 1;
    }
  }
}
