package com.terminalia;

import com.terminalia.db.Audit;
import com.terminalia.db.Database;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.ToolStore;
import com.terminalia.db.UserStore;
import com.terminalia.recording.Recordings;
import com.terminalia.terminal.TerminalManager;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class GatewayConfig {
  /** Continues requests after the database has answered, and starts tools. */
  @Bean(destroyMethod = "shutdown")
  ExecutorService workExecutor() {
    // The queue is unbounded, so the pool has this many threads: its maximum would never be used
    ThreadPoolExecutor executor =
        new ThreadPoolExecutor(32, 32, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }

  @Bean
  Database database(TerminaliaProperties config, ExecutorService workExecutor) {
    Database database = new Database(config.database(), workExecutor);
    if (config.database().createSchema()) {
      database.createSchema().join();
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
  UserStore userStore(Database database) {
    return new UserStore(database);
  }

  @Bean
  TerminalStore terminalStore(Database database) {
    return new TerminalStore(database);
  }

  @Bean
  Recordings recordings(TerminaliaProperties config) throws IOException {
    return new Recordings(config.recordings());
  }

  /**
   * Runs once the web server has its port: a second gateway started by mistake fails before that, and doesn't mark
   * the first one's terminals as terminated.
   */
  @Bean
  ApplicationRunner startTerminals(TerminalManager manager) {
    return args -> manager.start();
  }

  @Bean
  TerminalManager terminalManager(
      TerminaliaProperties config,
      ToolStore tools,
      UserStore users,
      TerminalStore store,
      Audit audit,
      Recordings recordings,
      ExecutorService workExecutor) {
    return new TerminalManager(config, tools, users, store, audit, recordings, workExecutor);
  }
}
