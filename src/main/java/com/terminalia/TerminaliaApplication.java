package com.terminalia;

import java.io.IOException;
import java.io.PrintStream;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

// Users come from certificates: without this, Spring Boot would add one with a password
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(TerminaliaProperties.class)
public class TerminaliaApplication {
  static final String USAGE =
      "Usage: [--setting=value ...] to run the gateway, import FILE [--preview], or export FILE";

  public static void main(String[] args) throws IOException {
    Integer exit = command(args, System.err);
    if (exit != null) {
      System.exit(exit);
    }
    SpringApplication.run(TerminaliaApplication.class, args);
  }

  /**
   * Runs {@code import} or {@code export} and returns its exit code, refuses anything else that isn't a {@code --}
   * setting, or returns null to run the gateway. Spring would ignore such an argument and start the gateway anyway, so
   * it's refused before Spring starts: nothing is read or written.
   */
  static @Nullable Integer command(String[] args, PrintStream err) throws IOException {
    if (args.length > 0 && args[0].equals("import")) {
      return ImportCommand.run(args);
    }
    if (args.length > 0 && args[0].equals("export")) {
      return ExportCommand.run(args);
    }
    for (String arg : args) {
      if (!arg.startsWith("--")) {
        err.println(
            arg.equals("upgrade")
                ? "There's no upgrade command, and nothing was changed. Use a new, empty database and import a"
                    + " configuration file, as README says"
                : "Unknown command or argument " + arg + ": nothing was changed");
        err.println(USAGE);
        return 2;
      }
    }
    return null;
  }
}
