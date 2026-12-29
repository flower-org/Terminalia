package com.terminalia;

import java.io.IOException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

// Users come from certificates: without this, Spring Boot would add one with a password
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(TerminaliaProperties.class)
public class TerminaliaApplication {
  public static void main(String[] args) throws IOException {
    if (args.length > 0 && args[0].equals("import")) {
      System.exit(ImportCommand.run(args));
    }
    if (args.length > 0 && args[0].equals("export")) {
      System.exit(ExportCommand.run(args));
    }
    if (args.length > 0 && args[0].equals("upgrade")) {
      System.exit(UpgradeCommand.run(args));
    }
    SpringApplication.run(TerminaliaApplication.class, args);
  }
}
