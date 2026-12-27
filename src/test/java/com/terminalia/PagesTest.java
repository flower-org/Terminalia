package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** The real pages and scripts in Firefox, with a simulated gateway: the checks are in test/resources/pages/pages.js. */
class PagesTest {
  private static final Path PAGES = Path.of("src/main/resources/static");
  private static final Path CHECKS = Path.of("src/test/resources/pages");

  /** All that's served, besides the pages. */
  private static final Set<String> FILES =
      Set.of(
          "/index.js", "/terminal.js", "/replay.js", "/replay.html", "/player.js", "/download.js", "/offline.js",
          "/format.js", "/input.js", "/api.js", "/style.css", "/admin.js");
  private static final Set<String> CHECK_FILES = Set.of("/test/harness.js", "/test/pages.js");

  @Test
  void pages(@TempDir Path directory) throws Exception {
    assumeTrue(
        List.of(System.getenv("PATH").split(File.pathSeparator, -1)).stream()
            .anyMatch(path -> Files.isExecutable(Path.of(path, "firefox"))),
        "No firefox");
    CompletableFuture<String> result = new CompletableFuture<>();
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    ExecutorService threads = Executors.newFixedThreadPool(8);
    server.setExecutor(threads);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/test/result")) {
              result.complete(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              exchange.sendResponseHeaders(204, -1);
              return;
            }
            byte[] content = content(path, String.valueOf(exchange.getRequestURI().getQuery()).startsWith("check="));
            // Browsers ignore a style sheet that's sent as something else
            String type = path.endsWith(".js") ? "text/javascript" : path.endsWith(".css") ? "text/css" : "text/html";
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(content.length == 0 ? 404 : 200, content.length == 0 ? -1 : content.length);
            exchange.getResponseBody().write(content);
          }
        });
    server.start();
    Path profile = Files.createDirectory(directory.resolve("profile"));
    Process firefox =
        new ProcessBuilder(
                "firefox", "--headless", "--no-remote", "--profile", profile.toString(),
                "http://127.0.0.1:" + server.getAddress().getPort() + "/test/all.html")
            .redirectErrorStream(true)
            .redirectOutput(directory.resolve("firefox.log").toFile())
            .start();
    try {
      String checked = result.get(60, TimeUnit.SECONDS);
      assertTrue(checked.matches("[1-9]\\d* checks"), checked);
    } finally {
      // It must be gone before its profile can be deleted
      List<ProcessHandle> all = firefox.descendants().toList();
      firefox.destroy();
      if (!firefox.waitFor(10, TimeUnit.SECONDS)) {
        firefox.destroyForcibly().waitFor();
      }
      for (ProcessHandle each : all) {
        each.destroyForcibly();
        each.onExit().get(10, TimeUnit.SECONDS);
      }
      server.stop(0);
      threads.shutdownNow();
    }
  }

  /** Empty if there's no such file. {@code checked} if it's a page that a check runs in. */
  private static byte[] content(String path, boolean checked) throws java.io.IOException {
    if (path.equals("/test/all.html")) {
      return "<!DOCTYPE html><body><script type=module src=/test/harness.js></script>".getBytes(StandardCharsets.UTF_8);
    }
    if (path.equals("/") || path.equals("/admin") || path.startsWith("/terminals/") || path.startsWith("/recordings/")
        || checked) {
      // The harness loads the page's own script, once it has replaced what that needs
      String file =
          path.equals("/")
              ? "index.html"
              : path.equals("/admin") ? "admin.html" : path.startsWith("/terminals/") ? "terminal.html" : "replay.html";
      String page = Files.readString(PAGES.resolve(file));
      return page.replaceAll("<script (?!type=\"module\").*?</script>", "")
          .replaceAll("src=\"/(index|terminal|replay|admin)\\.js\"", "src=\"/test/harness.js\"")
          .getBytes(StandardCharsets.UTF_8);
    }
    if (path.startsWith("/webjars/")) {
      // Without a version, as Spring serves them
      String[] parts = path.substring("/webjars/".length()).split("/", 2);
      Resource[] found =
          new PathMatchingResourcePatternResolver()
              .getResources("classpath*:META-INF/resources/webjars/" + parts[0] + "/*/" + parts[1]);
      return found.length == 0 ? new byte[0] : found[0].getContentAsByteArray();
    }
    if (CHECK_FILES.contains(path)) {
      return Files.readAllBytes(CHECKS.resolve(path.substring("/test/".length())));
    }
    return FILES.contains(path) ? Files.readAllBytes(PAGES.resolve(path.substring(1))) : new byte[0];
  }
}
