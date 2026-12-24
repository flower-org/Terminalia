package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Audit;
import com.terminalia.db.Database;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.ToolStore;
import com.terminalia.db.UserStore;
import com.terminalia.recording.Recordings;
import com.terminalia.terminal.TerminalManager;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Tool;
import io.vertx.sqlclient.Tuple;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * The whole gateway, over mTLS, against a real database: {@code TERMINALIA_MYSQL_HOST}, or it's skipped; {@code
 * _DATABASE}, {@code _USER} and {@code _PASSWORD} default to terminalia. The database is one to throw away: the
 * test replaces its users and tools.
 */
@EnabledIfEnvironmentVariable(named = "TERMINALIA_MYSQL_HOST", matches = ".+")
@Timeout(60)
class GatewayIT {
  private static final String TOOLS =
      """
      roles: { staff: {}, admin: { viewRecordings: true, manageTerminals: true } }
      users:
        - { certIdentity: alice@example.com, displayName: Alice, roles: [staff, admin] }
        - { certIdentity: bob@example.com, displayName: Bob, roles: [staff] }
      tools:
        - { id: cat, name: Echo, runAs: "@ME@", executable: /bin/cat }
        - id: script
          runAs: "@ME@"
          executable: /bin/sh
          recording: off
          args: ["-c", "read line; stty size; echo \\"got $line {word}\\"; exit 3"]
          params: { word: { type: enum, values: [one, two] } }
        - { id: flood, runAs: "@ME@", executable: /usr/bin/yes, recording: off }
        - { id: stubborn, runAs: "@ME@", executable: /bin/sh, args: ["-c", "trap '' HUP; echo ready; while :; do sleep 1; done"] }
        - { id: missing, runAs: "@ME@", executable: /no/such/tool }
        - { id: leaky, runAs: "@ME@", executable: /usr/bin/env, env: { API_TOKEN: "{secret:demo-token}" } }
        - { id: login, runAs: "@ME@", executable: /bin/echo, args: ["using {token}"], params: { token: { type: string, sensitive: true } } }
        - { id: secret, runAs: "@ME@", executable: /bin/true }
      permissions:
        - { role: staff, tool: cat }
        - { role: staff, tool: script, constraints: { word: [one] } }
        - { role: staff, tool: flood }
        - { role: staff, tool: stubborn }
        - { role: staff, tool: missing }
        - { role: staff, tool: leaky }
        - { role: staff, tool: login }
        - { role: admin, tool: secret }
      """
          .replace("@ME@", System.getProperty("user.name"));

  @TempDir static Path directory;
  private static ConfigurableApplicationContext context;
  private static String authority;
  private static HttpClient alice;
  private static HttpClient bob;

  private static String env(String name, String fallback) {
    String value = System.getenv("TERMINALIA_MYSQL_" + name);
    return value == null ? fallback : value;
  }

  @BeforeAll
  static void start() throws Exception {
    Path certificates = directory.resolve("dev");
    Process setup = new ProcessBuilder("scripts/dev-setup.sh", certificates.toString()).inheritIO().start();
    assertEquals(0, setup.waitFor());
    List<String> settings =
        new ArrayList<>(
            List.of(
                "server.port=0",
                "terminalia.database.hosts=" + env("HOST", ""),
                "terminalia.database.name=" + env("DATABASE", "terminalia"),
                "terminalia.database.user=" + env("USER", "terminalia"),
                "terminalia.database.password=" + env("PASSWORD", "terminalia"),
                "terminalia.database.create-schema=true",
                "terminalia.local.allow-gateway-account=true",
                "terminalia.terminals.detach-grace=3s",
                "terminalia.terminals.kill-delay=1s",
                "terminalia.terminals.max-per-user=3",
                "terminalia.secrets.directory=" + certificates.resolve("secrets"),
                "terminalia.recordings.directory=" + directory.resolve("recordings"),
                "terminalia.recordings.key=" + Files.readString(certificates.resolve("recordings.key")).strip()));
    Map.of("keystore.certificate", "server.crt", "keystore.private-key", "server.key", "truststore.certificate", "client-ca.crt")
        .forEach((k, v) -> settings.add("spring.ssl.bundle.pem.gateway." + k + "=file:" + certificates.resolve(v)));
    context =
        new SpringApplicationBuilder(TerminaliaApplication.class)
            .run(settings.stream().map(s -> "--" + s).toArray(String[]::new));
    importTools(TOOLS);
    authority = "localhost:" + context.getEnvironment().getProperty("local.server.port");
    alice = client(certificates, "alice");
    bob = client(certificates, "bob");
  }

  @AfterAll
  static void stop() {
    if (context != null) {
      context.close();
    }
  }

  private static void importTools(String yaml) {
    new ToolStore(context.getBean(Database.class)).replaceAll(ImportFile.parse(yaml)).join();
  }

  private static HttpClient client(Path certificates, @Nullable String user) throws Exception {
    KeyStore trusted = KeyStore.getInstance("PKCS12");
    trusted.load(null, null);
    try (var in = Files.newInputStream(certificates.resolve("server-ca.crt"))) {
      trusted.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
    }
    TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(trusted);
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    KeyStore own = KeyStore.getInstance("PKCS12");
    own.load(null, null);
    char[] password = "terminalia".toCharArray();
    if (user != null) {
      try (var in = Files.newInputStream(certificates.resolve(user + ".p12"))) {
        own.load(in, password);
      }
    }
    keys.init(own, password);
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    return HttpClient.newBuilder().sslContext(tls).build();
  }

  private static HttpResponse<String> send(HttpClient client, String method, String path, @Nullable String body, boolean csrf)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("https://" + authority + path))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json");
    if (csrf) {
      String cookie =
          client.send(HttpRequest.newBuilder(URI.create("https://" + authority + "/api/v1/me")).build(), BodyHandlers.ofString())
              .headers().allValues("Set-Cookie").stream()
              .filter(c -> c.startsWith("XSRF-TOKEN=")).findFirst().orElseThrow().split(";", 2)[0];
      request.header("Cookie", cookie).header("X-XSRF-TOKEN", cookie.substring("XSRF-TOKEN=".length()));
    }
    return client.send(request.build(), BodyHandlers.ofString());
  }

  private static JsonNode get(HttpClient client, String path) throws Exception {
    HttpResponse<String> response = send(client, "GET", "/api/v1" + path, null, false);
    assertEquals(200, response.statusCode(), response.body());
    return Json.MAPPER.readTree(response.body());
  }

  private static HttpResponse<String> post(HttpClient client, String tool, String params) throws Exception {
    String body = "{\"toolId\":\"" + tool + "\",\"params\":" + params + ",\"size\":{\"cols\":80,\"rows\":24}}";
    return send(client, "POST", "/api/v1/terminals", body, true);
  }

  private static String launch(HttpClient client, String tool, String params) throws Exception {
    HttpResponse<String> response = post(client, tool, params);
    assertEquals(201, response.statusCode(), response.body());
    return Json.MAPPER.readTree(response.body()).get("id").asString();
  }

  private static void terminate(HttpClient client, String id) throws Exception {
    assertEquals(202, send(client, "DELETE", "/api/v1/terminals/" + id, null, true).statusCode());
  }

  private static String state(String id) {
    try {
      return get(alice, "/terminals/" + id).get("state").asString();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void await(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "Timed out waiting until " + what);
      Thread.sleep(50);
    }
  }

  /** The browser's part. */
  private static final class Browser implements WebSocket.Listener {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final StringBuilder text = new StringBuilder();
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    private final WebSocket socket;

    Browser(HttpClient client, String id) {
      this(client, id, "https://" + authority);
    }

    Browser(HttpClient client, String id, String origin) {
      socket =
          client.newWebSocketBuilder()
              .header("Origin", origin)
              .buildAsync(URI.create("wss://" + authority + "/ws/terminals/" + id), this)
              .join();
    }

    @Override
    public synchronized @Nullable CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
      byte[] part = new byte[data.remaining()];
      data.get(part);
      bytes.writeBytes(part);
      ws.request(1);
      return null;
    }

    @Override
    public synchronized @Nullable CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      text.append(data);
      ws.request(1);
      return null;
    }

    @Override
    public @Nullable CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
      closed.complete(code);
      return null;
    }

    synchronized String output() {
      return bytes.toString(StandardCharsets.UTF_8);
    }

    synchronized int count() {
      return bytes.size();
    }

    synchronized String messages() {
      return text.toString();
    }

    void type(String input) {
      socket.sendBinary(ByteBuffer.wrap(input.getBytes(StandardCharsets.UTF_8)), true).join();
    }

    void control(String json) {
      socket.sendText(json, true).join();
    }

    void leave() {
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
    }

    void expect(String output) throws InterruptedException {
      await("output has " + output, () -> output().contains(output));
    }
  }

  @Test
  void identifiesUsersByCertificate() throws Exception {
    assertEquals("Alice", get(alice, "/me").get("displayName").asString());
    assertEquals("[\"staff\"]", get(bob, "/me").get("roles").toString());
    HttpClient nobody = client(directory.resolve("dev"), null);
    assertThrows(IOException.class, () -> send(nobody, "GET", "/api/v1/me", null, false));
  }

  @Test
  void showsAndRunsOnlyPermittedTools() throws Exception {
    List<String> tools = new ArrayList<>();
    JsonNode items = get(bob, "/tools").get("items");
    items.forEach(t -> tools.add(t.get("id").asString()));
    assertFalse(tools.contains("secret"));
    assertTrue(tools.contains("script"));
    items.forEach(
        t -> {
          if (t.get("id").asString().equals("script")) {
            assertEquals("[\"one\"]", t.get("parameters").get(0).get("allowedValues").toString());
          }
        });
    assertEquals(403, post(bob, "secret", "{}").statusCode());
    assertEquals(403, post(bob, "no-such-tool", "{}").statusCode());
    assertEquals(403, post(bob, "script", "{\"word\":\"two\"}").statusCode());
    HttpResponse<String> invalid = post(bob, "script", "{\"word\":\"three\"}");
    assertEquals(400, invalid.statusCode());
    assertTrue(invalid.body().contains("params.word"), invalid.body());
    assertEquals(400, post(bob, "BAD ID", "{}").statusCode());
    HttpResponse<String> failed = post(bob, "missing", "{}");
    assertEquals(502, failed.statusCode(), failed.body());
  }

  @Test
  void refusesOtherSites() throws Exception {
    String body = "{\"toolId\":\"cat\",\"size\":{\"cols\":80,\"rows\":24}}";
    assertEquals(403, send(alice, "POST", "/api/v1/terminals", body, false).statusCode());
    String id = launch(alice, "cat", "{}");
    assertThrows(RuntimeException.class, () -> new Browser(alice, id, "https://evil.example"));
    terminate(alice, id);
  }

  @Test
  void runsAToolWithInputSizeAndExitCode() throws Exception {
    String id = launch(bob, "script", "{\"word\":\"one\"}");
    assertEquals("DETACHED", state(id));
    Browser browser = new Browser(bob, id);
    await("it's attached", () -> state(id).equals("RUNNING"));
    browser.control("{\"type\":\"resize\",\"cols\":101,\"rows\":33}");
    Thread.sleep(200);
    browser.type("héllo\r");
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertTrue(browser.output().contains("33 101\r\ngot héllo one\r\n"), browser.output());
    assertEquals("{\"type\":\"exit\",\"state\":\"EXITED\",\"exitCode\":3}", browser.messages());
    JsonNode terminal = get(bob, "/terminals/" + id);
    assertEquals("EXITED", terminal.get("state").asString());
    assertEquals(3, terminal.get("exitCode").asInt());

    // One that opens after the end still gets the output
    Browser late = new Browser(bob, id);
    assertEquals(1000, late.closed.get(10, TimeUnit.SECONDS));
    assertTrue(late.output().contains("got héllo one"));
  }

  @Test
  void reconnectsAndKeepsOthersOut() throws Exception {
    String id = launch(bob, "cat", "{}");
    Browser first = new Browser(bob, id);
    first.type("before\r");
    first.expect("before\r\nbefore\r\n");
    first.leave();
    await("it's detached", () -> state(id).equals("DETACHED"));
    Browser second = new Browser(bob, id);
    second.expect("before\r\nbefore\r\n");
    Browser third = new Browser(bob, id);
    assertEquals(4409, second.closed.get(10, TimeUnit.SECONDS));
    third.type("after\r");
    third.expect("after\r\nafter\r\n");

    // Alice may end it, but not watch it. Bob knows nothing of Alice's
    assertEquals(4404, new Browser(alice, id).closed.get(10, TimeUnit.SECONDS));
    String hers = launch(alice, "cat", "{}");
    assertEquals(404, send(bob, "GET", "/api/v1/terminals/" + hers, null, false).statusCode());
    assertEquals(404, send(bob, "DELETE", "/api/v1/terminals/" + hers, null, true).statusCode());
    terminate(alice, hers);
    terminate(alice, id);
    assertEquals(1000, third.closed.get(10, TimeUnit.SECONDS));
    assertEquals("ADMIN_REQUEST", get(bob, "/terminals/" + id).get("terminationReason").asString());
  }

  @Test
  void recordsForReplay() throws Exception {
    String id = launch(bob, "cat", "{}");
    Browser browser = new Browser(bob, id);
    browser.type("recorded\r");
    browser.expect("recorded\r\nrecorded\r\n");
    String recording = get(bob, "/terminals/" + id).get("recordingId").asString();
    String content = "/api/v1/recordings/" + recording + "/content";
    assertEquals(409, send(bob, "GET", content, null, false).statusCode());
    browser.type("\u0004");
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    HttpResponse<String> replay = send(bob, "GET", content, null, false);
    assertEquals(200, replay.statusCode(), replay.body());
    assertEquals("application/x-asciicast", replay.headers().firstValue("Content-Type").orElseThrow());
    assertTrue(replay.body().contains("recorded\\r\\n"), replay.body());

    String bobId = get(bob, "/me").get("id").asString();
    assertTrue(get(alice, "/recordings?userId=" + bobId).toString().contains(recording));
    String hers = launch(alice, "cat", "{}");
    String her = get(alice, "/terminals/" + hers).get("recordingId").asString();
    terminate(alice, hers);
    assertEquals(404, send(bob, "GET", "/api/v1/recordings/" + her + "/content", null, false).statusCode());
    assertFalse(get(bob, "/recordings").toString().contains(her));
  }

  @Test
  void masksSecretsInOutputAndRecordings() throws Exception {
    String secret = Files.readString(directory.resolve("dev/secrets/demo-token")).strip();
    String id = launch(bob, "leaky", "{}");
    Browser browser = new Browser(bob, id);
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertTrue(browser.output().contains("API_TOKEN=****\r\n"), browser.output());
    assertFalse(browser.output().contains(secret));
    String recording = get(bob, "/terminals/" + id).get("recordingId").asString();
    String replay = send(bob, "GET", "/api/v1/recordings/" + recording + "/content", null, false).body();
    assertTrue(replay.contains("API_TOKEN=****"), replay);
    assertFalse(replay.contains(secret));
  }

  @Test
  void masksSensitiveParametersAndRefusesShortOnes() throws Exception {
    HttpResponse<String> tooShort = post(bob, "login", "{\"token\":\"1234567\"}");
    assertEquals(400, tooShort.statusCode());
    assertTrue(tooShort.body().contains("at least 8 characters"), tooShort.body());
    assertFalse(tooShort.body().contains("1234567"));

    String id = launch(bob, "login", "{\"token\":\"12345678\"}");
    Browser browser = new Browser(bob, id);
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertEquals("using ****\r\n", browser.output());
    String recording = get(bob, "/terminals/" + id).get("recordingId").asString();
    String replay = send(bob, "GET", "/api/v1/recordings/" + recording + "/content", null, false).body();
    assertTrue(replay.contains("using ****"), replay);
    assertFalse(replay.contains("12345678"));
    List<String> stored = context.getBean(Database.class)
        .read(c -> c.preparedQuery(
                "SELECT command FROM terminals WHERE id = ? UNION ALL SELECT details FROM audit_events WHERE terminal_id = ?")
            .execute(Tuple.of(id, id)))
        .thenApply(rows -> {
          List<String> texts = new ArrayList<>();
          rows.forEach(row -> texts.add(String.valueOf(row.getString(0))));
          return texts;
        })
        .get(10, TimeUnit.SECONDS);
    assertTrue(stored.contains("[\"/bin/echo\",\"using ****\"]"), stored.toString());
    assertFalse(stored.toString().contains("12345678"));
  }

  /** Tools the import refuses now, stored as an older version of it would have. */
  @Test
  void neitherOffersNorRunsStoredToolsThatWouldShowSensitiveValues() throws Exception {
    Tool login =
        ImportFile.parse(TOOLS).tools().stream().filter(t -> t.id().equals("login")).findFirst().orElseThrow();
    String good = Json.write(login);
    String limits = "{\"token\":{\"values\":[\"dummy-value\"]}}";
    Map<String, List<String>> stored =
        Map.of(
            "old-default", List.of(good.replace("\"defaultValue\":null", "\"defaultValue\":\"dummy-value\""), "{}"),
            "old-enum",
                List.of(
                    good.replace("\"type\":\"STRING\"", "\"type\":\"ENUM\"")
                        .replace("\"values\":[]", "\"values\":[\"dummy-value\"]"),
                    "{}"),
            "old-limit", List.of(good, limits),
            "old-good", List.of(good, "{}"));
    Database database = context.getBean(Database.class);
    try {
      for (var tool : stored.entrySet()) {
        String definition = tool.getValue().get(0).replace("\"id\":\"login\"", "\"id\":\"" + tool.getKey() + "\"");
        assertEquals(tool.getKey().matches("old-(default|enum)"), definition.contains("dummy-value"));
        database
            .transaction(
                c ->
                    c.preparedQuery(
                            "INSERT INTO tools (id, name, enabled, version, definition, updated_at)"
                                + " VALUES (?, 'Old', 1, 1, ?, NOW(3)) ON DUPLICATE KEY UPDATE enabled = 1")
                        .execute(Tuple.of(tool.getKey(), definition))
                        .compose(
                            ignored ->
                                c.preparedQuery(
                                        "INSERT INTO tool_permissions (role_id, tool_id, constraints) VALUES ('staff', ?, ?)")
                                    .execute(Tuple.of(tool.getKey(), tool.getValue().get(1)))))
            .get(10, TimeUnit.SECONDS);
      }
      String offered = get(bob, "/tools").toString();
      assertFalse(offered.contains("dummy-value"), offered);
      assertTrue(offered.contains("old-good"), offered);
      for (String id : List.of("old-default", "old-enum", "old-limit")) {
        assertFalse(offered.contains(id), offered);
        for (String params : List.of("{}", "{\"token\":\"another-value\"}", "{\"token\":\"dummy-value\"}")) {
          HttpResponse<String> response = post(bob, id, params);
          assertEquals(403, response.statusCode(), response.body());
          assertFalse(response.body().contains("dummy-value"));
        }
      }
    } finally {
      importTools(TOOLS);
    }
  }

  @Test
  void listsInPages() throws Exception {
    for (int i = 0; i < 3; i++) {
      terminate(alice, launch(alice, "cat", "{}"));
    }
    JsonNode first = get(alice, "/terminals?limit=2");
    assertEquals(2, first.get("items").size());
    JsonNode second = get(alice, "/terminals?limit=2&cursor=" + first.get("nextCursor").asString());
    assertNotEquals(
        first.get("items").get(1).get("id").asString(), second.get("items").get(0).get("id").asString());
    assertEquals(400, send(alice, "GET", "/api/v1/terminals?cursor=nonsense", null, false).statusCode());
    assertEquals(400, send(alice, "GET", "/api/v1/terminals?limit=0", null, false).statusCode());
  }

  @Test
  void stopsReadingWhenTheBrowserFallsBehind() throws Exception {
    String id = launch(alice, "flood", "{}");
    Browser browser = new Browser(alice, id);
    await("it stalls", () -> browser.count() > 500_000);
    Thread.sleep(500);
    int stalled = browser.count();
    Thread.sleep(500);
    assertEquals(stalled, browser.count());
    assertTrue(stalled < 1_000_000, "sent " + stalled);
    browser.control("{\"type\":\"ack\",\"bytes\":" + stalled + "}");
    await("it goes on", () -> browser.count() > stalled + 100_000);
    terminate(alice, id);
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
  }

  @Test
  void killsWhatIgnoresHangingUpAndEndsAbandonedOnes() throws Exception {
    String id = launch(bob, "stubborn", "{}");
    Browser browser = new Browser(bob, id);
    browser.expect("ready");
    terminate(bob, id);
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertEquals("USER_REQUEST", get(bob, "/terminals/" + id).get("terminationReason").asString());

    String abandoned = launch(bob, "cat", "{}");
    await("it's ended", () -> state(abandoned).equals("TERMINATED"));
    assertEquals("DETACH_TIMEOUT", get(bob, "/terminals/" + abandoned).get("terminationReason").asString());
  }

  @Test
  void limitsTerminalsPerUserAndEndsThoseOfDisabledUsers() throws Exception {
    List<Browser> browsers = new ArrayList<>();
    String last = "";
    for (int i = 0; i < 3; i++) {
      last = launch(bob, "cat", "{}");
      browsers.add(new Browser(bob, last));
    }
    assertEquals(429, post(bob, "cat", "{}").statusCode());
    try {
      importTools(TOOLS.replace("displayName: Bob,", "displayName: Bob, enabled: false,"));
      assertEquals(403, send(bob, "GET", "/api/v1/me", null, false).statusCode());
      for (Browser browser : browsers) {
        assertEquals(1000, browser.closed.get(15, TimeUnit.SECONDS));
      }
      assertEquals("USER_DISABLED", get(alice, "/terminals/" + last).get("terminationReason").asString());
    } finally {
      importTools(TOOLS);
    }
    assertEquals(200, send(bob, "GET", "/api/v1/me", null, false).statusCode());
  }

  /**
   * With one worker, anything that makes a worker wait for the database stops everything: the database's answer
   * needs a worker too.
   */
  @Test
  void neverMakesAWorkerWaitForTheDatabase() throws Exception {
    TerminaliaProperties c = context.getBean(TerminaliaProperties.class);
    var expiring = new TerminaliaProperties.Recordings(c.recordings().directory(), c.recordings().key(), Duration.ZERO);
    var config =
        new TerminaliaProperties(
            c.identity(), c.database(), c.terminals(), c.local(), c.ssh(), c.podman(), c.secrets(), expiring);
    String userId = get(bob, "/me").get("id").asString();
    var user = new TerminalManager.User(userId, false, new Audit.Actor(userId, null, null));
    ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
      Thread thread = new Thread(r, "only-worker");
      thread.setDaemon(true);
      return thread;
    });
    try (Database database = new Database(c.database(), worker)) {
      var store = new TerminalStore(database);
      var recordings = new Recordings(expiring);
      try (var manager =
          new TerminalManager(
              config, new ToolStore(database), new UserStore(database), store, new Audit(database), recordings, worker,
              worker)) {
        manager.start();
        var launches = List.of(manager.launch(user, "leaky", Map.of(), 80, 24), manager.launch(user, "leaky", Map.of(), 80, 24));
        for (var launch : launches) {
          String recording = launch.get(10, TimeUnit.SECONDS).recordingId();
          await("it's recorded", () -> store.recording(recording).join().orElseThrow().sizeBytes() != null);
        }
        manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
        for (var launch : launches) {
          String recording = launch.join().recordingId();
          assertTrue(store.recording(recording).get(10, TimeUnit.SECONDS).isEmpty());
          assertThrows(IOException.class, () -> recordings.read(recording));
        }
      }
    } finally {
      worker.shutdown();
    }
  }

  @Test
  void servesThePages() throws Exception {
    for (String path : List.of("/", "/terminals/x", "/recordings/x", "/index.js", "/webjars/xterm__xterm/lib/xterm.js",
        "/webjars/xterm__xterm/css/xterm.css", "/webjars/xterm__addon-fit/lib/addon-fit.js")) {
      assertEquals(200, send(alice, "GET", path, null, false).statusCode(), path);
    }
    assertEquals(404, send(alice, "GET", "/no-such-page", null, false).statusCode());
  }
}
