package com.terminalia;

import com.terminalia.db.Audit;
import com.terminalia.db.Database;
import com.terminalia.db.GatewayClaim;
import com.terminalia.db.AdminWriter;
import com.terminalia.db.People;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.ToolStore;
import com.terminalia.db.UserStore;
import com.terminalia.recording.RecordingReads;
import com.terminalia.recording.Recordings;
import com.terminalia.terminal.TerminalManager;
import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

@Configuration
public class GatewayConfig {
  private static final Logger LOGGER = LogManager.getLogger(GatewayConfig.class);

  /** Less than there is between a claim's deadline and its expiry, with its renewal interval taken off. */
  private static final long STOP_MILLIS = 20_000;

  /**
   * Continues requests after the database has answered, and ends tools. Its tasks must never wait for the database:
   * see {@link TerminalManager}.
   */
  @Bean(destroyMethod = "shutdown")
  ExecutorService workExecutor() {
    return executor(32);
  }

  /** Starts tools, which may block for long. */
  @Bean(destroyMethod = "shutdown")
  ThreadPoolExecutor launchExecutor() {
    return executor(32);
  }

  private static ThreadPoolExecutor executor(int threads) {
    // The queue is unbounded, so the maximum number of threads would never be used if it were higher
    ThreadPoolExecutor executor =
        new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }

  @Bean
  Database database(TerminaliaProperties config, ExecutorService workExecutor) {
    Database database = new Database(config.database(), workExecutor);
    try {
      database.prepare(config.database().createSchema()).join();
    } catch (CompletionException e) {
      // Spring only closes what it was given, and the open one would keep the process from ending
      database.close();
      throw e;
    }
    return database;
  }

  @Bean
  Audit audit(Database database) {
    return new Audit(database);
  }

  @Bean
  ToolStore toolStore(Database database) {
    return new ToolStore(database);
  }

  @Bean
  UserStore userStore(TerminaliaProperties config, Database database) {
    String admin = config.identity().admin();
    UserStore users = new UserStore(database, admin);
    if (admin != null && users.byIdentity(admin).join().isEmpty()) {
      LOGGER.warn("The admin in the settings, {}, can't sign in yet. Import the tools file with the same setting", admin);
    }
    return users;
  }

  @Bean
  People people(TerminaliaProperties config, Database database) {
    return new People(database, config.identity().admin());
  }
  @Bean
  AdminWriter adminWriter(TerminaliaProperties config, Database database) {
    return new AdminWriter(database, config.identity().admin());
  }

  @Bean
  TerminalStore terminalStore(Database database) {
    return new TerminalStore(database);
  }

  @Bean
  Recordings recordings(TerminaliaProperties config) throws IOException {
    return new Recordings(config.recordings());
  }

  @Bean
  RecordingReads recordingReads(Recordings recordings) {
    return new RecordingReads(recordings);
  }

  /**
   * Only with the claim: a second gateway started by mistake fails here, and doesn't mark the first one's terminals as
   * terminated.
   */
  @Bean
  ApplicationRunner startTerminals(GatewayClaim claim, TerminalManager manager) {
    return args -> {
      claim.take();
      manager.start();
    };
  }

  @Bean
  GatewayClaim gatewayClaim(Database database) {
    return new GatewayClaim(database, "gateway", GatewayClaim.Times.DEFAULT, () -> stop(STOP_MILLIS));
  }

  /** Ends the terminals and exits, before the claim expires: at the latest as if it had crashed. */
  static void stop(long millis) {
    Thread halt =
        new Thread(
            () -> {
              try {
                Thread.sleep(millis);
              } catch (InterruptedException e) {
                // Nothing interrupts it
              }
              Runtime.getRuntime().halt(1);
            },
            "claim-lost-halt");
    halt.setDaemon(true);
    halt.start();
    new Thread(() -> System.exit(1), "claim-lost").start();
  }

  /** Closed before the claim is given back, so that the next gateway finds no terminal running. */
  @Bean
  @DependsOn("gatewayClaim")
  TerminalManager terminalManager(
      TerminaliaProperties config,
      ToolStore tools,
      UserStore users,
      TerminalStore store,
      Audit audit,
      Recordings recordings,
      ExecutorService workExecutor,
      ThreadPoolExecutor launchExecutor) {
    return new TerminalManager(
        config, tools, users, store, audit, recordings, workExecutor, launchExecutor);
  }
}
