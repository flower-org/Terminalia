package com.terminalia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.terminalia.api.model.TerminalState;
import com.terminalia.db.AdminWriter;
import com.terminalia.db.Audit;
import com.terminalia.db.Configuration;
import com.terminalia.db.Database;
import com.terminalia.db.Export;
import com.terminalia.db.PersonEdit;
import com.terminalia.db.RoleEdit;
import com.terminalia.db.RuleEdit;
import com.terminalia.db.RoleRemoval;
import com.terminalia.db.GatewayClaim;
import com.terminalia.db.Json;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.ToolStore;
import com.terminalia.db.UserStore;
import com.terminalia.recording.FailingFile;
import com.terminalia.recording.RecordingFile;
import com.terminalia.recording.RecordingReads;
import com.terminalia.recording.Recordings;
import com.terminalia.recording.TestReads;
import com.terminalia.terminal.TerminalManager;
import com.terminalia.terminal.TestBackends;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import io.vertx.core.Promise;
import io.vertx.sqlclient.Tuple;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.function.BooleanSupplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.jspecify.annotations.Nullable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The whole gateway, over mTLS, against a real database: {@code TERMINALIA_MYSQL_HOST}, or it's skipped; {@code
 * _DATABASE}, {@code _USER} and {@code _PASSWORD} default to terminalia. The database is one to throw away: the
 * test replaces its users and tools.
 */
@EnabledIfEnvironmentVariable(named = "TERMINALIA_MYSQL_HOST", matches = ".+")
@Timeout(60)
class GatewayIT {
  /** Tells it from others': nobody else sleeps for exactly that long. */
  private static final String SLEEP = "sleep " + (100_000 + ProcessHandle.current().pid());

  /** The variants of script and arguments that staff may launch: Bob launches those, not their bases. */
  private static final String SCRIPT = "script-staff";

  private static final String ARGUMENTS = "arguments-staff";

  /** Staff's launch rules, on a tool: what lets Bob launch it. */
  private static final String STAFF = ", launch: { roles: { rules: { staff: allow } } } }";

  private static final String TOOLS =
      """
      format: 3
      roles:
        staff: {}
        admin:
          manageTerminals: true
          reviewer: true
      users:
        - { certIdentity: alice@example.com, displayName: Alice, roles: [staff, admin] }
        - { certIdentity: bob@example.com, displayName: Bob, roles: [staff] }
      zones:
        general: { recordingOptional: true }
        service-a:
          { name: Service A, recordingOptional: true, launch: { roles: { rules: { staff: allow } } },
            systems: { greetings: { name: Greetings } } }
        hidden: { name: Hidden, systems: { vault: { name: Vault } } }
      tools:
        - { id: cat, name: Echo, runAs: "@ME@", executable: /bin/cat@STAFF@
        - id: script
          runAs: "@ME@"
          executable: /bin/sh
          recording: off
          args: ["-c", "read line; stty size; echo \\"got $line {word}\\"; exit 3"]
          params: { word: { type: enum, values: [one, two] } }
          launch: { roles: { rules: { staff: deny } } }
        - id: script-staff
          name: script (staff)
          variantOf: script
          limits: { word: [one] }
          launch: { all: deny, roles: { mode: replace, rules: { staff: allow } }, users: { mode: replace } }
        - { id: flood, runAs: "@ME@", executable: /usr/bin/yes, recording: off@STAFF@
        - { id: stubborn, runAs: "@ME@", executable: /bin/sh, args: ["-c", "trap '' HUP; echo ready; while :; do sleep 1; done"]@STAFF@
        - { id: leaver, runAs: "@ME@", executable: /bin/sh, args: ["-c", "trap '' HUP; @SLEEP@ & @SLEEP@ >/dev/null 2>&1 </dev/null & echo left; exit 4"]@STAFF@
        - { id: digest, runAs: "@ME@", executable: /bin/sh, recording: off, args: ["-c", "stty raw -echo; echo ready; sleep 2; head -c 3000000 | sha256sum"]@STAFF@
        - { id: missing, runAs: "@ME@", executable: /no/such/tool@STAFF@
        - { id: leaky, runAs: "@ME@", executable: /usr/bin/env, env: { API_TOKEN: "{secret:demo-token}" }@STAFF@
        - { id: login, runAs: "@ME@", executable: /bin/echo, args: ["using {token}"], params: { token: { type: string, sensitive: true } }@STAFF@
        - id: arguments
          runAs: "@ME@"
          executable: /usr/bin/printf
          showCommand: true
          args:
            - { constant: '[%s]\\n', hidden: true }
            - { flag: --fix, param: fix }
            - { option: --lines, param: lines, joined: true }
            - { option: --ratio, param: ratio }
            - { option: --comment, param: comment }
            - { option: --token, param: token }
            - "{secret:demo-token}"
          params:
            fix: { type: boolean, default: false }
            lines: { type: integer, min: 0, max: 9, default: 5, optional: true, included: true }
            ratio: { type: number, min: 0, max: 2.5, optional: true }
            comment: { type: string, optional: true }
            token: { type: string, sensitive: true, optional: true }
          launch: { roles: { rules: { staff: deny } } }
        - id: arguments-staff
          name: arguments (staff)
          variantOf: arguments
          limits: { fix: [true] }
          launch: { all: deny, roles: { mode: replace, rules: { staff: allow } }, users: { mode: replace } }
        - { id: casual, zone: service-a, system: greetings, runAs: "@ME@", executable: /bin/echo, args: [hello], recording: best_effort }
        - { id: silent, backend: ssh, host: "127.0.0.1:@PORT@", remoteUser: tester, executable: /bin/true@STAFF@
        - { id: marker, runAs: "@ME@", executable: /usr/bin/touch, args: ["@MARKER@"]@STAFF@
        - { id: secret, zone: hidden, system: vault, runAs: "@ME@", executable: /bin/true, launch: { roles: { rules: { admin: allow } } } }
      """
          .replace("@STAFF@", STAFF)
          .replace("@ME@", System.getProperty("user.name"))
          .replace("@SLEEP@", SLEEP);

  @TempDir static Path directory;
  /** Connections to it succeed, but it never says anything: a tool there keeps starting until it's cancelled. */
  private static ServerSocket silent;
  private static Path marker;
  private static String tools;
  private static ConfigurableApplicationContext context;
  private static String[] settings;
  private static String authority;
  private static HttpClient alice;
  private static HttpClient bob;

  /** The database may have been used before. Those recordings, and the directory they were in, are gone. */
  private static void forgetEarlierRecordings() {
    var config =
        new TerminaliaProperties.Database(
            List.of(env("HOST", "")), env("DATABASE", "terminalia"), env("USER", "terminalia"),
            env("PASSWORD", "terminalia"), 1, false, true, Duration.ofSeconds(20));
    try (Database database = new Database(config, Runnable::run)) {
      database.prepare(true).join();
      for (String table : List.of("recordings", "recording_storage")) {
        database.read(c -> c.query("DELETE FROM " + table).execute()).join();
      }
    }
  }

  private static String env(String name, String fallback) {
    String value = System.getenv("TERMINALIA_MYSQL_" + name);
    return value == null ? fallback : value;
  }

  @BeforeAll
  static void start() throws Exception {
    Path certificates = directory.resolve("dev");
    Process setup = new ProcessBuilder("scripts/dev-setup.sh", certificates.toString()).inheritIO().start();
    assertEquals(0, setup.waitFor());
    silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    marker = directory.resolve("marker");
    tools = TOOLS.replace("@PORT@", "" + silent.getLocalPort()).replace("@MARKER@", marker.toString());
    Path keys = Files.createDirectory(directory.resolve("ssh"));
    assertEquals(
        0,
        new ProcessBuilder("openssl", "genrsa", "-traditional", "-out", keys.resolve("tester@127.0.0.1").toString(), "2048")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor());
    List<String> all =
        new ArrayList<>(
            List.of(
                "server.port=0",
                "terminalia.identity.admin=alice@example.com",
                "terminalia.database.hosts=" + env("HOST", ""),
                "terminalia.database.name=" + env("DATABASE", "terminalia"),
                "terminalia.database.user=" + env("USER", "terminalia"),
                "terminalia.database.password=" + env("PASSWORD", "terminalia"),
                "terminalia.database.create-schema=true",
                "terminalia.local.allow-gateway-account=true",
                "terminalia.ssh.connect-timeout=40s",
                "terminalia.ssh.key-directory=" + keys,
                "terminalia.terminals.detach-grace=3s",
                "terminalia.terminals.kill-delay=1s",
                "terminalia.terminals.max-per-user=3",
                "terminalia.secrets.directory=" + certificates.resolve("secrets"),
                "terminalia.recordings.directory=" + directory.resolve("recordings"),
                "terminalia.recordings.key=" + Files.readString(certificates.resolve("recordings.key")).strip()));
    Map.of("keystore.certificate", "server.crt", "keystore.private-key", "server.key", "truststore.certificate", "client-ca.crt")
        .forEach((k, v) -> all.add("spring.ssl.bundle.pem.gateway." + k + "=file:" + certificates.resolve(v)));
    settings = all.stream().map(s -> "--" + s).toArray(String[]::new);
    forgetEarlierRecordings();
    context = new SpringApplicationBuilder(TerminaliaApplication.class).run(settings);
    importTools(tools);
    authority = "localhost:" + context.getEnvironment().getProperty("local.server.port");
    alice = client(certificates, "alice");
    bob = client(certificates, "bob");
  }

  @BeforeEach
  void deleteMarker() throws IOException {
    Files.deleteIfExists(marker);
  }

  @AfterAll
  static void stop() throws IOException {
    if (silent != null) {
      silent.close();
    }
    if (context != null) {
      context.close();
    }
  }

  private static String importTools(String yaml) {
    String summary =
        new ToolStore(context.getBean(Database.class)).replaceAll(ImportFile.parse(yaml)).join().summary();
    return summary == null ? "Already current" : summary;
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
    return send(authority, client, method, path, body, csrf);
  }

  /** To the gateway at {@code authority}, which may be another one than the test's. */
  private static HttpResponse<String> send(
      String authority, HttpClient client, String method, String path, @Nullable String body, boolean csrf)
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

  /** How much input the browser was allowed to send so far. */
  private static long room(Browser browser) {
    var messages =
        java.util.regex.Pattern.compile("\"type\":\"inputRoom\",\"bytes\":(\\d+)|\"bytes\":(\\d+),\"type\":\"inputRoom\"");
    return messages.matcher(browser.messages()).results()
        .mapToLong(m -> Long.parseLong(m.group(1) == null ? m.group(2) : m.group(1)))
        .sum();
  }

  /** As the browser does: only as much as there's room for. The tool doesn't even read at first. */
  @Test
  void passesALargePasteOnAsFastAsTheToolReadsIt() throws Exception {
    String id = launch(bob, "digest", "{}");
    Browser browser = new Browser(bob, id);
    browser.expect("ready");
    byte[] paste = new byte[3_000_000];
    new java.util.Random(1).nextBytes(paste);
    for (int sent = 0; sent < paste.length; ) {
      int from = sent;
      await("there's room", () -> room(browser) > from);
      int length = (int) Math.min(16 * 1024, Math.min(room(browser), paste.length) - sent);
      browser.socket.sendBinary(ByteBuffer.wrap(paste, sent, length), true).join();
      sent += length;
    }
    String digest =
        java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(paste));
    browser.expect(digest);
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertEquals(256 * 1024 + paste.length, room(browser));
  }

  @Test
  void refusesMoreInputThanItKeepsForATool() throws Exception {
    String id = launch(bob, "stubborn", "{}");
    Browser browser = new Browser(bob, id);
    browser.expect("ready");
    String lines = "a line that nobody reads\n".repeat(600);
    int sent = 0;
    while (!browser.closed.isDone() && sent < 4_000_000) {
      try {
        browser.type(lines);
      } catch (java.util.concurrent.CompletionException e) {
        // Closed meanwhile
        break;
      }
      sent += lines.length();
      Thread.sleep(10);
    }
    assertEquals(4429, browser.closed.get(10, TimeUnit.SECONDS));
    assertTrue(sent >= 512 * 1024 - lines.length() && sent < 800 * 1024, sent + " bytes");
    // Only the connection is closed: the tool goes on
    assertEquals("DETACHED", state(id));
    terminate(bob, id);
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
    assertTrue(tools.contains(SCRIPT));
    // Its base is for nobody: staff's grant of it was limited
    assertFalse(tools.contains("script"));
    items.forEach(
        t -> {
          if (t.get("id").asString().equals(SCRIPT)) {
            assertEquals("[\"one\"]", t.get("parameters").get(0).get("allowedValues").toString());
          }
        });
    assertEquals(403, post(bob, "secret", "{}").statusCode());
    assertEquals(403, post(bob, "no-such-tool", "{}").statusCode());
    assertEquals(403, post(bob, "script", "{\"word\":\"one\"}").statusCode());
    assertEquals(403, post(bob, SCRIPT, "{\"word\":\"two\"}").statusCode());
    HttpResponse<String> invalid = post(bob, SCRIPT, "{\"word\":\"three\"}");
    assertEquals(400, invalid.statusCode());
    assertTrue(invalid.body().contains("params.word"), invalid.body());
    assertEquals(400, post(bob, "BAD ID", "{}").statusCode());
    HttpResponse<String> failed = post(bob, "missing", "{}");
    assertEquals(502, failed.statusCode(), failed.body());
  }

  @Test
  void showsWhereToolsAre() throws Exception {
    assertEquals("Service A/Greetings", group(bob, "casual"));
    assertEquals("General/", group(bob, "cat"));
    assertEquals("Hidden/Vault", group(alice, "secret"));
    String shown = get(bob, "/tools").toString();
    assertFalse(shown.contains("Hidden") || shown.contains("Vault"), shown);
  }

  private static String path(JsonNode shown) {
    return shown.get("zone").get("name").asString() + "/" + shown.path("system").path("name").asString("");
  }

  private static final String CAT = "{ id: cat, ";
  private static final String IN_RESEARCH = "{ id: cat, system: research, ";
  private static final String GENERAL = "general: { recordingOptional: true }";
  private static final String RENAMED =
      "general: { name: Zürich, recordingOptional: true, systems: { research: { name: 'R&D \"x\"' } } }";

  /** Whatever happens to the tool later: it moves, everything gets new names, or it's retired. */
  @Test
  void keepsThePathOfEachLaunch() throws Exception {
    String direct = launch(alice, "cat", "{}");
    String nested;
    String parents = "SELECT CONCAT(t.parent_id, ' ', r.parent_id, ' ', r.tool_id) FROM terminals t"
        + " JOIN recordings r ON r.terminal_id = t.id WHERE t.id = ?";
    try {
      String moved = tools.replace(GENERAL, RENAMED).replace(CAT, IN_RESEARCH);
      importTools(moved);
      assertEquals("Zürich/R&D \"x\"", group(alice, "cat"));
      // Still running, and later when it's only in the database
      assertEquals("General/", path(get(alice, "/terminals/" + direct)));
      terminate(alice, direct);
      nested = launch(alice, "cat", "{}");
      assertEquals("Zürich/R&D \"x\"", path(get(alice, "/terminals/" + nested)));
      terminate(alice, nested);
      assertEquals(List.of("zone:general zone:general cat"), strings(parents, direct));
      assertEquals(List.of("system:general/research system:general/research cat"), strings(parents, nested));

      // Without it, and without the system it was in
      importTools(tools.replace(CAT, "{ id: other, "));
      assertEquals("none", group(alice, "cat"));
      assertEquals(403, post(alice, "cat", "{}").statusCode());
      assertEquals("General/", recordedIn(alice, direct));
      assertEquals("Zürich/R&D \"x\"", recordedIn(alice, nested));
      assertEquals("none", recordedIn(bob, nested));
    } finally {
      importTools(tools);
    }
    assertEquals("General/", group(alice, "cat"));
    assertEquals("Zürich/R&D \"x\"", recordedIn(alice, nested));
    String ended = "SELECT 1 FROM terminals WHERE id = ? AND ended_at IS NOT NULL";
    await("it's only in the database", () -> strings(ended, nested).size() == 1);
    assertEquals("Zürich/R&D \"x\"", path(get(alice, "/terminals/" + nested)));
  }

  @Test
  void savesWhetherARecordingWasRequired() throws Exception {
    String required = "SELECT CAST(recording_required AS CHAR) FROM terminals WHERE id = ?";
    String cat = launch(alice, "cat", "{}");
    terminate(alice, cat);
    assertEquals(List.of("1"), strings(required, cat));
    assertEquals(List.of("0"), strings(required, launch(bob, "casual", "{}")));
    String off = launch(bob, SCRIPT, "{\"word\":\"one\"}");
    terminate(bob, off);
    assertEquals(List.of("0"), strings(required, off));
  }

  @Test
  void retiresWhatIsNoLongerInTheFile() throws Exception {
    String state =
        "SELECT CONCAT(id, ' ', CAST(retired AS CHAR)) FROM scopes"
            + " WHERE id IN ('zone:hidden', 'system:hidden/vault', 'tool:secret') ORDER BY id";
    String version = "SELECT CAST(version AS CHAR) FROM tools WHERE id = 'secret'";
    List<String> before = strings(version);
    String without =
        tools
            .replaceAll("(?m)^ *hidden: .*\n", "")
            .replaceAll("(?m)^.*(id|tool): secret.*\n", "");
    assertFalse(without.contains("vault") || without.contains(": secret"), without);
    try {
      String summary = importTools(without);
      assertTrue(
          summary.endsWith(
              "Retired: system:hidden/vault, tool:secret, zone:hidden."
                  + " Kept permissions of what's retired: admin on tool:secret (launch: allow)"),
          summary);
      assertEquals(List.of("system:hidden/vault 1", "tool:secret 1", "zone:hidden 1"), strings(state));
      assertEquals("none", group(alice, "secret"));
      assertEquals(403, post(alice, "secret", "{}").statusCode());
      // Again, it changes nothing
      summary = importTools(without);
      assertEquals("Already current", summary);
    } finally {
      String summary = importTools(tools);
      assertTrue(summary.endsWith("Back again: system:hidden/vault, tool:secret, zone:hidden"), summary);
    }
    assertEquals(List.of("system:hidden/vault 0", "tool:secret 0", "zone:hidden 0"), strings(state));
    assertEquals(before, strings(version));
    assertEquals("Hidden/Vault", group(alice, "secret"));
  }

  /** Its recordings would belong to both. That's so for one that's retired as well. */
  @Test
  void refusesToMoveAToolToAnotherZone() throws Exception {
    String elsewhere =
        tools.replace(CAT, "{ id: cat, zone: service-a, ").replace("displayName: Bob,", "displayName: Robert,");
    String retired = tools.replace(CAT, "{ id: other, ");
    String all = "SELECT CONCAT_WS(' ', id, parent_id, name, retired) FROM scopes ORDER BY id";
    try {
      for (String current : List.of(tools, retired)) {
        importTools(current);
        List<String> before = strings(all);
        List<String> refused = load(context.getBean(Database.class), elsewhere);
        assertEquals("1", refused.get(0), refused.get(1));
        assertTrue(refused.get(1).contains("tool cat belongs to zone general"), refused.get(1));
        assertEquals(!current.equals(tools), refused.get(1).contains("also while it's retired"));
        assertEquals(before, strings(all));
        assertEquals("Bob", get(bob, "/me").get("displayName").asString());
      }
      // A new one takes its place there
      importTools(elsewhere.replace("{ id: cat, ", "{ id: cat-a, "));
      assertEquals("Service A/", group(bob, "cat-a"));
      assertEquals("none", group(bob, "cat"));
    } finally {
      importTools(tools);
    }
  }

  /** The import refuses that, but the database may still have it. */
  @Test
  void checksAtLaunchWhetherTheZoneNeedsRecordings() throws Exception {
    assertEquals("Service A/Greetings", group(bob, "casual"));
    try {
      strings("UPDATE scopes SET recording_optional = 0 WHERE id = 'zone:service-a'");
      assertEquals("none", group(bob, "casual"));
      assertEquals(403, post(bob, "casual", "{}").statusCode());
      assertEquals("General/", group(bob, "cat"));
    } finally {
      importTools(tools);
    }
    assertEquals("Service A/Greetings", group(bob, "casual"));
  }

  private static String recordedIn(HttpClient user, String terminal) throws Exception {
    for (JsonNode each : get(user, "/recordings").get("items")) {
      if (each.get("terminalId").asString().equals(terminal)) {
        return path(each);
      }
    }
    return "none";
  }

  private static final String REPEAT = "{ id: cat, name: Repeat,";
  /** With another tool instead of cat. */
  private static String withoutCat() {
    return tools.replace(CAT, "{ id: other, ");
  }

  /** Each tool's versions, but for the tool that only stands in for cat. */
  private static List<String> versions(String sql) {
    return strings(sql).stream().filter(version -> !version.startsWith("other ")).toList();
  }

  /** Versions are of the definition: they don't change with a tool's place, or if a file is imported again. */
  @Test
  void makesNewVersionsOnlyOfChangedTools() {
    String current = "SELECT CONCAT_WS(' ', id, version) FROM tools ORDER BY id";
    String stored = "SELECT CONCAT_WS(' ', tool_id, version, definition) FROM tool_versions ORDER BY tool_id, version";
    List<String> before = versions(current);
    List<String> all = versions(stored);
    try {
      importTools(tools);
      // Its zone and system get other names, it moves, it's retired, and it comes back
      importTools(tools.replace(GENERAL, RENAMED).replace(CAT, IN_RESEARCH));
      String summary = importTools(withoutCat());
      // Along with the system it was in
      assertTrue(summary.matches("(?s).*\\. Retired: [^.]*\\btool:cat\\b.*"), summary);
      importTools(tools);
      assertEquals(before, versions(current));
      // Nor if it was only linked to something else
      strings("UPDATE tools SET scope_id = 'zone:general' WHERE id = 'cat'");
      assertTrue(importTools(tools).contains("(1 new or changed)"));
      assertEquals(List.of("tool:cat"), strings("SELECT scope_id FROM tools WHERE id = 'cat'"));
      assertEquals(before, versions(current));
      assertEquals(all, versions(stored));

      importTools(tools.replace(CAT + "name: Echo,", REPEAT));
      assertEquals(
          all.stream().filter(v -> v.startsWith("cat ")).count() + 1, used("SELECT version FROM tools WHERE id = 'cat'"));
    } finally {
      importTools(tools);
    }
  }

  private static final String USED =
      "SELECT v.definition FROM terminals t JOIN tool_versions v ON v.tool_id = t.tool_id AND v.version = t.tool_version"
          + " WHERE t.id = ?";

  private static long used(String sql, Object... values) {
    return Long.parseLong(strings(sql, values).get(0));
  }

  /** A terminal's tool is the one it was launched with, whatever the tool became later. */
  @Test
  void keepsEveryDefinitionATerminalHad() throws Exception {
    String all = "SELECT definition FROM tool_versions WHERE tool_id = 'cat' ORDER BY version";
    String version = "SELECT tool_version FROM terminals WHERE id = ?";
    List<String> before = strings(all);
    String first = launch(alice, "cat", "{}");
    String second;
    String used = strings(USED, first).get(0);
    try {
      assertEquals("Echo", ToolStore.tool(used).name());
      assertEquals(before.get(before.size() - 1), used);
      importTools(tools.replace(CAT + "name: Echo,", REPEAT));
      second = launch(alice, "cat", "{}");
      importTools(tools.replace(CAT + "name: Echo,", "{ id: cat, name: Again,"));
      // Also once it's retired
      importTools(withoutCat());
      assertEquals(used, strings(USED, first).get(0));
      assertEquals("Repeat", ToolStore.tool(strings(USED, second).get(0)).name());
      assertEquals(used(version, first) + 1, used(version, second));
      terminate(alice, second);
    } finally {
      terminate(alice, first);
      importTools(tools);
    }
    // Back as it was first: that's a version too, and none before it has changed or gone
    List<String> after = strings(all);
    assertEquals(before, after.subList(0, before.size()));
    assertEquals(
        List.of("Repeat", "Again", "Echo"),
        after.stream().skip(before.size()).map(definition -> ToolStore.tool(definition).name()).toList());
    assertEquals(used(version, second) + 2, used("SELECT version FROM tools WHERE id = 'cat'"));

    // Nothing takes away the one a terminal refers to, nor the one a tool has now
    String delete = "DELETE FROM tool_versions WHERE tool_id = 'cat' AND version = ?";
    assertThrows(CompletionException.class, () -> strings(delete, used(version, first)));
    assertThrows(CompletionException.class, () -> strings(delete, used(version, second) + 2));
    assertEquals(after, strings(all));
  }

  /** Not even one that can't be read is overwritten, and no number is used twice. */
  @Test
  void addsVersionsAfterAllThereEverWere() {
    String all = "SELECT CONCAT_WS(' ', version, definition) FROM tool_versions WHERE tool_id = 'digest' ORDER BY version";
    String current = "SELECT version FROM tools WHERE id = 'digest'";
    try {
      strings(DEFINITION + "'nonsense' WHERE t.id = 'digest'");
      List<String> damaged = strings(all);
      assertEquals(used(current) + " nonsense", damaged.get(damaged.size() - 1));
      importTools(tools);
      List<String> corrected = strings(all);
      assertEquals(damaged.size() + 1, corrected.size());
      assertEquals(damaged, corrected.subList(0, damaged.size()));

      // A later one than the tool has now
      long version = used(current);
      strings(
          "INSERT INTO tool_versions (tool_id, version, definition, created_at)"
              + " SELECT tool_id, version + 5, definition, created_at FROM tool_versions"
              + " WHERE tool_id = 'digest' AND version = ?",
          version);
      List<String> before = strings(all);
      importTools(tools.replace("{ id: digest, ", "{ id: digest, name: Checksum, "));
      assertEquals(version + 6, used(current));
      assertEquals(before, strings(all).subList(0, before.size()));
    } finally {
      importTools(tools);
    }
  }

  /** An import that fails at its very end leaves no version behind, and no tool. */
  @Test
  void leavesNoVersionOfAnImportThatFails() {
    String versions = "SELECT CONCAT_WS(' ', tool_id, version) FROM tool_versions ORDER BY tool_id, version";
    String current = "SELECT CONCAT_WS(' ', id, version, scope_id) FROM tools ORDER BY id";
    List<String> before = strings(versions);
    List<String> toolsBefore = strings(current);
    List<String> revision = strings(REVISION);
    String changed =
        tools.replace(CAT + "name: Echo,", REPEAT)
            + "  - { id: brand-new, runAs: " + System.getProperty("user.name") + ", executable: /bin/true }\n";
    strings("RENAME TABLE audit_events TO audit_events_away");
    try {
      assertThrows(CompletionException.class, () -> importTools(changed));
    } finally {
      strings("RENAME TABLE audit_events_away TO audit_events");
    }
    assertEquals(before, strings(versions));
    assertEquals(toolsBefore, strings(current));
    assertEquals(revision, strings(REVISION));
    assertEquals(List.of(), strings("SELECT revision FROM configuration_revisions r WHERE revision >"
        + " (SELECT revision FROM configuration)"));
    assertEquals(List.of(), strings("SELECT id FROM scopes WHERE id = 'tool:brand-new'"));
    try {
      assertTrue(importTools(changed).contains("(2 new or changed)"));
      assertEquals(before.size() + 2, strings(versions).size());
    } finally {
      importTools(tools);
    }
  }

  private static final String REVISION =
      "SELECT CONCAT_WS(' ', revision, revision_id, admin_edited) FROM configuration";

  /** However much it changes. What isn't configuration, or isn't a change, has none. */
  @Test
  void givesEachChangeARevision() throws Exception {
    String imports = "SELECT COUNT(*) FROM audit_events WHERE event_type = 'IMPORT'";
    String history = "SELECT COUNT(*) FROM configuration_revisions";
    String number = "SELECT revision FROM configuration";
    importTools(tools);
    List<String> before = strings(REVISION);
    long importsBefore = used(imports);
    long historyBefore = used(history);
    String terminal = launch(alice, "cat", "{}");
    terminate(alice, terminal);
    awaitRecording(terminal, "COMPLETE");
    delete(alice, recordingOf(terminal), "A test");
    assertEquals(
        List.of("1"),
        strings("SELECT COUNT(*) FROM recordings WHERE terminal_id = ? AND deleted_at IS NOT NULL", terminal));
    assertEquals("Already current", importTools(tools));
    assertEquals(before, strings(REVISION));
    assertEquals(importsBefore, used(imports));
    assertEquals(historyBefore, used(history));

    long numberBefore = used(number);
    String id = "SELECT revision_id FROM configuration";
    List<String> idBefore = strings(id);
    try {
      importTools(tools.replace(CAT + "name: Echo,", REPEAT).replace("displayName: Bob,", "displayName: Robert,"));
      assertEquals(numberBefore + 1, used(number));
      assertNotEquals(idBefore, strings(id));
      assertEquals(importsBefore + 1, used(imports));
      assertEquals(
          List.of("IMPORT"),
          strings("SELECT r.source FROM configuration_revisions r JOIN configuration c ON c.revision = r.revision"
              + " AND c.revision_id = r.revision_id WHERE r.user_id IS NULL"));
      assertEquals(
          List.of("TOOL tool:cat", "USER bob@example.com"),
          strings("SELECT CONCAT(c.kind, ' ', COALESCE(u.cert_identity, c.item_id)) FROM configuration_changes c"
              + " LEFT JOIN users u ON u.id = c.item_id WHERE c.revision = ? ORDER BY c.kind", numberBefore + 1));
      assertSameJson(
          List.of("{\"displayName\":{\"before\":\"Bob\",\"after\":\"Robert\"}}"),
          strings("SELECT details FROM configuration_changes WHERE kind = 'USER' AND revision = ?", numberBefore + 1));
    } finally {
      importTools(tools);
    }
  }

  private static String group(HttpClient user, String tool) throws Exception {
    for (JsonNode each : get(user, "/tools").get("items")) {
      if (each.get("id").asString().equals(tool)) {
        return path(each);
      }
    }
    return "none";
  }

  /** On a port of its own, so that isn't what stops it. */
  @Test
  void aSecondGatewayDoesntStart() throws Exception {
    String id = launch(alice, "cat", "{}");
    // Or it would end by itself while the second one starts
    Browser browser = new Browser(alice, id);
    await("it's attached", () -> state(id).equals("RUNNING"));
    var second = new SpringApplicationBuilder(TerminaliaApplication.class);
    var refused = assertThrows(IllegalStateException.class, () -> second.run(settings));
    assertTrue(refused.toString().contains("Another gateway is using this database"), refused.toString());
    assertEquals("RUNNING", state(id));
    assertEquals(List.of(), strings("SELECT id FROM terminals WHERE id = ? AND ended_at IS NOT NULL", id));
    browser.type("still here\r");
    await("it still answers", () -> browser.output().contains("still here"));
    assertEquals(List.of("1"), strings("SELECT CAST(COUNT(*) AS CHAR) FROM gateway_leases WHERE name = 'gateway'"));
    terminate(alice, id);
  }

  @Test
  void theClaimIsGivenBackOrExpires() throws Exception {
    Database database = context.getBean(Database.class);
    CountDownLatch lost = new CountDownLatch(1);
    try (var first = new GatewayClaim(database, "test", GatewayClaim.Times.DEFAULT, lost::countDown)) {
      first.take();
      String expire = "UPDATE gateway_leases SET renewed_at = renewed_at - INTERVAL 2 MINUTE WHERE name = 'test'";
      strings(expire);
      try (var second = new GatewayClaim(database, "test", GatewayClaim.Times.DEFAULT, () -> {})) {
        second.take();
        assertTrue(lost.await(15, TimeUnit.SECONDS));
        // It's not the first one's to give back any more
        first.close();
        assertEquals(1, strings("SELECT instance FROM gateway_leases WHERE name = 'test'").size());
      }
    }
    assertEquals(List.of(), strings("SELECT instance FROM gateway_leases WHERE name = 'test'"));
  }

  /** Without the database it can't see that another gateway takes over, so it has to give up before that by itself. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aGatewayWithoutItsDatabaseGivesUpBeforeAnotherTakesOver(boolean stalled) throws Exception {
    var times = new GatewayClaim.Times(Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofSeconds(6));
    CountDownLatch lost = new CountDownLatch(1);
    try (DatabaseProxy proxy = proxy();
        Database cutOff = new Database(through(proxy, 2), Runnable::run);
        var first = new GatewayClaim(cutOff, "test", times, lost::countDown);
        var second = new GatewayClaim(context.getBean(Database.class), "test", times, () -> {})) {
      first.take();
      // A short outage is survived
      interrupt(proxy, stalled);
      Thread.sleep(1000);
      proxy.restore();
      assertFalse(lost.await(4, TimeUnit.SECONDS));

      interrupt(proxy, stalled);
      CompletableFuture<Boolean> lostBefore =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  second.take();
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
                return lost.getCount() == 0;
              });
      assertTrue(lost.await(5, TimeUnit.SECONDS));
      assertFalse(lostBefore.isDone());
      assertTrue(lostBefore.get(15, TimeUnit.SECONDS));
    }
  }

  /** As when the disk or the pipe that the log goes to is stuck. */
  @Test
  void aBlockedLogDoesntKeepAGatewayFromGivingUp() throws Exception {
    var times = new GatewayClaim.Times(Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofSeconds(6));
    CountDownLatch lost = new CountDownLatch(1);
    CountDownLatch logging = new CountDownLatch(1);
    CountDownLatch unblocked = new CountDownLatch(1);
    Appender stuck =
        new AbstractAppender("stuck", null, null, false, Property.EMPTY_ARRAY) {
          @Override
          public void append(LogEvent event) {
            logging.countDown();
            try {
              unblocked.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
    stuck.start();
    var logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(GatewayClaim.class);
    try (DatabaseProxy proxy = proxy();
        Database cutOff = new Database(through(proxy, 2), Runnable::run);
        var claim = new GatewayClaim(cutOff, "test", times, lost::countDown)) {
      claim.take();
      logger.addAppender(stuck);
      try {
        proxy.cut();
        assertTrue(lost.await(6, TimeUnit.SECONDS));
        assertTrue(logging.await(1, TimeUnit.SECONDS));
      } finally {
        unblocked.countDown();
        logger.removeAppender(stuck);
        proxy.restore();
      }
    }
  }

  private static void interrupt(DatabaseProxy proxy, boolean stalled) {
    if (stalled) {
      proxy.stall();
    } else {
      proxy.cut();
    }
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
    String id = launch(bob, SCRIPT, "{\"word\":\"one\"}");
    assertEquals("DETACHED", state(id));
    Browser browser = new Browser(bob, id);
    await("it's attached", () -> state(id).equals("RUNNING"));
    browser.control("{\"type\":\"resize\",\"cols\":101,\"rows\":33}");
    Thread.sleep(200);
    browser.type("héllo\r");
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertTrue(browser.output().contains("33 101\r\ngot héllo one\r\n"), browser.output());
    assertTrue(browser.messages().endsWith("{\"type\":\"exit\",\"state\":\"EXITED\",\"exitCode\":3}"), browser.messages());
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
    assertTrue(
        third.messages().endsWith("{\"type\":\"exit\",\"state\":\"TERMINATED\",\"terminationReason\":\"ADMIN_REQUEST\"}"),
        third.messages());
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

  /** Who sees a recording may replay it and download it: both are audited. */
  @Test
  void downloadsWhatsSeen() throws Exception {
    String his = launch(bob, "casual", "{}");
    awaitRecording(his, "COMPLETE");
    String recording = recordingOf(his);
    String path = "/api/v1/recordings/" + recording;

    assertEquals("REPLAY DOWNLOAD", actions(get(bob, "/recordings/" + recording)));
    assertEquals("REPLAY DOWNLOAD DELETE", actions(get(alice, "/recordings/" + recording)));
    // His own, of a tool he may launch
    String viewed = send(bob, "GET", path + "/content", null, false).body();
    HttpResponse<String> downloadedByHim = send(bob, "GET", path + "/download", null, false);
    assertEquals(200, downloadedByHim.statusCode(), downloadedByHim.body());
    HttpResponse<String> downloaded = send(alice, "GET", path + "/download", null, false);
    assertEquals(200, downloaded.statusCode(), downloaded.body());
    assertEquals(viewed, downloaded.body());
    assertEquals(viewed, downloadedByHim.body());
    assertEquals(
        "attachment; filename=\"recording-" + recording + ".cast\"",
        downloaded.headers().firstValue("Content-Disposition").orElseThrow());
    String audited =
        "SELECT CONCAT(event_type, ' ', outcome) FROM audit_events WHERE details = ? ORDER BY event_type, outcome";
    List<String> expected =
        List.of("DOWNLOAD_RECORDING ALLOWED", "DOWNLOAD_RECORDING ALLOWED", "VIEW_RECORDING ALLOWED");
    await("they're audited", () -> strings(audited, recording).equals(expected));

    // As if it didn't exist: hers, as he's a user
    String hers = launch(alice, "casual", "{}");
    awaitRecording(hers, "COMPLETE");
    for (String id : List.of(recordingOf(hers), java.util.UUID.randomUUID().toString())) {
      for (String what : List.of("/download", "/content")) {
        assertEquals(404, send(bob, "GET", "/api/v1/recordings/" + id + what, null, false).statusCode());
      }
      // But that he tried is known
      List<String> denied = List.of("DOWNLOAD_RECORDING DENIED", "VIEW_RECORDING DENIED");
      await("it's audited", () -> strings(audited, id).equals(denied));
    }
    assertEquals(
        2, strings("SELECT id FROM audit_events WHERE terminal_id = ? AND outcome = 'DENIED'", hers).size());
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
  void passesEveryKindOfArgument() throws Exception {
    String params = "{\"fix\":true,\"lines\":0,\"ratio\":1.50,\"comment\":\"\",\"token\":\"open-sesame\"}";
    Browser browser = new Browser(bob, launch(bob, ARGUMENTS, params));
    assertEquals(1000, browser.closed.get(10, TimeUnit.SECONDS));
    assertEquals(
        "[--fix]\r\n[--lines=0]\r\n[--ratio]\r\n[1.5]\r\n[--comment]\r\n[]\r\n[--token]\r\n[****]\r\n[****]\r\n",
        browser.output());
    String none = "{\"fix\":true,\"lines\":null,\"comment\":\"it's $(id) {fix}\"}";
    Browser other = new Browser(bob, launch(bob, ARGUMENTS, none));
    assertEquals(1000, other.closed.get(10, TimeUnit.SECONDS));
    assertEquals("[--fix]\r\n[--comment]\r\n[it's $(id) {fix}]\r\n[****]\r\n", other.output());
    for (String refused : List.of("{}", "{\"fix\":false}", "{\"fix\":null}")) {
      assertEquals(403, post(bob, ARGUMENTS, refused).statusCode());
      assertEquals(403, preview(bob, ARGUMENTS, refused).statusCode());
    }
  }

  /** Bob's role of the design's acceptance cases, with zones a, b and c. Its launch rules are on those and their tools. */
  private static final String SUPPORT =
      """
      roles:
        support: {}
      """;

  /** Support's rules, where they are, for tests to change them. */
  private static final String ZONE_A = "a: { name: Zone A, launch: { roles: { rules: { support: allow } } },";

  private static final String ZONE_B = "b: { name: Zone B, launch: { roles: { rules: { support: deny } } },";

  private static final String B5 = "b5: { name: System B5, launch: { roles: { rules: { support: allow } } } }";

  /** On a3, which a-verify and its variant are in. */
  private static final String A3 = "a3: { name: System A3, launch: { roles: { rules: { support: deny } } } }";

  private static final String VERIFY_DENIED = "    launch: { roles: { rules: { support: deny } } }\n";

  private static final String RESTORE_DENIED = "default: 5 } }, launch: { roles: { rules: { support: deny } } } }";

  /** The variant support may launch, which narrows a-verify to reporting. */
  private static final String VARIANT = "(?m)^  - id: a-verify-support\n(    .*\n)*";

  private static final String PLACES =
      """
      zones:
        @A@ systems: { @A3@ } }
        @B@ systems: { @B5@, b6: { name: System B6 } } }
        c: { name: Zone C, systems: { c1: { name: System C1 } } }
      """
          .replace("@A@", ZONE_A)
          .replace("@A3@", A3)
          .replace("@B@", ZONE_B)
          .replace("@B5@", B5);

  private static final String TOOLS_OF_SUPPORT =
      """
      tools:
        - { id: a-status, zone: a, runAs: "@ME@", executable: /bin/echo }
        - { id: a-other, zone: a, system: a3, runAs: "@ME@", executable: /bin/echo }
        - id: a-verify
          zone: a
          system: a3
          runAs: "@ME@"
          executable: /bin/echo
          showCommand: true
          args: ["{database}"]
          params: { database: { type: enum, values: [reporting, production] } }
          launch: { roles: { rules: { support: deny } } }
        - id: a-verify-support
          name: a-verify (support)
          zone: a
          system: a3
          variantOf: a-verify
          limits: { database: [reporting] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: a-explicit, zone: a, runAs: "@ME@", executable: /bin/echo, launch: { all: deny, roles: { mode: replace }, users: { mode: replace } } }
        - { id: b-direct, zone: b, runAs: "@ME@", executable: /bin/echo }
        - { id: b-report, zone: b, system: b5, runAs: "@ME@", executable: /bin/echo }
        - { id: b-restore, zone: b, system: b5, runAs: "@ME@", executable: /bin/echo, args: ["{count}"], params: { count: { type: integer, min: 1, max: 9, @RESTORE@
        - { id: c-tool, zone: c, system: c1, runAs: "@ME@", executable: /bin/echo }
      """
          .replace("@RESTORE@", RESTORE_DENIED)
          .replace("@ME@", System.getProperty("user.name"));

  /** The other tools, and these. Bob has the role support as well. */
  private static String withSupport(String support, String... more) {
    String all = tools;
    for (String part : List.of(support, PLACES, TOOLS_OF_SUPPORT + String.join("", more))) {
      String start = part.substring(0, part.indexOf('\n') + 1);
      all = all.replaceFirst("(?m)^" + start, java.util.regex.Matcher.quoteReplacement(part));
    }
    return all.replace("displayName: Bob, roles: [staff]", "displayName: Bob, roles: [staff, support]");
  }

  private static String offered(HttpClient user) throws Exception {
    List<String> ids = new ArrayList<>();
    get(user, "/tools").get("items").forEach(t -> ids.add(t.get("id").asString()));
    return String.join(" ", ids.stream().filter(id -> id.matches("[abc]-.*")).sorted().toList());
  }

  /** In the list, the preview and the launch: {@code database} is null for tools without parameters. */
  private static void assertMayLaunch(boolean may, String tool, @Nullable String database) throws Exception {
    String params = database == null ? "{}" : "{\"database\":\"" + database + "\"}";
    HttpResponse<String> launched = post(bob, tool, params);
    assertEquals(may ? 201 : 403, launched.statusCode(), tool + " " + database + ": " + launched.body());
    if (database != null) {
      assertEquals(may ? 200 : 403, preview(bob, tool, params).statusCode(), tool + " " + database);
    }
    if (may) {
      String id = Json.MAPPER.readTree(launched.body()).get("id").asString();
      String ended = "SELECT 1 FROM terminals WHERE id = ? AND ended_at IS NOT NULL";
      await("it has ended", () -> strings(ended, id).size() == 1);
    }
  }

  @Test
  void allowsWhatTheNearestSettingOfARoleSays() throws Exception {
    try {
      importTools(withSupport(SUPPORT));
      // Support's limited grant of a-verify is its variant, and the base is denied to support
      assertEquals("a-status a-verify-support b-report", offered(bob));
      assertEquals("", offered(alice));
      String shown = get(bob, "/tools").toString();
      for (String hidden : List.of("Zone C", "System C1", "c-tool", "a-other", "a-explicit", "b-direct", "production")) {
        assertFalse(shown.contains(hidden), hidden);
      }
      assertMayLaunch(true, "a-status", null);
      assertMayLaunch(true, "a-verify-support", "reporting");
      assertMayLaunch(false, "a-verify-support", "production");
      assertMayLaunch(false, "a-verify", "reporting");
      assertMayLaunch(true, "b-report", null);
      for (String tool : List.of("a-other", "a-explicit", "b-direct", "b-restore", "c-tool")) {
        assertMayLaunch(false, tool, null);
      }

      // Tools added later, and ones that move: a tool's own setting goes along
      String me = System.getProperty("user.name");
      String added = "  - { id: b-new, zone: b, system: b5, runAs: \"" + me + "\", executable: /bin/echo }\n";
      importTools(
          withSupport(SUPPORT, added)
              .replace("{ id: b-report, zone: b, system: b5,", "{ id: b-report, zone: b, system: b6,")
              .replace("{ id: b-restore, zone: b, system: b5,", "{ id: b-restore, zone: b, system: b6,")
              .replace("b6: { name: System B6 }", "b6: { name: System B6, launch: { roles: { rules: { support: allow } } } }"));
      assertEquals("a-status a-verify-support b-new b-report", offered(bob));
      assertMayLaunch(false, "b-restore", null);

      // Another role adds to that, but not to a tool whose rules replace those inherited
      String withOperators =
          withSupport(SUPPORT + "  operators: {}\n").replace("[staff, support]", "[staff, support, operators]");
      String both = withOperators.replace(ZONE_A, ZONE_A.replace("support: allow", "support: allow, operators: allow"));
      importTools(both);
      // An Allow of one role wins over support's Deny of the base: Bob has both, the base without limits
      assertEquals("a-other a-status a-verify a-verify-support b-report", offered(bob));
      assertMayLaunch(true, "a-verify", "production");
      assertMayLaunch(false, "a-explicit", null);
      importTools(withOperators.replace(
          "/bin/echo, launch: { all: deny, roles: { mode: replace },",
          "/bin/echo, launch: { all: deny, roles: { mode: replace, rules: { operators: allow } },"));
      assertEquals("a-explicit a-status a-verify-support b-report", offered(bob));
      assertMayLaunch(true, "a-explicit", null);
    } finally {
      importTools(tools);
    }
  }

  /** The import refuses them, but the database may still have them: a rule that can't be read denies. */
  @Test
  void aBrokenRuleNeverGivesMore() throws Exception {
    String set = "UPDATE launch_role_rules SET decision = ? WHERE role_id = 'support' AND scope_id = 'tool:a-verify-support'";
    try {
      importTools(withSupport(SUPPORT));
      // What it would inherit is broader: support may launch all of a3, a-verify without limits too
      strings("UPDATE launch_role_rules SET decision = 'ALLOW' WHERE role_id = 'support' AND scope_id = 'system:a/a3'");
      strings("DELETE FROM launch_role_rules WHERE role_id = 'support' AND scope_id = 'tool:a-verify'");
      assertMayLaunch(true, "a-verify", "production");
      // And the variant's rules, but for support's, deny it to everyone: reached through a3, it would be allowed
      strings("UPDATE scopes SET launch_all = NULL, roles_replace = 0 WHERE id = 'tool:a-verify-support'");
      for (String decision : List.of("MAYBE", "allow", "NONE", "", " ALLOW", "ALLOW ")) {
        strings(set, decision);
        assertFalse(offered(bob).contains("a-verify-support"), decision);
        assertMayLaunch(false, "a-verify-support", "reporting");
      }
      strings(set, "ALLOW");
      assertMayLaunch(true, "a-verify-support", "reporting");

      // The rule for everyone, too
      assertMayLaunch(false, "c-tool", null);
      strings("UPDATE scopes SET launch_all = 'ALLOW' WHERE id = 'zone:c'");
      assertMayLaunch(true, "c-tool", null);
      strings("UPDATE scopes SET launch_all = 'MAYBE' WHERE id = 'zone:c'");
      assertMayLaunch(false, "c-tool", null);
      // And a user's own
      strings(
          "INSERT INTO launch_user_rules (scope_id, user_id, decision) VALUES ('zone:c', ?, 'ALLOW')",
          userId("bob@example.com"));
      assertMayLaunch(true, "c-tool", null);
      strings("UPDATE launch_user_rules SET decision = 'allow' WHERE scope_id = 'zone:c'");
      assertMayLaunch(false, "c-tool", null);

      // Another role still allows it, unless the tool itself is broken
      strings(set, "MAYBE");
      strings("INSERT INTO launch_role_rules (scope_id, role_id, decision) VALUES ('tool:a-verify-support', 'staff', 'ALLOW')");
      assertMayLaunch(true, "a-verify-support", "reporting");
      assertMayLaunch(false, "a-verify-support", "production");
      strings(DEFINITION + "REPLACE(v.definition, '\"REQUIRED\"', '\"OFF\"') WHERE t.id = 'a-verify-support'");
      assertMayLaunch(false, "a-verify-support", "reporting");
    } finally {
      // The rules of what a file names are all it says: those of zone c too, which the other tools' file leaves be
      importTools(withSupport(SUPPORT));
      importTools(tools);
    }
  }

  /** An exception of b-restore would be missed if it were looked up by another id. */
  @Test
  void aToolThatsDamagedInTheDatabaseCantBeUsed() throws Exception {
    // Of a tool that Bob has otherwise, and of one that has an exception
    damaged(withSupport(SUPPORT).replace(RESTORE_DENIED, RESTORE_DENIED.replace("deny", "allow")));
    damaged(withSupport(SUPPORT));
  }

  /**
   * Support's variant of a-verify is launched, previewed and listed though the base is denied to Bob: whether the
   * variant can be used depends on its base, which is read for it all the same. People shows the same, and he sees his
   * own recordings of it.
   */
  @Test
  void aVariantIsLaunchableThoughItsBaseIsDenied() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String bobId = userId("bob@example.com");
      ToolStore store = new ToolStore(context.getBean(Database.class));
      assertTrue(store.permitted(bobId, "a-verify-support").join().isPresent());
      assertTrue(store.permitted(bobId, "a-verify").join().isEmpty());
      assertTrue(offered(bob).contains("a-verify-support") && !offered(bob).contains("a-verify "), offered(bob));
      assertMayLaunch(true, "a-verify-support", "reporting");
      assertMayLaunch(false, "a-verify-support", "production");
      assertMayLaunch(false, "a-verify", "reporting");
      JsonNode access = get(alice, "/admin/people/" + bobId);
      assertTrue(launchOf(access, "a-verify-support").get("allowed").asBoolean(), access.toString());
      assertFalse(launchOf(access, "a-verify").get("allowed").asBoolean(), access.toString());
      assertActions("REPLAY DOWNLOAD", record(bob, "a-verify-support", "{\"database\":\"reporting\"}"));
    } finally {
      importTools(tools);
    }
  }

  /**
   * A variant the database has otherwise than an import leaves it can't be used, though its rules allow it: not listed,
   * launched or previewed, not launchable on People, and its recordings are seen by nobody, not even their owner, as
   * they go by launch. The other tools still can be. An import repairs what it can compare with the file; what a tool
   * is, a variant of which base, it can't change, so it refuses, and the variant stays unusable.
   */
  @Test
  void aDamagedVariantIsRefusedEverywhere() throws Exception {
    String variant = "t.id = 'a-verify-support'";
    String base = "t.id = 'a-verify'";
    Map<String, String> damage = new java.util.LinkedHashMap<>();
    damage.put("its limits are gone", DEFINITION + "JSON_REMOVE(v.definition, '$.params[0].limit') WHERE " + variant);
    damage.put("it runs something else", DEFINITION + "REPLACE(v.definition, '\"/bin/echo\"', '\"/bin/sh\"') WHERE " + variant);
    damage.put("its base runs something else", DEFINITION + "REPLACE(v.definition, '\"/bin/echo\"', '\"/bin/sh\"') WHERE " + base);
    damage.put("its base can't be read", DEFINITION + "'nonsense' WHERE " + base);
    damage.put("its base is retired", "UPDATE scopes SET retired = 1 WHERE id = 'tool:a-verify'");
    damage.put("it isn't stored as a variant", "UPDATE tools SET variant_of = NULL WHERE id = 'a-verify-support'");
    damage.put("its base is stored as a variant", "UPDATE tools SET variant_of = 'a-status' WHERE id = 'a-verify'");
    String reporting = "{\"database\":\"reporting\"}";
    try {
      importTools(withReviewers(REVIEWERS));
      String bobId = userId("bob@example.com");
      String his = record(bob, "a-verify-support", reporting);
      String status = record(bob, "a-status", "{}");
      for (Map.Entry<String, String> each : damage.entrySet()) {
        String how = each.getKey();
        strings(each.getValue());
        assertFalse(offered(bob).contains("a-verify-support"), how);
        assertTrue(offered(bob).contains("a-status"), how);
        assertMayLaunch(false, "a-verify-support", "reporting");
        assertTrue(new ToolStore(context.getBean(Database.class)).permitted(bobId, "a-verify-support").join().isEmpty(), how);
        JsonNode shown = launchOf(get(alice, "/admin/people/" + bobId), "a-verify-support");
        assertFalse(shown.get("allowed").asBoolean(), how + ": " + shown);
        assertFalse(shown.get("problems").isEmpty(), how + ": " + shown);
        assertFalse(shown.get("problems").toString().contains("reporting"), how + ": " + shown);
        // Its rules allow it: no denial is made up for it
        assertFalse(shown.has("denial"), how + ": " + shown);
        assertActions("none", his);
        assertActions("REPLAY DOWNLOAD", status);
        assertEquals(200, send(bob, "GET", "/api/v1/recordings?limit=100", null, false).statusCode());
        if (how.contains("stored as a variant")) {
          List<String> refused = load(context.getBean(Database.class), withReviewers(REVIEWERS));
          assertEquals("1", refused.get(0), how);
          String why = how.startsWith("it isn't")
              ? "tool a-verify-support isn't a variant, and can't become one"
              : "tool a-verify is a variant of a-status, and stays one";
          assertTrue(refused.get(1).contains(why), refused.get(1));
          assertFalse(offered(bob).contains("a-verify-support"), how);
          strings("UPDATE tools SET variant_of = 'a-verify' WHERE id = 'a-verify-support'");
          strings("UPDATE tools SET variant_of = NULL WHERE id = 'a-verify'");
          assertEquals("Already current", importTools(withReviewers(REVIEWERS)), how);
        } else {
          assertNotEquals("Already current", importTools(withReviewers(REVIEWERS)), how);
        }
        assertTrue(offered(bob).contains("a-verify-support"), how);
        assertMayLaunch(true, "a-verify-support", "reporting");
        assertActions("REPLAY DOWNLOAD", his);
      }
    } finally {
      strings("UPDATE tools SET variant_of = 'a-verify' WHERE id = 'a-verify-support'");
      strings("UPDATE tools SET variant_of = NULL WHERE id = 'a-verify'");
      importTools(tools);
    }
  }

  /** Changes the definition a tool has now, as only someone with the database's password can. */
  private static final String DEFINITION =
      "UPDATE tool_versions v JOIN tools t ON t.id = v.tool_id AND t.version = v.version SET v.definition = ";

  private static void damaged(String file) throws Exception {
    List<String> changes =
        List.of(
            DEFINITION + "REPLACE(v.definition, '\"id\":\"b-restore\"', '\"id\":\"b-other\"')"
                + " WHERE t.id = 'b-restore'",
            DEFINITION + "REPLACE(v.definition, '\"id\":\"b-restore\",', '') WHERE t.id = 'b-restore'",
            DEFINITION + "REPLACE(v.definition, '\"id\":\"b-restore\"', '\"id\":null')"
                + " WHERE t.id = 'b-restore'",
            DEFINITION + "'{\"id\":\"b-restore\"}' WHERE t.id = 'b-restore'",
            DEFINITION + "REPLACE(v.definition, '\"INTEGER\"', 'null') WHERE t.id = 'b-restore'",
            DEFINITION + "REPLACE(v.definition, '\"defaultValue\":\"5\"', '\"defaultValue\":\"x\"')"
                + " WHERE t.id = 'b-restore'",
            DEFINITION + "'nonsense' WHERE t.id = 'b-restore'",
            DEFINITION + "'null' WHERE t.id = 'b-restore'",
            "UPDATE tools SET scope_id = 'tool:b-other' WHERE id = 'b-restore'",
            // Its own scope is still there, but the tool isn't in it
            "UPDATE tools SET scope_id = 'system:b/b5' WHERE id = 'b-restore'",
            "UPDATE scopes SET parent_id = 'zone:a' WHERE id = 'system:b/b5'");
    try {
      for (String change : changes) {
        importTools(file);
        strings(
            "INSERT INTO scopes (id, kind, parent_id, name, retired)"
                + " VALUES ('tool:b-other', 'TOOL', 'system:b/b5', 'x', 0)"
                + " ON DUPLICATE KEY UPDATE retired = 0");
        String stored = "SELECT CONCAT(v.definition, t.scope_id, s.parent_id) FROM tools t JOIN tool_versions v"
            + " ON v.tool_id = t.id AND v.version = t.version JOIN scopes s ON s.id = 'system:b/b5'"
            + " WHERE t.id = 'b-restore'";
        List<String> before = strings(stored);
        strings(change);
        assertNotEquals(before, strings(stored), change);
        // Asked for at each start of the gateway
        assertEquals(List.of(), new ToolStore(context.getBean(Database.class)).podmanAccounts().join());
        assertFalse(offered(bob).contains("b-restore") || offered(bob).contains("b-other"), change);
        assertTrue(offered(bob).startsWith("a-status a-verify-support"), change);
        assertMayLaunch(false, "b-restore", null);
        assertMayLaunch(false, "b-other", null);
        // People says the same, and still explains the others
        JsonNode access = get(alice, "/admin/people/" + userId("bob@example.com"));
        for (JsonNode launch : access.get("launches")) {
          String id = launch.get("tool").get("id").asString();
          assertFalse((id.equals("b-restore") || id.equals("b-other")) && launch.get("allowed").asBoolean(), change);
        }
        assertTrue(launchOf(access, "a-verify-support").get("allowed").asBoolean(), change);
        if (change.contains("WHERE id = 'system:b/b5'")) {
          // B5 itself is damaged, so b-report in it can't be launched either
          assertFalse(offered(bob).contains("b-report"), change);
          for (JsonNode launch : access.get("launches")) {
            assertNotEquals("b-report", launch.get("tool").get("id").asString(), change);
          }
        } else {
          assertTrue(launchOf(access, "b-report").get("allowed").asBoolean(), change);
        }
        assertFalse(access.toString().contains("Exception"), change);
      }
      // Importing it again is enough
      importTools(file);
      String others = "a-status a-verify-support b-report";
      assertEquals(file.equals(withSupport(SUPPORT)) ? others : others + " b-restore", offered(bob));

      // Not in a system or zone that's retired, which an import never leaves so, and People agrees. Nor are its
      // recordings seen, as they go by launch: once it's active again, they are
      String recorded = record(bob, "b-report", "{}");
      for (String scope : List.of("system:b/b5", "zone:b")) {
        strings("UPDATE scopes SET retired = 1 WHERE id = ?", scope);
        try {
          assertEquals("a-status a-verify-support", offered(bob), scope);
          assertMayLaunch(false, "b-report", null);
          // Only what's retired: elsewhere in zone b, b-direct may be listed, denied
          for (JsonNode launch : get(alice, "/admin/people/" + userId("bob@example.com")).get("launches")) {
            boolean inZone = launch.get("zone").get("id").asString().equals("b");
            boolean inSystem =
                inZone && launch.hasNonNull("system") && launch.get("system").get("id").asString().equals("b5");
            assertFalse(scope.equals("zone:b") ? inZone : inSystem, scope + ": " + launch);
          }
          assertEquals("none", actions(bob, recorded), scope);
        } finally {
          strings("UPDATE scopes SET retired = 0 WHERE id = ?", scope);
        }
        assertEquals("REPLAY DOWNLOAD", actions(bob, recorded), scope);
      }
      assertEquals(file.equals(withSupport(SUPPORT)) ? others : others + " b-restore", offered(bob));

      // Unless that can't tell which zone it was in
      strings("UPDATE scopes SET parent_id = 'tool:b-report' WHERE id = 'tool:b-restore'");
      assertEquals(others, offered(bob));
      assertMayLaunch(false, "b-restore", null);
      // Only that tool: the others' recordings are still seen, by every request that has them
      assertEquals(200, send(bob, "GET", "/api/v1/tools", null, false).statusCode());
      assertEquals(200, send(bob, "GET", "/api/v1/recordings?limit=100", null, false).statusCode());
      assertEquals("REPLAY DOWNLOAD", actions(bob, recorded));
      assertEquals(200, send(alice, "GET", "/api/v1/admin/people/" + userId("bob@example.com"), null, false).statusCode());
      List<String> refused = load(context.getBean(Database.class), file);
      assertEquals("1", refused.get(0));
      assertTrue(refused.get(1).contains("tool b-restore isn't in a zone or system"), refused.get(1));
    } finally {
      strings("UPDATE scopes SET parent_id = 'system:b/b5' WHERE id = 'tool:b-restore'");
      importTools(tools);
      // Made here, without a tool: no export would work with it there
      strings("DELETE FROM scopes WHERE id = 'tool:b-other'");
    }
  }

  @Test
  void whatIsRunningGoesOnWithoutThePermission() throws Exception {
    String id = launch(bob, "cat", "{}");
    Browser browser = new Browser(bob, id);
    String without = tools.replace("/bin/cat" + STAFF, "/bin/cat }");
    try {
      importTools(without);
      assertEquals("none", group(bob, "cat"));
      assertEquals(403, post(bob, "cat", "{}").statusCode());
      // Longer than it takes to end those of disabled users
      Thread.sleep(6000);
      browser.type("still here\r");
      browser.expect("still here\r\nstill here\r\n");
      browser.leave();
      await("it's detached", () -> state(id).equals("DETACHED"));
      browser = new Browser(bob, id);
      browser.expect("still here\r\nstill here\r\n");
      importTools(without.replace("displayName: Bob,", "displayName: Bob, enabled: false,"));
      assertEquals(1000, browser.closed.get(15, TimeUnit.SECONDS));
      assertEquals("USER_DISABLED", get(alice, "/terminals/" + id).get("terminationReason").asString());
    } finally {
      importTools(tools);
    }
  }

  @Test
  void keepsPermissionsOfWhatIsRetired() throws Exception {
    String stored =
        "SELECT CONCAT_WS(' ', role_id, scope_id, decision) FROM launch_role_rules"
            + " WHERE scope_id IN ('tool:b-restore', 'tool:a-verify', 'tool:a-verify-support') ORDER BY scope_id";
    String retired =
        withSupport(SUPPORT).replaceAll("(?m)^.*id: b-restore.*\n", "");
    try {
      importTools(withSupport(SUPPORT));
      List<String> before = strings(stored);
      assertEquals(
          List.of("support tool:a-verify DENY", "support tool:a-verify-support ALLOW", "support tool:b-restore DENY"),
          before);
      String kept = "Kept permissions of what's retired: support on tool:b-restore (launch: deny)";
      String summary = importTools(retired);
      assertTrue(summary.endsWith(kept), summary);
      // Said once, and kept by later imports too
      assertFalse(importTools(retired).contains("Kept"));
      assertEquals(before, strings(stored));

      // Back with its rule
      summary = importTools(withSupport(SUPPORT));
      assertTrue(summary.endsWith("Back again: tool:b-restore"), summary);
      assertFalse(summary.contains("Dropped"), summary);
      assertEquals("a-status a-verify-support b-report", offered(bob));

      // And without it: it's inherited again, which the summary and the audit log say
      importTools(retired);
      String dropped = "Dropped permissions of what's back, as the file doesn't have them: ";
      summary = importTools(withSupport(SUPPORT).replace(RESTORE_DENIED, "default: 5 } } }"));
      assertTrue(summary.contains(dropped + "support on tool:b-restore (launch: deny). "), summary);
      assertEquals("a-status a-verify-support b-report b-restore", offered(bob));
      assertEquals(
          List.of(summary),
          strings("SELECT details FROM audit_events WHERE event_type = 'IMPORT' ORDER BY occurred_at DESC LIMIT 1"));

      // A variant that goes is retired, with its rules: here support may launch the base as it is instead
      summary = importTools(
          withSupport(SUPPORT).replaceAll(VARIANT, "").replace(VERIFY_DENIED, VERIFY_DENIED.replace("deny", "allow")));
      assertTrue(summary.contains("Retired: tool:a-verify-support. Kept permissions of what's retired: everyone on"
          + " tool:a-verify-support (launch: deny, roles: replace, users: replace), support on tool:a-verify-support"
          + " (launch: allow)"), summary);
      assertEquals("a-status a-verify b-report", offered(bob));
      assertMayLaunch(true, "a-verify", "production");
      assertMayLaunch(false, "a-verify-support", "reporting");
      // And back, it's the same variant again
      importTools(withSupport(SUPPORT));
      assertEquals("a-status a-verify-support b-report", offered(bob));

      // A role that's gone takes all of it along. Another one with its name has only what the file says
      importTools(retired);
      importTools(tools);
      assertEquals(List.of(), strings(stored));
      summary = importTools(onlyB5(withSupport(SUPPORT)));
      assertFalse(summary.contains("Dropped"), summary);
      assertEquals("b-report b-restore", offered(bob));
    } finally {
      importTools(tools);
    }
  }

  /** Support may launch only what's in B5: nothing else of its rules is left. */
  private static String onlyB5(String file) {
    String only =
        file.replace(ZONE_A, "a: { name: Zone A,")
            .replace(A3, "a3: { name: System A3 }")
            .replace(ZONE_B, "b: { name: Zone B,")
            .replace(VERIFY_DENIED, "")
            .replaceAll(VARIANT, "")
            .replace(RESTORE_DENIED, "default: 5 } } }");
    assertEquals(1, only.split("support: allow", -1).length - 1, only);
    assertFalse(only.contains("support: deny"), only);
    return only;
  }

  /**
   * Bob's role in the design's acceptance cases, a reviewer: he sees everyone's recordings of what he may launch. Alice
   * launches everything there, as operators may launch all of zones a, b and c.
   */
  private static final String REVIEWERS =
      """
      roles:
        support:
          reviewer: true
        operators:
      """;

  private static String withReviewers(String reviewers) {
    String file = withSupport(reviewers)
        .replace(ZONE_A, ZONE_A.replace("support: allow", "support: allow, operators: allow"))
        .replace(ZONE_B, ZONE_B.replace("support: deny", "support: deny, operators: allow"))
        .replace("c: { name: Zone C, ", "c: { name: Zone C, launch: { roles: { rules: { operators: allow } } }, ")
        .replace("displayName: Alice, roles: [staff, admin]", "displayName: Alice, roles: [staff, admin, operators]");
    assertEquals(3, file.split("operators: allow", -1).length - 1, file);
    return file;
  }

  /** The id of the recording. */
  private static String record(HttpClient user, String tool, String params) throws Exception {
    String terminal = launch(user, tool, params);
    awaitRecording(terminal, "COMPLETE");
    return recordingOf(terminal);
  }

  /**
   * What the user's roles let them do with it, according to every request there is. An admin sees every recording, and
   * may delete it, but gets no more by that.
   */
  private static String actions(HttpClient user, String recording) throws Exception {
    String path = "/api/v1/recordings/" + recording;
    HttpResponse<String> response = send(user, "GET", path, null, false);
    String all = response.statusCode() == 404 ? "none" : actions(Json.MAPPER.readTree(response.body()));
    String listed = "none";
    for (JsonNode each : get(user, "/recordings?limit=100").get("items")) {
      listed = each.get("id").asString().equals(recording) ? actions(each) : listed;
    }
    assertEquals(all, listed);
    boolean seen = !all.equals("none");
    assertEquals(seen && get(user, "/me").get("admin").asBoolean(), all.endsWith("DELETE"), all);
    String actions = all.equals("DELETE") ? "none" : all.replace(" DELETE", "");
    int replay = send(user, "GET", path + "/content", null, false).statusCode();
    int download = send(user, "GET", path + "/download", null, false).statusCode();
    int refused = seen ? 403 : 404;
    assertEquals(actions.equals("none") ? refused : 200, replay);
    assertEquals(actions.contains("DOWNLOAD") ? 200 : refused, download);
    // The terminal's response has the recording only if it may be replayed, but always says that there is one
    String terminal = strings("SELECT terminal_id FROM recordings WHERE id = ?", recording).get(0);
    HttpResponse<String> its = send(user, "GET", "/api/v1/terminals/" + terminal, null, false);
    if (its.statusCode() == 200) {
      JsonNode found = Json.MAPPER.readTree(its.body());
      assertEquals(!actions.equals("none"), found.hasNonNull("recordingId"), its.body());
      assertTrue(found.get("recorded").asBoolean());
    }
    return actions;
  }

  private static String actions(JsonNode recording) {
    List<String> actions = new ArrayList<>();
    recording.get("actions").forEach(action -> actions.add(action.asString()));
    return String.join(" ", actions);
  }

  /**
   * Support is a reviewer: Bob sees everyone's recordings of the tools he may launch now, and nobody's of the others. A
   * recording goes by its tool, wherever that was then.
   */
  @Test
  void rolesDecideAboutEachRecording() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      // Bob's own: seeing is replay and both downloads
      assertEquals("REPLAY DOWNLOAD", actions(bob, record(bob, "a-status", "{}")));
      assertEquals("REPLAY DOWNLOAD", actions(bob, record(bob, "a-verify-support", "{\"database\":\"reporting\"}")));
      // His colleague's: of what he may launch
      Map<String, String> hers = new java.util.TreeMap<>();
      for (String tool : List.of("a-status", "a-other", "b-direct", "b-report", "b-restore", "c-tool")) {
        hers.put(tool, record(alice, tool, "{}"));
        assertEquals("REPLAY DOWNLOAD", actions(alice, hers.get(tool)), "a reviewer, through admin");
      }
      Set<String> his = Set.of("a-status", "b-report");
      hers.forEach((tool, id) -> assertActions(his.contains(tool) ? "REPLAY DOWNLOAD" : "none", id));
      // Seeing someone else's is replaying and downloading it, as a file the same as what's replayed
      String path = "/api/v1/recordings/" + hers.get("b-report");
      HttpResponse<String> downloaded = send(bob, "GET", path + "/download", null, false);
      assertEquals(200, downloaded.statusCode(), downloaded.body());
      assertEquals(send(bob, "GET", path + "/content", null, false).body(), downloaded.body());
      assertEquals(
          "attachment; filename=\"recording-" + hers.get("b-report") + ".cast\"",
          downloaded.headers().firstValue("Content-Disposition").orElseThrow());

      // Moved where he may not launch them, he sees none of them, earlier ones included
      String moved =
          withReviewers(REVIEWERS).replace("b-restore, zone: b, system: b5", "b-restore, zone: b, system: b6")
              .replace("b-report, zone: b, system: b5", "b-report, zone: b, system: b6");
      importTools(moved);
      hers.forEach((tool, id) -> assertActions(tool.equals("a-status") ? "REPLAY DOWNLOAD" : "none", id));
      assertActions("none", record(alice, "b-report", "{}"));
      // A tool he may launch there: all of its recordings, also those from before it moved
      importTools(
          withReviewers(REVIEWERS).replace(RESTORE_DENIED, RESTORE_DENIED.replace("deny", "allow"))
              .replace("b-restore, zone: b, system: b5", "b-restore, zone: b, system: b6"));
      assertActions("REPLAY DOWNLOAD", hers.get("b-restore"));
      assertActions("REPLAY DOWNLOAD", record(alice, "b-restore", "{}"));

      // The next request has the new rights: without its reviewer flag, support makes users only
      importTools(withReviewers(REVIEWERS.replace("  support:\n    reviewer: true\n", "  support: {}\n")));
      hers.values().forEach(id -> assertActions("none", id));
    } finally {
      importTools(tools);
    }
  }

  /** Each request looks it up. It gives no other rights, and nor does the setting. */
  @Test
  void rolesMakeAdmins() throws Exception {
    try {
      String without = withReviewers(REVIEWERS);
      String with = without.replace("  support:\n", "  support:\n    admin: true\n");
      assertNotEquals(without, with);
      importTools(without);
      assertFalse(get(bob, "/me").get("admin").asBoolean());
      String hers = record(alice, "c-tool", "{}");
      String running = launch(alice, "b-direct", "{}");
      String tools = get(bob, "/tools").toString();
      assertActions("none", hers);

      String summary = importTools(with);
      assertTrue(summary.endsWith(". Roles whose users are now admins: support"), summary);
      assertTrue(get(bob, "/me").get("admin").asBoolean());
      assertActions("none", hers);
      assertEquals(tools, get(bob, "/tools").toString());
      assertEquals(404, send(bob, "GET", "/api/v1/terminals/" + running, null, false).statusCode());
      assertEquals(404, send(bob, "DELETE", "/api/v1/terminals/" + running, null, true).statusCode());
      assertFalse(importTools(with).contains("admins"));

      // The role is still there, but he isn't in it any more
      importTools(with.replace("displayName: Bob, roles: [", "displayName: Bob, roles: [] } #"));
      assertFalse(get(bob, "/me").get("admin").asBoolean());
      importTools(with);
      assertTrue(get(bob, "/me").get("admin").asBoolean());
      summary = importTools(without);
      assertTrue(summary.endsWith(". Roles whose users are no longer admins: support"), summary);
      assertFalse(get(bob, "/me").get("admin").asBoolean());
    } finally {
      importTools(tools);
    }
  }

  private static HttpResponse<String> delete(HttpClient user, String recording, String reason) throws Exception {
    String body = Json.MAPPER.writeValueAsString(Map.of("reason", reason));
    return send(user, "POST", "/api/v1/recordings/" + recording + "/deletion", body, true);
  }

  private static JsonNode recording(HttpClient user, String id) throws Exception {
    return get(user, "/recordings/" + id);
  }

  private static List<String> deletions(String recording) {
    return strings(
        "SELECT CONCAT(outcome, ' ', details) FROM audit_events WHERE event_type = 'DELETE_RECORDING' AND details LIKE ?"
            + " ORDER BY occurred_at, outcome",
        recording + "%");
  }

  private static Path recordingFile(String recording) {
    return context.getBean(TerminaliaProperties.class).recordings().directory().resolve(recording + ".cast.enc");
  }

  /** Bob is an admin in it, whose roles let him see nothing of what Alice runs in zone c. */
  private static String withBobAsAdmin() {
    return withReviewers(REVIEWERS).replace("  support:\n", "  support:\n    admin: true\n");
  }

  @Test
  void onlyAdminsDeleteRecordings() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String hers = record(alice, "c-tool", "{}");
      String his = record(bob, "a-status", "{}");
      // Not even his own, and he isn't told that there's another
      assertEquals(403, delete(bob, his, "Mine").statusCode());
      assertEquals(404, delete(bob, hers, "Hers").statusCode());
      String unknown = "00000000-0000-0000-0000-000000000000";
      assertEquals(404, delete(bob, unknown, "").statusCode());
      assertEquals(send(bob, "GET", "/api/v1/recordings/" + hers, null, false).body().replace(hers, unknown),
          send(bob, "GET", "/api/v1/recordings/" + unknown, null, false).body());
      await("they're audited", () -> deletions(his).equals(List.of("DENIED " + his)));
      await("they're audited", () -> deletions(hers).equals(List.of("DENIED " + hers)));
      assertTrue(Files.exists(recordingFile(his)) && Files.exists(recordingFile(hers)));

      importTools(withBobAsAdmin());
      // Enough to tell which it is, but no more
      assertActions("none", hers);
      JsonNode shown = recording(bob, hers);
      assertEquals("Alice", shown.get("userName").asString());
      assertTrue(shown.get("recordingRequired").asBoolean());
      assertFalse(shown.has("deletion"));
      // Also what only looks empty: a non-breaking space, a zero-width one, a soft hyphen, a filler, a blank Braille cell
      List<String> empty = List.of("", "  ", "\u00A0", "\u200B\u2060", "\u00AD\uFEFF", "\u3164", "\u2800", "\t.\n");
      for (String none : empty) {
        HttpResponse<String> refused = delete(bob, hers, none);
        assertEquals(400, refused.statusCode());
        assertTrue(refused.body().contains("\"field\":\"reason\""), refused.body());
      }
      assertEquals(400, delete(bob, hers, "x".repeat(1001)).statusCode());
      assertEquals(
          403, send(bob, "POST", "/api/v1/recordings/" + hers + "/deletion", "{\"reason\":\"x\"}", false).statusCode());
      assertFalse(recording(bob, hers).has("deletion"));

      HttpResponse<String> deleted = delete(bob, hers, " Shows a \"password\" ");
      assertEquals(200, deleted.statusCode(), deleted.body());
      JsonNode what = Json.MAPPER.readTree(deleted.body());
      assertEquals("Bob", what.get("deletion").get("deletedBy").asString());
      assertTrue(what.get("deletion").get("fileDeleted").asBoolean());
      assertEquals(0, what.get("actions").size());
      assertFalse(Files.exists(recordingFile(hers)));
      List<String> audited = new ArrayList<>(List.of("ALLOWED " + hers + ": Shows a \"password\"", "DENIED " + hers));
      audited.addAll(Collections.nCopies(empty.size(), "DENIED " + hers + ": no reason given"));
      await("all are audited", () -> deletions(hers).stream().sorted().toList().equals(audited));
      // Everyone who could see it sees what became of it, also in the list, but can't open it
      for (HttpClient user : List.of(alice, bob)) {
        assertEquals(what, recording(user, hers));
        JsonNode listed = null;
        for (JsonNode each : get(user, "/recordings?limit=100").get("items")) {
          listed = each.get("id").asString().equals(hers) ? each : listed;
        }
        assertEquals(what, listed);
      }
      for (String how : List.of("/content", "/download")) {
        // Bob has no right to it, and Alice only to replay it
        assertEquals(403, send(bob, "GET", "/api/v1/recordings/" + hers + how, null, false).statusCode());
      }
      assertEquals(410, send(alice, "GET", "/api/v1/recordings/" + hers + "/content", null, false).statusCode());
      String terminal = strings("SELECT terminal_id FROM recordings WHERE id = ?", hers).get(0);
      JsonNode its = get(alice, "/terminals/" + terminal);
      assertFalse(its.hasNonNull("recordingId"));
      assertTrue(its.get("recorded").asBoolean());
      assertEquals(409, delete(bob, hers, "Again").statusCode());
      await("that too", () -> deletions(hers).contains("DENIED " + hers + ": already deleted or expired"));

      // What it was at launch counts, whatever the tool is now
      strings("UPDATE terminals SET recording_required = 0 WHERE id = (SELECT terminal_id FROM recordings WHERE id = ?)", his);
      assertEquals(200, send(bob, "POST", "/api/v1/recordings/" + his + "/deletion", "{}", true).statusCode());
      assertTrue(deletions(his).contains("ALLOWED " + his));
      assertEquals(410, send(bob, "GET", "/api/v1/recordings/" + his + "/download", null, false).statusCode());
    } finally {
      importTools(tools);
    }
  }

  @Test
  void deletesOnlyWhatIsFinished() throws Exception {
    String running = launch(bob, "cat", "{}");
    String recording = recordingOf(running);
    HttpResponse<String> refused = delete(alice, recording, "Too early");
    assertEquals(409, refused.statusCode());
    assertTrue(refused.body().contains("still_recording"), refused.body());
    terminate(bob, running);
    awaitRecording(running, "COMPLETE");
    await("it's audited", () -> deletions(recording).equals(List.of("DENIED " + recording + ": still being recorded")));

    // Also what can't be read. Of two at once, only one is told that they did it
    strings("UPDATE recordings SET state = 'UNREADABLE', size_bytes = NULL, duration_millis = NULL WHERE id = ?", recording);
    var both =
        IntStream.range(0, 2)
            .mapToObj(
                i ->
                    CompletableFuture.supplyAsync(
                        () -> {
                          try {
                            return delete(alice, recording, "At once").statusCode();
                          } catch (Exception e) {
                            throw new CompletionException(e);
                          }
                        }))
            .toList();
    assertEquals(List.of(200, 409), both.stream().map(CompletableFuture::join).sorted().toList());
    List<String> audited =
        List.of(
            "ALLOWED " + recording + ": At once", "DENIED " + recording + ": already deleted or expired",
            "DENIED " + recording + ": still being recorded");
    await("both are audited", () -> deletions(recording).stream().sorted().toList().equals(audited));
    // The next start doesn't try to read it again
    assertFalse(context.getBean(TerminalStore.class).unfinishedRecordings().join().contains(recording));

    String expired = record(bob, "leaky", "{}");
    strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", expired);
    assertEquals(404, delete(alice, expired, "Too late").statusCode());
  }

  /** It's done once it's committed, so the admin must be told so. */
  @Test
  void aDeletionSucceedsAlsoIfTheRecordingExpiresMeanwhile() throws Exception {
    String id = record(bob, "casual", "{}");
    Path storageId = recordingFile(id).resolveSibling("storage-id");
    Path kept = storageId.resolveSibling("storage-id.kept");
    Files.move(storageId, kept);
    try {
      // The disk stalls: reading this blocks for as long as nobody writes to it
      assertEquals(0, new ProcessBuilder("mkfifo", storageId.toString()).start().waitFor());
      var response =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return delete(alice, id, "In time");
                } catch (Exception e) {
                  throw new CompletionException(e);
                }
              });
      await("it's marked", () -> !strings("SELECT id FROM recordings WHERE id = ? AND deleted_at IS NOT NULL", id).isEmpty());
      strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", id);
      HttpResponse<String> deleted = response.get(10, TimeUnit.SECONDS);
      assertEquals(200, deleted.statusCode(), deleted.body());
      JsonNode deletion = Json.MAPPER.readTree(deleted.body()).get("deletion");
      assertEquals("Alice", deletion.get("deletedBy").asString());
      assertFalse(deletion.get("fileDeleted").asBoolean());
    } finally {
      // Opened for both, so this doesn't wait for a reader
      try (var pipe = Files.newByteChannel(storageId, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
        pipe.write(ByteBuffer.wrap(Files.readAllBytes(kept)));
      }
      Files.move(kept, storageId, StandardCopyOption.REPLACE_EXISTING);
    }
    await("the disk goes on", () -> !Files.exists(recordingFile(id)));
    context.getBean(TerminalManager.class).deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
    assertEquals(List.of(), strings("SELECT id FROM recordings WHERE id = ?", id));
    assertEquals(List.of("ALLOWED " + id + ": In time"), deletions(id));
  }

  @Test
  void deletesTheFileOnceItsDiskIsBack() throws Exception {
    Path directory = context.getBean(TerminaliaProperties.class).recordings().directory();
    Path away = directory.resolveSibling("recordings-away");
    String kept = record(bob, "casual", "{}");
    String expiring = record(bob, "casual", "{}");
    Files.move(directory, away);
    try {
      Files.createDirectory(directory);
      for (String id : List.of(kept, expiring)) {
        HttpResponse<String> deleted = delete(alice, id, "");
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertFalse(Json.MAPPER.readTree(deleted.body()).get("deletion").get("fileDeleted").asBoolean());
        assertEquals(410, send(bob, "GET", "/api/v1/recordings/" + id + "/content", null, false).statusCode());
      }
      context.getBean(TerminalManager.class).deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
      // Another disk
      Files.writeString(directory.resolve("storage-id"), "00000000-0000-0000-0000-000000000000");
      context.getBean(TerminalManager.class).deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
      assertFalse(recording(bob, kept).get("deletion").get("fileDeleted").asBoolean());
      Files.delete(directory.resolve("storage-id"));
      Files.delete(directory);
    } finally {
      Files.move(away, directory);
    }
    assertTrue(Files.exists(recordingFile(kept)) && Files.exists(recordingFile(expiring)));
    strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", expiring);

    // By another manager, as after a restart
    withRecordings(
        "never",
        (manager, user, store) -> {
          manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
          assertFalse(Files.exists(recordingFile(kept)) || Files.exists(recordingFile(expiring)));
          assertEquals(List.of(), store.deletedWithFiles().join());
        });
    assertTrue(recording(bob, kept).get("deletion").get("fileDeleted").asBoolean());
    assertEquals(List.of(), strings("SELECT id FROM recordings WHERE id = ?", expiring));
    assertEquals(List.of("ALLOWED " + expiring), deletions(expiring));
    // Then this one expires like any other
    strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", kept);
    context.getBean(TerminalManager.class).deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
    assertEquals(List.of(), strings("SELECT id FROM recordings WHERE id = ?", kept));
  }

  /** Alice, in the settings of these tests. An import that forgets or disables her can't lock everyone out. */
  @Test
  void theAdminOfTheSettingsCanAlwaysSignIn() throws Exception {
    Database database = context.getBean(Database.class);
    String id = get(alice, "/me").get("id").asString();
    try {
      assertTrue(get(alice, "/me").get("admin").asBoolean());
      for (String file :
          List.of(
              tools.replace("displayName: Alice,", "displayName: Alice, enabled: false,"),
              tools.replaceAll("(?m)^ *- \\{ certIdentity: alice@example.com.*\n", ""))) {
        assertNotEquals(tools, file);
        // Directly, as if the import didn't have the setting
        importTools(file);
        assertEquals(List.of("0"), strings("SELECT CAST(enabled AS CHAR) FROM users WHERE id = ?", id));
        JsonNode me = get(alice, "/me");
        assertEquals(id, me.get("id").asString());
        assertTrue(me.get("admin").asBoolean());
        assertEquals(Set.of(), context.getBean(UserStore.class).disabled(Set.of(id)).join());
        assertEquals(Set.of(id), new UserStore(database, null).disabled(Set.of(id)).join());
        assertFalse(new UserStore(database, null).byIdentity("alice@example.com").join().orElseThrow().enabled());
      }
      // Without any role, so she can't launch or see anything more
      assertEquals(0, get(alice, "/me").get("roles").size());
      assertEquals(0, get(alice, "/tools").get("items").size());

      // The command has the setting
      String missing = tools.replaceAll("(?m)^ *- \\{ certIdentity: alice@example.com.*\n", "");
      assertEquals("0", load(database, missing, "alice@example.com").get(0));
      assertEquals(List.of("1"), strings("SELECT CAST(enabled AS CHAR) FROM users WHERE id = ?", id));
      String disabled = tools.replace("displayName: Alice,", "displayName: Alice, enabled: false,");
      List<String> refused = load(database, disabled, "alice@example.com");
      assertEquals("1", refused.get(0));
      assertTrue(refused.get(1).contains("nothing was changed: user alice@example.com can't be disabled"), refused.get(1));
      assertEquals(List.of("1"), strings("SELECT CAST(enabled AS CHAR) FROM users WHERE id = ?", id));
      // Unless she is already, as an export of the database then says
      importTools(disabled);
      assertEquals(List.of("0"), strings("SELECT CAST(enabled AS CHAR) FROM users WHERE id = ?", id));
      List<String> kept = load(database, disabled, "alice@example.com");
      assertEquals("0", kept.get(0), kept.get(1));
      assertTrue(kept.get(1).startsWith("Already current"), kept.get(1));
      assertTrue(get(alice, "/me").get("admin").asBoolean());
      importTools(tools);

      // Even the longest ones fit, whose names don't
      for (int length : List.of(256, 512)) {
        String identity = "spiffe://" + "😀".repeat(length - 9);
        List<String> added = load(database, tools, identity);
        assertEquals("0", added.get(0), added.get(1));
        assertTrue(new UserStore(database, identity).byIdentity(identity).join().orElseThrow().admin());
      }

      // Exactly as in the certificate, though the database finds these equal
      assertTrue(new UserStore(database, null).byIdentity("alice@example.com ").join().isEmpty());
      assertFalse(new UserStore(database, "alice@example.com ").byIdentity("alice@example.com").join().orElseThrow().admin());
      importTools(tools);
    } finally {
      importTools(tools);
    }
  }

  @Test
  void aFilterNeverDecidesAboutRights() throws Exception {
    try {
      // His own of c-tool, which he then may no longer launch: he doesn't see it, whatever he filters by
      importTools(withReviewers(REVIEWERS).replace("{ operators: allow } } }, systems: { c1", "{ operators: allow, support: allow } } }, systems: { c1"));
      String his = record(bob, "c-tool", "{}");
      importTools(withReviewers(REVIEWERS));
      String hers = record(alice, "b-report", "{}");
      assertActions("none", his);
      assertActions("REPLAY DOWNLOAD", hers);
      String bobId = get(bob, "/me").get("id").asString();
      String aliceId = get(alice, "/me").get("id").asString();
      for (String space : List.of("", "%20", "%20%20", "%09", "%00")) {
        for (String tool : List.of("&toolId=c-tool", "&toolId=c-tool%20")) {
          HttpResponse<String> response =
              send(bob, "GET", "/api/v1/recordings?limit=1&userId=" + bobId + space + tool, null, false);
          assertFalse(response.body().contains(his), response.body());
          assertFalse(response.body().contains("nextCursor\":\""), response.body());
        }
        assertFalse(get(bob, "/recordings?limit=100&userId=" + bobId + space.replace("%00", "")).toString().contains(his));
      }
      assertTrue(get(bob, "/recordings?limit=100&userId=" + aliceId).toString().contains(hers));
    } finally {
      importTools(tools);
    }
  }

  private static void assertActions(String expected, String recording) {
    try {
      assertEquals(expected, actions(bob, recording), recording);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  /** Someone sees their own recordings only of the tools they may launch now. */
  @Test
  void ownRecordingsFollowLaunch() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String his = record(bob, "a-status", "{}");
      assertActions("REPLAY DOWNLOAD", his);
      String noZoneA = withReviewers(REVIEWERS).replace("support: allow, operators: allow", "operators: allow");
      assertNotEquals(withReviewers(REVIEWERS), noZoneA);
      importTools(noZoneA);
      assertActions("none", his);
      importTools(withReviewers(REVIEWERS));
      assertActions("REPLAY DOWNLOAD", his);
    } finally {
      importTools(tools);
    }
  }

  /** Nobody sees recordings of a retired tool, or of one in what's retired, or without a role that lets them launch it. */
  @Test
  void hidesRecordingsOfWhatIsRetired() throws Exception {
    String exception = "support on tool:b-restore (launch: deny)";
    String retired = withReviewers(REVIEWERS).replaceAll("(?m)^.*id: b-restore.*\n", "");
    try {
      importTools(withReviewers(REVIEWERS));
      String restore = record(alice, "b-restore", "{}");
      String report = record(alice, "b-report", "{}");
      assertActions("none", restore);
      assertActions("REPLAY DOWNLOAD", report);
      // Its launch rules are kept, and said so once
      String summary = importTools(retired);
      assertTrue(summary.endsWith("Kept permissions of what's retired: " + exception), summary);
      assertFalse(importTools(retired).contains("Kept"));

      String noReport = withReviewers(REVIEWERS).replaceAll("(?m)^.*id: b-report.*\n", "");
      importTools(noReport);
      assertActions("none", report);
      assertEquals("none", actions(alice, report));
      importTools(withReviewers(REVIEWERS));
      assertActions("REPLAY DOWNLOAD", report);

      // Nor when its system and zone are gone
      importTools(withReviewers(REVIEWERS).replaceAll("(?m)^ *(b: |- \\{ id: b-).*\n", ""));
      assertActions("none", report);
      assertEquals("none", actions(alice, report));

      // Nor without the role
      importTools(tools);
      assertActions("none", report);
      importTools(withReviewers("roles:\n  support: {}\n  operators:\n"));
      // Back, he may launch it, but as a user sees only his own
      assertActions("none", report);
    } finally {
      importTools(tools);
    }
  }

  /** The same, with Restore in the file as retired: the file keeps its rules. */
  @Test
  void keepsTheRulesOfWhatIsListedAsRetired() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String restore = record(alice, "b-restore", "{}");
      String file = exported();
      assertTrue(file.startsWith("format: 3\n"), file);
      assertTrue(file.contains("  support:\n    reviewer: true\n"), file);
      String retired = file.replaceFirst("(- id: b-restore\n(  .*\n)*?  system: b5\n)", "$1  retired: true\n");
      assertNotEquals(file, retired);
      assertTrue(importTools(retired).contains("Retired: tool:b-restore"));
      assertActions("none", restore);
      assertEquals("none", group(bob, "b-restore"));
      // Exported, it's there as it is, and again it changes nothing
      String again = exported();
      assertTrue(again.contains("  system: b5\n  retired: true\n"), again);
      // Read as YAML: of its own entry, not anything a pattern could reach across the file
      List<String> restoreRules = new ArrayList<>();
      for (JsonNode tool : new YAMLMapper().readTree(again).get("tools")) {
        if (tool.get("id").asString().equals("b-restore")) {
          restoreRules.add(tool.at("/launch/roles/rules/support").asString());
        }
      }
      assertEquals(List.of("deny"), restoreRules, again);
      assertEquals("Already current", importTools(again));

      // Back, with its Deny: Bob still sees none of it
      String back = again.replace("  system: b5\n  retired: true\n", "  system: b5\n");
      assertNotEquals(again, back);
      assertTrue(importTools(back).contains("Back again: tool:b-restore"));
      assertActions("none", restore);
      assertEquals("REPLAY DOWNLOAD", actions(alice, restore));
    } finally {
      importTools(tools);
    }
  }

  private static List<String> export(Path file) {
    var out = new java.io.ByteArrayOutputStream();
    var print = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    int code = ExportCommand.export(context.getBean(Database.class), file, print, print);
    return List.of(String.valueOf(code), out.toString(StandardCharsets.UTF_8));
  }

  /** What's in the database now, as a file. */
  private static String exported() throws IOException {
    Path file = directory.resolve("export-" + UUID.randomUUID() + ".yaml");
    List<String> done = export(file);
    assertEquals("0", done.get(0), done.get(1));
    return Files.readString(file);
  }

  @Test
  void exportsWhatAnImportTakesBackUnchanged() throws Exception {
    importTools(tools);
    Path file = directory.resolve("export-" + UUID.randomUUID() + ".yaml");
    List<String> done = export(file);
    assertEquals("0", done.get(0), done.get(1));
    String revision = strings("SELECT CONCAT(revision, '-', revision_id) FROM configuration").get(0);
    assertEquals("Exported revision: " + revision + " to " + file + "\n", done.get(1));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    String yaml = Files.readString(file);
    assertTrue(yaml.startsWith("format: 3\nrevision: " + revision + "\n"), yaml);
    // Referred to, never resolved
    String secret = Files.readString(directory.resolve("dev/secrets/demo-token")).strip();
    assertTrue(yaml.contains("{secret:demo-token}"), yaml);
    assertFalse(yaml.contains(secret), yaml);
    for (String admin : List.of("", "alice@example.com")) {
      List<String> again = load(context.getBean(Database.class), yaml, admin.isEmpty() ? null : admin);
      assertEquals("0", again.get(0), again.get(1));
      assertEquals("Already current: nothing was changed. Revision: " + revision + "\n", again.get(1));
    }

    // Never over a file, nor where a link goes
    assertEquals(List.of("1", file + " exists already. Nothing was exported\n"), export(file));
    assertEquals(yaml, Files.readString(file));
    Path target = directory.resolve("target-" + UUID.randomUUID());
    Path link = Files.createSymbolicLink(directory.resolve("link-" + UUID.randomUUID()), target);
    assertEquals("1", export(link).get(0));
    assertFalse(Files.exists(target));
  }

  /**
   * Both example files, each imported into a database of its own, exported as an operator would, and imported again: the
   * export has all of the file, and neither it nor the file itself changes anything. Compared as read, since comments
   * and order don't survive.
   */
  @Test
  void theExamplesGoThroughExportAndImport() throws Exception {
    Map<String, String> examples = new java.util.LinkedHashMap<>();
    examples.put("tools", Files.readString(Path.of("examples/tools.yaml")));
    // As dev-setup.sh has it
    examples.put("dev-tools", Files.readString(Path.of("examples/dev-tools.yaml")).replace("@ACCOUNT@", System.getProperty("user.name")));
    for (Map.Entry<String, String> example : examples.entrySet()) {
      String name = "terminalia_example_" + example.getKey().replace('-', '_') + "_" + ProcessHandle.current().pid();
      createDatabase(name);
      try (Database database = database(name)) {
        database.prepare(true).join();
        List<String> imported = load(database, example.getValue());
        assertEquals("0", imported.get(0), example.getKey() + ": " + imported.get(1));
        String revision = rows(database, "SELECT CONCAT(revision, '-', revision_id) FROM configuration").get(0);

        Path file = directory.resolve("example-" + UUID.randomUUID() + ".yaml");
        var out = new java.io.ByteArrayOutputStream();
        var print = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
        assertEquals(0, ExportCommand.export(database, file, print, print), out.toString(StandardCharsets.UTF_8));
        String yaml = Files.readString(file);
        assertTrue(yaml.startsWith("format: 3\nrevision: " + revision + "\n"), yaml);
        ImportFile original = ImportFile.parse(example.getValue());
        ImportFile exported = ImportFile.parse(yaml);
        assertSameFile(example.getKey(), original, exported);
        assertFalse(original.variants().isEmpty() || original.users().isEmpty() || original.launch().isEmpty(), example.getKey());

        for (String again : List.of(yaml, example.getValue())) {
          List<String> unchanged = load(database, again);
          assertEquals(
              List.of("0", "Already current: nothing was changed. Revision: " + revision + "\n"), unchanged, example.getKey());
        }
      } finally {
        strings("DROP DATABASE IF EXISTS " + name);
      }
    }
  }

  /** The same users, roles, zones with their systems, tools, variants and launch rules, in whatever order. */
  private static void assertSameFile(String what, ImportFile expected, ImportFile actual) {
    assertEquals(new HashSet<>(expected.roles()), new HashSet<>(actual.roles()), what + ": roles");
    // A user's roles are written in order
    java.util.function.Function<ImportFile, Set<ImportFile.User>> users = file -> file.users().stream()
        .map(u -> new ImportFile.User(u.certIdentity(), u.displayName(), u.roles().stream().sorted().toList(), u.enabled()))
        .collect(Collectors.toSet());
    assertEquals(users.apply(expected), users.apply(actual), what + ": users");
    java.util.function.Function<ImportFile, Map<String, ImportFile.Zone>> zones = file -> file.zones().stream()
        .map(z -> new ImportFile.Zone(z.id(), z.name(), z.recordingOptional(),
            z.systems().stream().sorted(java.util.Comparator.comparing(ImportFile.SystemGroup::id)).toList(), z.retired()))
        .collect(Collectors.toMap(ImportFile.Zone::id, z -> z));
    assertEquals(zones.apply(expected), zones.apply(actual), what + ": zones");
    java.util.function.Function<ImportFile, Map<String, Tool>> tools =
        file -> file.tools().stream().collect(Collectors.toMap(Tool::id, t -> t));
    assertEquals(tools.apply(expected), tools.apply(actual), what + ": tools");
    assertEquals(expected.paths(), actual.paths(), what + ": paths");
    assertEquals(expected.retired(), actual.retired(), what + ": retired");
    assertEquals(expected.variants(), actual.variants(), what + ": variants");
    assertEquals(expected.launch(), actual.launch(), what + ": launch rules");
  }

  @Test
  void exportsNothingThatsDamaged() throws Exception {
    Map<String, String> damage =
        Map.of(
            DEFINITION + "'nonsense' WHERE t.id = 'digest'", "tool digest: its definition can't be read",
            "UPDATE roles SET reviewer = 2 WHERE id = 'admin'", "role admin: reviewer is 2",
            "UPDATE launch_role_rules SET decision = 'MAYBE' WHERE scope_id = 'tool:cat'",
            "is MAYBE, which isn't one of [ALLOW, DENY]",
            "UPDATE tools SET scope_id = 'zone:general' WHERE id = 'digest'", "tool tool:digest");
    try {
      for (Map.Entry<String, String> each : damage.entrySet()) {
        importTools(tools);
        strings(each.getKey());
        Path file = directory.resolve("export-" + UUID.randomUUID() + ".yaml");
        List<String> refused = export(file);
        assertEquals("1", refused.get(0), each.getKey());
        assertTrue(refused.get(1).startsWith("Nothing was exported: "), refused.get(1));
        assertTrue(refused.get(1).contains(each.getValue()), refused.get(1));
        assertFalse(Files.exists(file));
      }
    } finally {
      importTools(tools);
    }
  }

  /** It waits for a change that's being made, and has all of it. */
  @Test
  void exportsOneRevision() throws Exception {
    importTools(tools);
    Database database = context.getBean(Database.class);
    String bob = strings("SELECT id FROM users WHERE cert_identity = 'bob@example.com'").get(0);
    Promise<Void> release = Promise.promise();
    CountDownLatch holding = new CountDownLatch(1);
    try {
      var edit =
          database.transaction(
              c ->
                  Configuration.lock(c)
                      .compose(
                          locked ->
                              c.preparedQuery("UPDATE users SET display_name = 'Robert' WHERE id = ?")
                                  .execute(Tuple.of(bob))
                                  .map(locked))
                      .compose(
                          locked -> {
                            holding.countDown();
                            return release.future().map(locked);
                          })
                      .compose(
                          locked ->
                              Configuration.commit(
                                  c, locked, Configuration.Source.IMPORT, null,
                                  List.of(
                                      new Configuration.Change(
                                          new Configuration.Item("USER", bob),
                                          "{\"displayName\":{\"before\":\"Bob\",\"after\":\"Robert\"}}")))));
      assertTrue(holding.await(10, TimeUnit.SECONDS));
      Path file = directory.resolve("export-" + UUID.randomUUID() + ".yaml");
      var exporting = CompletableFuture.supplyAsync(() -> export(file));
      Thread.sleep(1500);
      assertFalse(exporting.isDone());
      release.complete();
      Configuration.Revision revision = edit.join();
      List<String> done = exporting.get(20, TimeUnit.SECONDS);
      assertEquals("0", done.get(0), done.get(1));
      String yaml = Files.readString(file);
      assertTrue(yaml.startsWith("format: 3\nrevision: " + revision + "\n"), yaml);
      assertTrue(yaml.contains("displayName: Robert"), yaml);
    } finally {
      release.tryComplete();
      importTools(tools);
    }
  }

  private static String userId(String identity) {
    return strings("SELECT id FROM users WHERE cert_identity = ?", identity).get(0);
  }

  private static int status(HttpClient client, String path) throws Exception {
    return send(client, "GET", "/api/v1" + path, null, false).statusCode();
  }

  private static JsonNode named(JsonNode items, String field, String value) {
    for (JsonNode item : items) {
      if (item.has(field) && item.get(field).asString().equals(value)) {
        return item;
      }
    }
    throw new AssertionError(value + " isn't in " + items);
  }

  private static JsonNode launchOf(JsonNode access, String tool) {
    for (JsonNode launch : access.get("launches")) {
      if (launch.get("tool").get("id").asString().equals(tool)) {
        return launch;
      }
    }
    throw new AssertionError(tool + " isn't in " + access.get("launches"));
  }

  /** Only admins, whoever asks for whom: and from the next request on, once they no longer are. */
  @Test
  void onlyAdminsSeePeople() throws Exception {
    String aliceId = userId("alice@example.com");
    String bobId = userId("bob@example.com");
    for (String path : List.of("/admin/people", "/admin/people/" + aliceId, "/admin/people/nobody")) {
      HttpResponse<String> refused = send(bob, "GET", "/api/v1" + path, null, false);
      assertEquals(403, refused.statusCode(), path + ": " + refused.body());
      assertFalse(refused.body().contains("Alice"), refused.body());
    }
    assertEquals(404, status(alice, "/admin/people/nobody"));
    // The page is only a page: it has nothing of the configuration in it
    HttpResponse<String> page = send(bob, "GET", "/admin", null, false);
    assertEquals(200, page.statusCode());
    assertTrue(page.body().contains("/admin.js") && !page.body().contains("Alice"), page.body());

    // Alice is an admin as the settings name her: her role called admin only lets her manage terminals
    JsonNode people = get(alice, "/admin/people");
    assertEquals(strings("SELECT CONCAT(revision, '-', revision_id) FROM configuration").get(0), people.get("revision").asString());
    assertEquals("alice@example.com", people.get("recoveryAdmin").get("certIdentity").asString());
    assertTrue(people.get("recoveryAdmin").get("stored").asBoolean());
    JsonNode shown = named(people.get("items"), "certIdentity", "alice@example.com");
    assertTrue(shown.get("admin").asBoolean() && shown.get("recoveryAdmin").asBoolean(), shown.toString());
    assertEquals(0, shown.get("adminRoles").size(), shown.toString());
    assertTrue(shown.get("manageTerminals").asBoolean(), shown.toString());
    assertEquals("admin", shown.get("manageRoles").get(0).asString(), shown.toString());
    JsonNode bobShown = named(people.get("items"), "certIdentity", "bob@example.com");
    assertFalse(bobShown.get("admin").asBoolean() || bobShown.get("recoveryAdmin").asBoolean(), bobShown.toString());

    String admins = tools.replaceFirst("(?m)^roles:\n", "roles:\n  admins: { admin: true }\n");
    try {
      importTools(admins.replace("displayName: Bob, roles: [staff]", "displayName: Bob, roles: [staff, admins]"));
      assertTrue(get(bob, "/me").get("admin").asBoolean());
      assertEquals("admins", named(get(bob, "/admin/people").get("items"), "id", bobId).get("adminRoles").get(0).asString());
      assertEquals(200, status(bob, "/admin/people/" + aliceId));

      // The same client, with the same connection: what it may do is looked up again
      importTools(admins);
      assertEquals(403, status(bob, "/admin/people"));
      assertEquals(403, status(bob, "/admin/people/" + aliceId));
      assertFalse(get(bob, "/me").get("admin").asBoolean());
    } finally {
      importTools(tools);
    }
  }

  /**
   * The rules editor's view, only for admins: by kind and ID in the path. A system's view has what it inherits apart
   * from what reaches it, so that support's Deny on a3 is seen hiding its Allow on zone a.
   */
  @Test
  void onlyAdminsSeeTheRulesOfAScope() throws Exception {
    try {
      importTools(withSupport(SUPPORT));
      for (String path : List.of("/admin/rules", "/admin/rules/zones/a", "/admin/rules/zones/a/systems/a3", "/admin/rules/tools/b-restore")) {
        HttpResponse<String> refused = send(bob, "GET", "/api/v1" + path, null, false);
        assertEquals(403, refused.statusCode(), path + ": " + refused.body());
        assertFalse(refused.body().contains("support"), refused.body());
      }
      for (String path : List.of("/admin/rules/zones/nowhere", "/admin/rules/zones/b/systems/a3", "/admin/rules/tools/nothing")) {
        assertEquals(404, status(alice, path), path);
      }
      String revision = strings("SELECT CONCAT(revision, '-', revision_id) FROM configuration").get(0);
      JsonNode a3 = get(alice, "/admin/rules/zones/a/systems/a3");
      assertEquals(revision, a3.get("revision").asString());
      assertEquals("SYSTEM", a3.get("scope").get("kind").asString());
      assertEquals("a3", a3.get("scope").get("id").asString());
      assertTrue(a3.get("editable").asBoolean());
      JsonNode inherited = named(a3.get("inherited"), "target", "support");
      assertEquals("ALLOW", inherited.get("decision").asString());
      assertEquals("ZONE", inherited.get("scope").get("kind").asString());
      JsonNode effective = named(a3.get("effective"), "target", "support");
      assertEquals("DENY", effective.get("decision").asString());
      assertEquals("a3", effective.get("scope").get("id").asString());
      assertEquals("DENY", named(a3.get("own").get("roles").get("rules"), "target", "support").get("decision").asString());
      // Its tools, with how many may launch them
      List<String> below = new ArrayList<>();
      a3.get("tools").forEach(t -> below.add(t.get("tool").get("id").asString()));
      assertEquals(List.of("a-other", "a-verify", "a-verify-support"), below.stream().sorted().toList());

      // A tool: Bob, with why, as People has it
      JsonNode restore = get(alice, "/admin/rules/tools/b-restore");
      JsonNode his = null;
      for (JsonNode each : restore.get("people")) {
        his = each.get("person").get("certIdentity").asString().equals("bob@example.com") ? each : his;
      }
      assertEquals("EXPLICIT", java.util.Objects.requireNonNull(his).get("launch").get("denial").asString(), restore.toString());
      // The tree has every zone
      List<String> zones = new ArrayList<>();
      get(alice, "/admin/rules").get("zones").forEach(z -> zones.add(z.get("scope").get("id").asString()));
      assertTrue(zones.containsAll(List.of("a", "b", "c", "general")), zones.toString());
    } finally {
      importTools(tools);
    }
  }

  /** Read while two imports alternate, the view is always of one of them: its own rule and Bob's verdict agree. */
  @Test
  void theRulesViewIsOfOneRevision() throws Exception {
    // Two configurations that differ in two independent inputs: staff's rule on cat, and whether Alice is in staff.
    // Bob's denial is explicit by the rule; Alice's is by default only if she has left staff as well
    String inStaff = "{ certIdentity: alice@example.com, displayName: Alice, roles: [staff, admin] }";
    String other = tools
        .replace("/bin/cat" + STAFF, "/bin/cat" + STAFF.replace("staff: allow", "staff: deny"))
        .replace(inStaff, inStaff.replace("[staff, admin]", "[admin]"));
    assertTrue(other.contains("/bin/cat" + STAFF.replace("staff: allow", "staff: deny")), other);
    assertTrue(tools.contains(inStaff) && !other.contains(inStaff), other);
    String first = "ALLOW Alice:allowed Bob:allowed";
    String second = "DENY Alice:DEFAULT Bob:EXPLICIT";
    String current = "SELECT CONCAT(revision, '-', revision_id) FROM configuration";
    // Each revision, as the importer has it: nothing else changes the configuration meanwhile
    Map<String, String> made = new java.util.concurrent.ConcurrentHashMap<>();
    importTools(tools);
    made.put(strings(current).get(0), first);
    var imports = CompletableFuture.runAsync(() -> {
      for (int i = 0; i < 20; i++) {
        boolean even = i % 2 == 0;
        importTools(even ? other : tools);
        made.put(strings(current).get(0), even ? second : first);
      }
    });
    List<String[]> seen = new ArrayList<>();
    try {
      do {
        JsonNode cat = get(alice, "/admin/rules/tools/cat");
        StringBuilder state =
            new StringBuilder(named(cat.get("own").get("roles").get("rules"), "target", "staff").get("decision").asString());
        for (JsonNode each : cat.get("people")) {
          JsonNode launch = each.get("launch");
          state.append(' ').append(each.get("person").get("displayName").asString()).append(':')
              .append(launch.get("allowed").asBoolean() ? "allowed" : launch.get("denial").asString());
        }
        seen.add(new String[] {cat.get("revision").asString(), state.toString()});
      } while (!imports.isDone());
      imports.join();
      // Every response is one whole configuration, the one of the revision it names
      Set<String> states = new java.util.TreeSet<>();
      for (String[] response : seen) {
        assertEquals(made.get(response[0]), response[1], "revision " + response[0] + " of " + made);
        states.add(response[1]);
      }
      assertEquals(Set.of(first, second), states);
    } finally {
      imports.handle((done, error) -> null).join();
      importTools(tools);
    }
  }

  /** A whole block with only staff's rule, as the Rules page sends it, with what's confirmed. */
  private static String staffRule(String revision, String decision, String... confirmed) {
    return "{\"revision\":\"" + revision + "\",\"roles\":{\"mode\":\"MERGE\",\"rules\":[{\"target\":\"staff\",\"decision\":\""
        + decision + "\"}]},\"users\":{\"mode\":\"MERGE\",\"rules\":[]}"
        + (confirmed.length == 0 ? "" : ",\"confirmed\":{" + String.join(",", confirmed) + "}") + "}";
  }

  private static HttpResponse<String> rules(HttpClient client, String method, String path, String body) throws Exception {
    return send(client, method, "/api/v1/admin/rules" + path, body, true);
  }

  /** Every scope's flags and both tables of rules, as stored. */
  private static List<String> ruleRows(Database database) {
    List<String> found = new ArrayList<>();
    for (String sql :
        List.of(
            "SELECT GROUP_CONCAT(CONCAT(id, ':', COALESCE(launch_all, '-'), ':', roles_replace, ':', users_replace) ORDER BY id)"
                + " FROM scopes",
            "SELECT GROUP_CONCAT(CONCAT(scope_id, ':', role_id, ':', decision) ORDER BY scope_id, role_id) FROM launch_role_rules",
            "SELECT GROUP_CONCAT(CONCAT(scope_id, ':', user_id, ':', decision) ORDER BY scope_id, user_id) FROM launch_user_rules")) {
      found.addAll(rows(database, sql));
    }
    return found;
  }

  /**
   * A scope's rules saved in the browser: refused for Bob and for what isn't valid; previewed; decisive for the next
   * request's launch, list and recordings; refused against an older revision, which keeps nothing of the draft but
   * what the page holds; and a damaged rule replaced only once that's confirmed.
   */
  @Test
  void aRulesSaveDecidesTheNextRequest() throws Exception {
    Database database = context.getBean(Database.class);
    try {
      importTools(tools);
      String mine = record(bob, "casual", "{}");
      assertTrue(get(bob, "/recordings").toString().contains(mine));
      String at = revisionNow();

      // Not by Bob, who learns nothing. His save is logged
      List<String> before = ruleRows(database);
      int denied = Integer.parseInt(deniedSaves(database));
      for (HttpResponse<String> refused :
          List.of(rules(bob, "PUT", "/tools/casual", staffRule(at, "DENY")), rules(bob, "POST", "/tools/casual/preview", staffRule(at, "DENY")))) {
        assertEquals(403, refused.statusCode(), refused.body());
        assertFalse(refused.body().contains("staff") || refused.body().contains("evision"), refused.body());
      }
      await("Bob's save is logged", () -> deniedSaves(database).equals(String.valueOf(denied + 1)));

      // What isn't valid is said, and nothing is written
      String invalid = "{\"revision\":\"" + at + "\",\"roles\":{\"mode\":\"MERGE\",\"rules\":[{\"target\":\"staff\",\"decision\":\"ALLOW\"},"
          + "{\"target\":\"staff\",\"decision\":\"DENY\"},{\"target\":\"nobody\",\"decision\":\"ALLOW\"}]},\"users\":{\"mode\":\"merge\",\"rules\":[]}}";
      JsonNode problem = body(rules(alice, "PUT", "/tools/casual", invalid), 400);
      assertEquals("invalid_change", problem.get("code").asString(), problem.toString());
      assertTrue(problem.get("detail").asString().contains("staff has more than one rule")
          && problem.get("detail").asString().contains("there's no role \"nobody\"")
          && problem.get("detail").asString().contains("the mode of users has to be MERGE or REPLACE"), problem.toString());
      assertEquals(404, rules(alice, "PUT", "/tools/nothing", staffRule(at, "DENY")).statusCode());
      assertEquals(404, rules(alice, "POST", "/zones/nowhere/preview", staffRule(at, "DENY")).statusCode());
      assertEquals(before, ruleRows(database));

      // The preview: Bob and Alice lose it, as staff's Deny on the tool is nearer than the zone's Allow. Nothing needs
      // confirming
      JsonNode preview = body(rules(alice, "POST", "/tools/casual/preview", staffRule(at, "DENY")), 200);
      assertTrue(preview.get("changed").asBoolean());
      assertEquals(0, preview.get("impact").get("needs").size(), preview.toString());
      JsonNode bobs = named(preview.get("impact").get("launches"), "certIdentity", "bob@example.com");
      JsonNode lost = changeOf(bobs.get("changes"), "casual");
      assertFalse(lost.get("allowed").asBoolean(), bobs.toString());
      assertEquals(before, ruleRows(database));

      // Saved: from the next request on, Bob may not launch it, it's not in his list, nor is his recording of it
      JsonNode saved = body(rules(alice, "PUT", "/tools/casual", staffRule(at, "DENY")), 200);
      assertTrue(saved.get("changed").asBoolean());
      assertEquals("tool:casual", saved.get("id").asString());
      String newer = saved.get("revision").asString();
      assertFalse(get(bob, "/tools").toString().contains("\"casual\""));
      assertEquals(403, post(bob, "casual", "{}").statusCode());
      assertFalse(get(bob, "/recordings").toString().contains(mine));
      assertEquals(List.of("tool:casual:staff:DENY"),
          strings("SELECT CONCAT(scope_id, ':', role_id, ':', decision) FROM launch_role_rules WHERE scope_id = 'tool:casual'"));
      assertEquals("1", strings(ALLOWED_SAVE,
          "Changed launch rules of tool casual in the browser: roles staff none → deny. Revision " + newer.split("-", 2)[0]).get(0));

      // What's left out is refused, never read as none, which would end staff's Deny and let Bob in: a tier's rules,
      // left out or null, an entry that's null, or a whole tier. Nothing is written, and the revision stays
      List<String> denying = ruleRows(database);
      String users = "\"users\":{\"mode\":\"MERGE\",\"rules\":[]}";
      for (String[] missing :
          List.of(
              new String[] {"{\"revision\":\"" + newer + "\",\"roles\":{\"mode\":\"MERGE\"}," + users + "}",
                  "invalid_change", "roles: the rules have to be given, as an empty list for none"},
              new String[] {"{\"revision\":\"" + newer + "\",\"roles\":{\"mode\":\"MERGE\",\"rules\":null}," + users + "}",
                  "invalid_change", "roles: the rules have to be given, as an empty list for none"},
              new String[] {"{\"revision\":\"" + newer + "\",\"roles\":{\"mode\":\"MERGE\",\"rules\":[null]}," + users + "}",
                  "invalid_change", "roles: a rule can't be null"},
              new String[] {"{\"revision\":\"" + newer + "\",\"roles\":{\"mode\":\"MERGE\",\"rules\":[]}}",
                  "invalid_request", "\"field\":\"users\""},
              new String[] {"{\"revision\":\"" + newer + "\",\"roles\":null," + users + "}", "invalid_request", "\"field\":\"roles\""})) {
        for (String method : List.of("PUT", "POST")) {
          JsonNode refused = body(rules(alice, method, method.equals("PUT") ? "/tools/casual" : "/tools/casual/preview", missing[0]), 400);
          assertEquals(missing[1], refused.get("code").asString(), refused.toString());
          assertTrue(refused.toString().contains(missing[2]), refused.toString());
        }
      }
      assertEquals(denying, ruleRows(database));
      assertEquals(newer, revisionNow());
      assertEquals(403, post(bob, "casual", "{}").statusCode());

      // A draft from before that save is refused, the current revision named, and nothing is written. What changed
      // meanwhile is read again, and the draft previewed against it
      List<String> saveds = ruleRows(database);
      JsonNode conflict = body(rules(alice, "PUT", "/tools/casual", staffRule(at, "ALLOW")), 409);
      assertEquals("revision_conflict", conflict.get("code").asString());
      assertEquals(newer, conflict.get("currentRevision").asString());
      assertEquals(saveds, ruleRows(database));
      JsonNode now = get(alice, "/admin/rules/tools/casual");
      assertEquals(newer, now.get("revision").asString());
      assertEquals("DENY", named(now.get("own").get("roles").get("rules"), "target", "staff").get("decision").asString());
      assertEquals(409, rules(alice, "POST", "/tools/casual/preview", staffRule(at, "ALLOW")).statusCode());
      JsonNode again = body(rules(alice, "POST", "/tools/casual/preview", staffRule(newer, "ALLOW")), 200);
      assertTrue(changeOf(named(again.get("impact").get("launches"), "certIdentity", "bob@example.com").get("changes"), "casual")
          .get("allowed").asBoolean(), again.toString());

      // A damaged rule: shown, and replaced only when that's confirmed. Until then, it stays as it's stored
      strings("UPDATE launch_role_rules SET decision = 'allow' WHERE scope_id = 'tool:casual' AND role_id = 'staff'");
      JsonNode damaged = get(alice, "/admin/rules/tools/casual");
      assertTrue(damaged.get("own").get("damaged").asBoolean(), damaged.toString());
      JsonNode needed = body(rules(alice, "PUT", "/tools/casual", staffRule(newer, "ALLOW")), 409);
      assertEquals("confirmation_needed", needed.get("code").asString(), needed.toString());
      JsonNode impact = needed.get("preview").get("impact");
      assertTrue(impact.get("needs").toString().contains("\"DAMAGED\""), impact.toString());
      JsonNode replaced = impact.get("rules").get("damaged").get(0);
      assertEquals("staff", replaced.get("target").asString());
      assertEquals("ALLOW", replaced.get("becomes").asString());
      // Alice is a reviewer by admin: she sees Bob's recording again, which is confirmed as well. That alone isn't enough
      String recordings = "\"recordings\":" + impact.get("exposure").asInt();
      assertEquals("confirmation_needed",
          body(rules(alice, "PUT", "/tools/casual", staffRule(newer, "ALLOW", recordings)), 409).get("code").asString());
      assertEquals(List.of("allow"),
          strings("SELECT decision FROM launch_role_rules WHERE scope_id = 'tool:casual' AND role_id = 'staff'"));
      JsonNode repaired = body(rules(alice, "PUT", "/tools/casual", staffRule(newer, "ALLOW", "\"damaged\":true", recordings)), 200);
      assertEquals(List.of("ALLOW"),
          strings("SELECT decision FROM launch_role_rules WHERE scope_id = 'tool:casual' AND role_id = 'staff'"));
      // The history says only that the damaged rule changed, never what was stored
      assertEquals(
          List.of("TOOL tool:casual {\"launch\":{\"roles\":{\"rules\":{\"staff\":{\"hidden\":\"changed\"}}}}}"),
          strings("SELECT CONCAT(kind, ' ', item_id, ' ', details) FROM configuration_changes WHERE revision = ?",
              Integer.parseInt(repaired.get("revision").asString().split("-", 2)[0])));
      assertTrue(get(bob, "/tools").toString().contains("\"casual\""));
      assertTrue(get(bob, "/recordings").toString().contains(mine));
    } finally {
      forgetBrowserEdits();
    }
  }

  /** Zone b's whole block: support denied, Bob allowed, with an empty replacement of what's inherited for users. */
  private static RuleEdit supportDeniedOnB(Database database) {
    return new RuleEdit(
        "zone:b", null, new RuleEdit.Tier("MERGE", List.of(new RuleEdit.Entry("support", "DENY"))),
        new RuleEdit.Tier("REPLACE", List.of(new RuleEdit.Entry(idIn(database, "bob@example.com"), "ALLOW"))));
  }

  /** Zone b's whole block: an empty replacement of the roles it has, so none lets anyone in, beside Bob's Allow. */
  private static RuleEdit rolesEmptiedOnB(Database database) {
    return new RuleEdit(
        "zone:b", null, new RuleEdit.Tier("REPLACE", List.of()),
        new RuleEdit.Tier("MERGE", List.of(new RuleEdit.Entry(idIn(database, "bob@example.com"), "ALLOW"))));
  }

  /** Saving a scope's rules needs the privileges README names for it, and is refused without them. */
  @Test
  void aRulesSaveNeedsThePrivilegesReadmeNames() throws Exception {
    String suffix = String.valueOf(ProcessHandle.current().pid());
    String name = "terminalia_rule_grants_" + suffix;
    String account = "terminalia_rules_" + suffix;
    String password = "rules-" + UUID.randomUUID();
    createDatabase(name);
    boolean accountCreated = false;
    try {
      try (Database owner = database(name)) {
        owner.prepare(true).join();
        new ToolStore(owner).replaceAll(ImportFile.parse(RETAINED)).join();
      }
      try {
        strings("CREATE USER '" + account + "'@'%' IDENTIFIED BY '" + password + "'");
        accountCreated = true;
      } catch (CompletionException e) {
        assumeTrue(false, "The account may not create others: " + e.getCause());
      }
      // What people and roles need, without what rules do
      grantAsReadme(name, account, true, false);
      TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
      try (Database database =
          new Database(
              new TerminaliaProperties.Database(db.hosts(), name, account, password, 1, false, false, db.responseTimeout()),
              Runnable::run)) {
        database.prepare(false).join();
        AdminWriter writer = new AdminWriter(database, null);
        AdminWriter.Caller alice = caller(database, ALICE);
        AdminWriter.Confirmed all = new AdminWriter.Confirmed(true, true, Integer.MAX_VALUE, true, true);
        List<String> before = ruleRows(database);
        List<String> written = written(database);
        Throwable refused = refusal(writer.save(alice, state(database).revision(), supportDeniedOnB(database), all));
        assertTrue(String.valueOf(refused).toLowerCase(java.util.Locale.ROOT).contains("denied"), String.valueOf(refused));
        assertEquals(before, ruleRows(database));
        assertEquals(written, written(database));

        grantForRules(name, account);
        assertTrue(writer.save(alice, state(database).revision(), supportDeniedOnB(database), all).join().changed());
        String bob = idIn(database, "bob@example.com");
        List<String> saved = ruleRows(database);
        assertTrue(saved.get(0).contains("zone:b:-:0:1"), saved.toString());
        assertEquals("tool:old:support:DENY,zone:b:support:DENY", saved.get(1));
        assertEquals("zone:b:" + bob + ":ALLOW", saved.get(2));
        // And removed again, as a block that inherits everything
        RuleEdit inherit = new RuleEdit("zone:b", null, RuleEdit.Tier.inherit(), RuleEdit.Tier.inherit());
        assertTrue(writer.save(alice, state(database).revision(), inherit, all).join().changed());
        List<String> removed = ruleRows(database);
        assertTrue(removed.get(0).contains("zone:b:-:0:0"), removed.toString());
        assertEquals("tool:old:support:DENY", removed.get(1));
        assertEquals("null", removed.get(2));
      }
    } finally {
      if (accountCreated) {
        strings("DROP USER '" + account + "'@'%'");
      }
      strings("DROP DATABASE " + name);
    }
  }

  /** The rules, the history and the audit entry go together, or nothing does. */
  @Test
  void aRulesSaveThatCantBeAuditedWritesNothing() throws Exception {
    String name = "terminalia_rules_unaudited_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database database = database(name)) {
      database.prepare(true).join();
      new ToolStore(database).replaceAll(ImportFile.parse(RETAINED)).join();
      List<String> before = written(database);
      List<String> rulesBefore = ruleRows(database);
      Configuration.Revision at = state(database).revision();
      AdminWriter writer = new AdminWriter(database, null);
      rows(database, "RENAME TABLE audit_events TO audit_events_gone");
      Throwable failed;
      try {
        failed = refusal(writer.save(caller(database, ALICE), at, supportDeniedOnB(database), AdminWriter.Confirmed.NOTHING));
      } finally {
        rows(database, "RENAME TABLE audit_events_gone TO audit_events");
      }
      assertTrue(String.valueOf(failed).contains("audit_events"), String.valueOf(failed));
      assertEquals(before, written(database));
      assertEquals(rulesBefore, ruleRows(database));
      assertFalse(state(database).adminEdited());
      // Once it can be audited
      assertTrue(writer.save(caller(database, ALICE), at, supportDeniedOnB(database), AdminWriter.Confirmed.NOTHING).join().changed());
      assertEquals("zone:b:support:DENY", ruleRows(database).get(1).replace("tool:old:support:DENY,", ""));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /**
   * As for people and roles: a rules save against a revision an import replaced is refused; once saved, a file without
   * a revision is never taken again. An empty replacement of roles, saved beside a user's rule, is stored as one: the
   * flag and no rows. An export keeps both, and importing it changes nothing.
   */
  @Test
  void aRulesSaveEndsUnversionedImportsAndExportsAsSaved() throws Exception {
    String name = "terminalia_rule_writers_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database database = database(name)) {
      database.prepare(true).join();
      Configuration.Revision first = new ToolStore(database).replaceAll(ImportFile.parse(RETAINED)).join().revision();
      new ToolStore(database).replaceAll(ImportFile.parse(RETAINED.replace("displayName: Bob", "displayName: Robert"))).join();
      AdminWriter writer = new AdminWriter(database, null);
      List<String> before = written(database);
      List<String> rulesBefore = ruleRows(database);
      assertInstanceOf(
          AdminWriter.Conflict.class,
          refusal(writer.save(caller(database, ALICE), first, supportDeniedOnB(database), AdminWriter.Confirmed.NOTHING)));
      assertEquals(before, written(database));
      assertEquals(rulesBefore, ruleRows(database));

      AdminWriter.Saved saved =
          writer.save(caller(database, ALICE), state(database).revision(), rolesEmptiedOnB(database), AdminWriter.Confirmed.NOTHING).join();
      assertTrue(saved.changed());
      assertEquals("zone:b", saved.subject());
      assertEquals(new Configuration.State(saved.revision(), true), state(database));
      assertNeedsRevision(database, "Rob");
      List<String> rulesSaved = ruleRows(database);
      // Stored as an empty replacement: the flag, no role of its own, and Bob's rule beside it
      assertEquals(
          List.of("-:1:0"),
          rows(database, "SELECT CONCAT(COALESCE(launch_all, '-'), ':', roles_replace, ':', users_replace) FROM scopes WHERE id = 'zone:b'"));
      assertEquals(List.of("0"), rows(database, "SELECT COUNT(*) FROM launch_role_rules WHERE scope_id = 'zone:b'"));
      assertEquals(
          List.of(idIn(database, "bob@example.com") + ":ALLOW"),
          rows(database, "SELECT CONCAT(user_id, ':', decision) FROM launch_user_rules WHERE scope_id = 'zone:b'"));

      // The export has them as saved, and importing it changes nothing
      String exported = Export.of(database).join();
      // Read as a file: zone b replaces its roles with none, and has Bob's Allow, by his identity as a file has it
      assertEquals(
          new LaunchRules.Block(null, true, Map.of(), false, Map.of("bob@example.com", LaunchRules.Decision.ALLOW)),
          ImportFile.parse(exported).launch().get("zone:b"),
          exported);
      List<String> loaded = load(database, exported, null);
      assertEquals("0", loaded.get(0), loaded.get(1));
      assertTrue(loaded.get(1).startsWith("Already current"), loaded.get(1));
      assertEquals(rulesSaved, ruleRows(database));
      assertEquals(saved.revision(), state(database).revision());
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** The rules that decide each launch, and a variant's limits: as the gateway has them. */
  @Test
  void explainsBobsAccess() throws Exception {
    String reviewers = REVIEWERS.replace("  operators:\n", "  checkers: {}\n  operators:\n");
    try {
      importTools(
          withSupport(reviewers)
              .replace(VERIFY_DENIED, VERIFY_DENIED.replace("support: deny", "support: deny, checkers: allow"))
              .replace("roles: [staff, support]", "roles: [staff, support, checkers]"));
      JsonNode access = get(alice, "/admin/people/" + userId("bob@example.com"));
      assertEquals(List.of("checkers", "staff", "support"),
          strings("SELECT role_id FROM user_roles WHERE user_id = ? ORDER BY role_id", userId("bob@example.com")));

      // Support denies the base, and may launch its variant; checkers allows it, and an Allow wins. What decides is
      // shown: the Allow, not the Deny it overrides
      assertEquals(List.of("DENY"),
          strings("SELECT decision FROM launch_role_rules WHERE scope_id = 'tool:a-verify' AND role_id = 'support'"));
      JsonNode verify = launchOf(access, "a-verify");
      assertTrue(verify.get("allowed").asBoolean(), verify.toString());
      assertEquals("ROLE", verify.get("decidedBy").asString());
      assertEquals("a3", verify.get("system").get("id").asString());
      assertFalse(verify.has("variant") && !verify.get("variant").isNull(), verify.toString());
      assertEquals(1, verify.get("sources").size(), verify.toString());
      JsonNode checkers = named(verify.get("sources"), "role", "checkers");
      assertEquals("ALLOW", checkers.get("decision").asString());
      assertEquals("TOOL", checkers.get("scope").get("kind").asString());
      assertFalse(checkers.get("inherited").asBoolean());

      // Support's variant, with its limit
      JsonNode variant = launchOf(access, "a-verify-support");
      assertTrue(variant.get("allowed").asBoolean(), variant.toString());
      assertEquals("ALLOW", named(variant.get("sources"), "role", "support").get("decision").asString());
      assertEquals("a-verify", variant.get("variant").get("base").get("id").asString());
      JsonNode limit = variant.get("variant").get("limits").get(0);
      assertEquals("database", limit.get("parameter").asString());
      assertFalse(limit.get("hidden").asBoolean());
      assertEquals("reporting", limit.get("values").get(0).asString());

      // Support takes away what it gives for B5
      JsonNode restore = launchOf(access, "b-restore");
      assertFalse(restore.get("allowed").asBoolean());
      JsonNode support = named(restore.get("sources"), "role", "support");
      assertEquals("DENY", support.get("decision").asString());
      assertEquals("TOOL", support.get("scope").get("kind").asString());
      assertEquals("EXPLICIT", restore.get("denial").asString(), restore.toString());

      // What Support gives for zone A doesn't reach a tool whose rules replace those inherited: they deny all, and only
      // the rule for all decides. Listed, denied by it
      JsonNode explicit = launchOf(access, "a-explicit");
      assertFalse(explicit.get("allowed").asBoolean(), explicit.toString());
      assertEquals("ALL", explicit.get("decidedBy").asString(), explicit.toString());
      assertEquals("ALL", explicit.get("denial").asString(), explicit.toString());
      assertEquals("DENY", explicit.get("sources").get(0).get("decision").asString(), explicit.toString());
      assertMayLaunch(false, "a-explicit", null);

      // Support's Deny of a3 reaches a-other, and of zone b reaches b-direct: inherited, each from where it is
      for (String[] inherited : List.of(new String[] {"a-other", "SYSTEM", "a3"}, new String[] {"b-direct", "ZONE", "b"})) {
        JsonNode denied = launchOf(access, inherited[0]);
        assertFalse(denied.get("allowed").asBoolean(), denied.toString());
        assertEquals("ROLE", denied.get("decidedBy").asString(), denied.toString());
        assertEquals("INHERITED", denied.get("denial").asString(), denied.toString());
        JsonNode source = named(denied.get("sources"), "role", "support");
        assertEquals("DENY", source.get("decision").asString(), denied.toString());
        assertEquals(inherited[1], source.get("scope").get("kind").asString(), denied.toString());
        assertEquals(inherited[2], source.get("scope").get("id").asString(), denied.toString());
        assertTrue(source.get("inherited").asBoolean(), denied.toString());
      }
      // No rule is for him in zone c: denied by default, with nothing that decided or was overridden
      JsonNode none = launchOf(access, "c-tool");
      assertFalse(none.get("allowed").asBoolean(), none.toString());
      assertEquals("DEFAULT", none.get("denial").asString(), none.toString());
      assertFalse(none.has("decidedBy"), none.toString());
      assertEquals(0, none.get("sources").size(), none.toString());
      assertEquals(0, none.get("overridden").size(), none.toString());
      // What he may launch has no denial; the Deny that checkers' Allow wins over is shown apart
      for (String allowed : List.of("a-status", "a-verify", "a-verify-support", "b-report")) {
        assertFalse(launchOf(access, allowed).has("denial"), launchOf(access, allowed).toString());
      }
      assertEquals("DENY", named(verify.get("overridden"), "role", "support").get("decision").asString(), verify.toString());

      // As the gateway has it
      assertEquals("a-status a-verify a-verify-support b-report", offered(bob));

      // Support makes him a reviewer
      JsonNode person = access.get("person");
      assertEquals("REVIEWER", person.get("kind").asString(), person.toString());
      List<String> kindRoles = new ArrayList<>();
      person.get("kindRoles").forEach(role -> kindRoles.add(role.asString()));
      assertEquals(List.of("support"), kindRoles, person.toString());
      assertFalse(access.has("recordings"), access.toString());
    } finally {
      importTools(tools);
    }
  }

  /** In what the browser gets: not a value of a sensitive parameter, also of a variant's limits stored though broken. */
  @Test
  void peopleNeverShowSensitiveValues() throws Exception {
    String token = "SELECT JSON_UNQUOTE(JSON_EXTRACT(v.definition, '$.params[4].name')) FROM tools t JOIN tool_versions v"
        + " ON v.tool_id = t.id AND v.version = t.version WHERE t.id = ?";
    String definition = "SELECT v.definition FROM tools t JOIN tool_versions v ON v.tool_id = t.id AND v.version = t.version"
        + " WHERE t.id = ?";
    String original = strings(definition, ARGUMENTS).get(0);
    try {
      assertEquals(List.of("token"), strings(token, ARGUMENTS));
      strings(DEFINITION + "JSON_SET(v.definition, '$.params[4].limit', JSON_OBJECT('values', JSON_ARRAY('dummy-leaked')))"
          + " WHERE t.id = ?", ARGUMENTS);
      HttpResponse<String> response =
          send(alice, "GET", "/api/v1/admin/people/" + userId("bob@example.com"), null, false);
      assertEquals(200, response.statusCode(), response.body());
      assertFalse(response.body().contains("dummy-leaked"), response.body());
      assertFalse(response.body().contains("demo-token"), response.body());
      JsonNode arguments = launchOf(Json.MAPPER.readTree(response.body()), ARGUMENTS);
      JsonNode hidden = named(arguments.get("variant").get("limits"), "parameter", "token");
      assertTrue(hidden.get("hidden").asBoolean(), hidden.toString());
      assertNull(hidden.get("values"), hidden.toString());
      // Nor any definition
      assertFalse(response.body().contains("/usr/bin/printf") || response.body().contains("runAs"), response.body());
    } finally {
      strings(DEFINITION + "? WHERE t.id = ?", original, ARGUMENTS);
      importTools(tools);
    }
  }

  /** What {@link ImportCommand#preview} says: its exit code, and what it printed. */
  private static List<String> previewed(Database database, String yaml, boolean create) {
    return previewed(database, yaml, null, create);
  }

  private static List<String> previewed(Database database, String yaml, @Nullable String admin, boolean create) {
    var out = new java.io.ByteArrayOutputStream();
    var print = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    int code = ImportCommand.preview(database, ImportFile.parse(yaml), admin, create, print, print);
    return List.of(String.valueOf(code), out.toString(StandardCharsets.UTF_8));
  }

  private static List<String> previewed(String yaml) {
    return previewed(context.getBean(Database.class), yaml, false);
  }

  /** What a preview mustn't change, nor an import that's refused. */
  private static List<String> written(Database database) {
    List<String> written = new ArrayList<>();
    for (String sql :
        List.of(
            "SELECT CONCAT(revision, '-', revision_id, '-', admin_edited) FROM configuration",
            "SELECT COUNT(*) FROM configuration_revisions", "SELECT COUNT(*) FROM configuration_changes",
            "SELECT COUNT(*) FROM audit_events", "SELECT COUNT(*) FROM tool_versions",
            "SELECT GROUP_CONCAT(CONCAT(cert_identity, ':', display_name, ':', enabled) ORDER BY cert_identity) FROM users",
            "SELECT GROUP_CONCAT(CONCAT(user_id, ':', role_id) ORDER BY user_id, role_id) FROM user_roles")) {
      written.addAll(rows(database, sql));
    }
    return written;
  }

  private static String person(String identity, String name) {
    return "format: 3\nusers: [{ certIdentity: " + identity + ", displayName: " + name + " }]";
  }

  /** Not the tables either, which an import would create. */
  @Test
  void aPreviewWritesNothing() throws Exception {
    String name = "terminalia_preview_" + ProcessHandle.current().pid();
    String tables = "SELECT CAST(COUNT(*) AS CHAR) FROM information_schema.tables WHERE table_schema = ?";
    createDatabase(name);
    try (Database database = database(name)) {
      String sam = person("sam@example.com", "Sam");
      List<String> refused = previewed(database, sam, false);
      assertEquals("1", refused.get(0), refused.get(1));
      assertTrue(refused.get(1).startsWith("Compared with an empty database:\n"), refused.get(1));
      assertTrue(refused.get(1).contains("People added: sam@example.com"), refused.get(1));
      assertTrue(refused.get(1).contains("create-schema isn't set"), refused.get(1));
      List<String> would = previewed(database, sam, true);
      assertEquals("0", would.get(0), would.get(1));
      assertTrue(would.get(1).contains("Importing the file would do that, after creating the tables"), would.get(1));
      assertEquals(List.of("0"), strings(tables, name));

      database.prepare(true).join();
      assertEquals("0", load(database, sam).get(0));
      List<String> before = written(database);
      List<String> renamed = previewed(database, person("sam@example.com", "Samuel"), true);
      assertEquals("0", renamed.get(0), renamed.get(1));
      assertTrue(renamed.get(1).startsWith("Compared with revision " + state(database).revision() + ":\n"), renamed.get(1));
      assertTrue(renamed.get(1).contains("People changed: sam@example.com (displayName)"), renamed.get(1));
      assertTrue(renamed.get(1).contains("Nothing has been changed."), renamed.get(1));
      assertEquals(before, written(database));
      assertEquals(
          List.of("0", "Already current: importing it would change nothing. Revision: " + state(database).revision() + "\n"),
          previewed(database, sam, true));
      assertEquals(before, written(database));
    } finally {
      strings("DROP DATABASE " + name);
    }

    // Nor does it take a database that's another's
    createDatabase(name);
    try (Database database = database(name)) {
      strings("CREATE TABLE " + name + ".other (id INT)");
      List<String> refused = previewed(database, person("sam@example.com", "Sam"), true);
      assertEquals("1", refused.get(0), refused.get(1));
      assertTrue(refused.get(1).startsWith("Nothing can be previewed: "), refused.get(1));
      assertTrue(refused.get(1).contains("has tables, but not a version of Terminalia's"), refused.get(1));
      assertEquals(List.of("1"), strings(tables, name));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /**
   * Files without a revision while only imports change anything, a file from elsewhere for a new installation, and
   * otherwise only the current revision, all of it: the same number in another database isn't the same.
   */
  @Test
  void anImportNeedsTheRevisionItWasMadeFor() throws Exception {
    long pid = ProcessHandle.current().pid();
    List<String> names = List.of("terminalia_rev_a_" + pid, "terminalia_rev_b_" + pid, "terminalia_rev_c_" + pid);
    names.forEach(GatewayIT::createDatabase);
    try (Database first = database(names.get(0));
        Database second = database(names.get(1));
        Database fresh = database(names.get(2))) {
      for (Database each : List.of(first, second, fresh)) {
        each.prepare(true).join();
      }
      for (String name : List.of("Sam", "Samuel")) {
        assertEquals("0", load(first, person("sam@example.com", name)).get(0), name);
      }
      for (String name : List.of("Jo", "Joe")) {
        assertEquals("0", load(second, person("jo@example.com", name)).get(0), name);
      }
      Configuration.Revision exportedAt = state(first).revision();
      assertEquals(2, exportedAt.number());
      assertEquals(2, state(second).revision().number());
      assertNotEquals(exportedAt, state(second).revision());
      String file = Export.of(first).join();
      assertTrue(file.startsWith("format: 3\nrevision: " + exportedAt + "\n"), file);

      // Another database at the same number
      List<String> before = written(second);
      List<String> preview = previewed(second, file, true);
      assertEquals("1", preview.get(0), preview.get(1));
      assertTrue(preview.get(1).contains("People added: sam@example.com"), preview.get(1));
      assertTrue(preview.get(1).contains("People disabled: jo@example.com"), preview.get(1));
      assertTrue(preview.get(1).contains("the configuration has changed since revision " + exportedAt), preview.get(1));
      List<String> other = load(second, file);
      assertEquals("1", other.get(0), other.get(1));
      assertTrue(other.get(1).contains("the configuration has changed since revision " + exportedAt), other.get(1));
      assertTrue(other.get(1).contains("export FILE"), other.get(1));
      assertEquals(before, written(second));

      // A new one takes it, and has its own numbers
      assertEquals("0", load(fresh, file).get(0));
      assertEquals(1, state(fresh).revision().number());
      assertEquals(List.of("Samuel"), rows(fresh, "SELECT display_name FROM users"));
      List<String> retaken = load(fresh, file);
      assertTrue(retaken.get(1).startsWith("Already current"), retaken.get(1));

      // Too late, once something else has changed it
      String edited = file.replace("displayName: Samuel", "displayName: Sammy");
      assertNotEquals(file, edited);
      assertEquals("0", load(first, person("sam@example.com", "Samson")).get(0));
      before = written(first);
      List<String> stale = load(first, edited);
      assertEquals("1", stale.get(0), stale.get(1));
      assertTrue(stale.get(1).contains("the configuration has changed since revision " + exportedAt), stale.get(1));
      assertEquals(before, written(first));
      assertEquals(List.of("Samson"), rows(first, "SELECT display_name FROM users"));

      // But what it would do is done already: then it's taken, old as it is, as after a lost connection
      assertEquals("0", load(first, person("sam@example.com", "Samuel")).get(0));
      before = written(first);
      List<String> retried = load(first, file);
      assertEquals("0", retried.get(0), retried.get(1));
      assertTrue(retried.get(1).startsWith("Already current"), retried.get(1));
      assertEquals(before, written(first));

      // Once the configuration has been changed in the browser, a file needs its revision, for good
      rows(first, "UPDATE configuration SET admin_edited = 1");
      before = written(first);
      List<String> unversioned = load(first, person("sam@example.com", "Samantha"));
      assertEquals("1", unversioned.get(0), unversioned.get(1));
      assertTrue(unversioned.get(1).contains("the file has no revision"), unversioned.get(1));
      assertEquals("1", previewed(first, person("sam@example.com", "Samantha"), true).get(0));
      assertEquals(before, written(first));
      assertTrue(load(first, person("sam@example.com", "Samuel")).get(1).startsWith("Already current"));
      String current = Export.of(first).join();
      List<String> versioned = load(first, current.replace("displayName: Samuel", "displayName: Samantha"));
      assertEquals("0", versioned.get(0), versioned.get(1));
      assertTrue(state(first).adminEdited());
      assertEquals(List.of("Samantha"), rows(first, "SELECT display_name FROM users"));
    } finally {
      names.forEach(name -> strings("DROP DATABASE " + name));
    }
  }

  /** A preview holds nothing: what changes after it counts. */
  @Test
  void whatWasPreviewedIsRefusedOnceSomethingElseChanged() throws Exception {
    String name = "terminalia_previewed_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database database = database(name)) {
      database.prepare(true).join();
      String two = "format: 3\nusers: [{ certIdentity: sam@example.com, displayName: Sam }, { certIdentity: jo@example.com, displayName: Jo }]";
      assertEquals("0", load(database, two).get(0));
      Configuration.Revision exportedAt = state(database).revision();
      String edited = Export.of(database).join().replace("displayName: Sam\n", "displayName: Samuel\n");
      List<String> preview = previewed(database, edited, true);
      assertEquals("0", preview.get(0), preview.get(1));
      assertTrue(preview.get(1).contains("People changed: sam@example.com (displayName)"), preview.get(1));

      assertEquals("0", load(database, two.replace("Jo }", "Joe }")).get(0));
      List<String> before = written(database);
      List<String> applied = load(database, edited);
      assertEquals("1", applied.get(0), applied.get(1));
      assertTrue(applied.get(1).contains("the configuration has changed since revision " + exportedAt), applied.get(1));
      assertEquals(before, written(database));
      List<String> again = previewed(database, edited, true);
      assertEquals("1", again.get(0), again.get(1));
      assertTrue(again.get(1).contains("The import would refuse it"), again.get(1));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** Support with more for zone x, which this alone records in: so many of Alice's that only Bob may see. */
  /** Makes the recording, and its terminal, someone else's. */
  private static void ownedBy(String recording, String identity) {
    for (String table : List.of("terminals", "recordings")) {
      strings(
          "UPDATE " + table + " SET user_id = (SELECT id FROM users WHERE cert_identity = ?) WHERE id = ?", identity,
          recording);
    }
  }

  /** With zone x, whose x-tool support or auditors may launch, as said, and Bob has both roles. */
  private static String exposing(boolean support, boolean auditors) {
    List<String> rules = new ArrayList<>();
    if (support) {
      rules.add("support: allow");
    }
    if (auditors) {
      rules.add("auditors: allow");
    }
    String zone =
        rules.isEmpty()
            ? "  x: { name: Zone X }\n"
            : "  x: { name: Zone X, launch: { roles: { rules: { " + String.join(", ", rules) + " } } } }\n";
    String places =
        "  c: { name: Zone C, launch: { roles: { rules: { operators: allow } } }, systems: { c1: { name: System C1 } } }\n";
    String file =
        withReviewers(REVIEWERS.replace("  operators:\n", "  auditors:\n  operators:\n"))
            .replace("  admin:\n", "  admin:\n    admin: true\n")
            .replace(places, places + zone)
            .replaceFirst("(?m)^(  - \\{ id: c-tool.*\n)", "$1  - { id: x-tool, zone: x, runAs: someone, executable: /bin/echo }\n")
            .replace("displayName: Bob, roles: [staff, support]", "displayName: Bob, roles: [staff, support, auditors]");
    assertTrue(file.contains("id: x-tool") && file.contains(zone) && file.contains("auditors]"), file);
    return file;
  }

  /**
   * Each once, and only what can be seen: not deleted, not expired. Bob is a reviewer by support, so a rule that lets him
   * launch x-tool shows him everyone's recordings of it.
   */
  @Test
  void aPreviewCountsRecordingsOfOthersThatBecomeVisible() throws Exception {
    try {
      importTools(exposing(false, false));
      String base = record(alice, "b-report", "{}");
      String numbers = "WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 50)";
      strings(
          "INSERT INTO terminals " + numbers + " SELECT CONCAT('exposed-', (a.i - 1) * 50 + b.i), user_id, 'x-tool',"
              + " 'zone:x', 'Zone X', NULL, 'x-tool', (SELECT version FROM tools WHERE id = 'x-tool'), backend, host,"
              + " command, state, termination_reason, exit_code, recording_required, recorded, created_at, ended_at"
              + " FROM terminals t, n a, n b WHERE (a.i - 1) * 50 + b.i <= 1002"
              + " AND t.id = (SELECT terminal_id FROM recordings WHERE id = ?)",
          base);
      strings(
          "INSERT INTO recordings (id, user_id, tool_id, parent_id, terminal_id, input_recorded, state, size_bytes,"
              + " duration_millis, started_at, expires_at) SELECT t.id, t.user_id, t.tool_id, t.parent_id, t.id, 0, r.state,"
              + " r.size_bytes, r.duration_millis, t.created_at, r.expires_at FROM terminals t, recordings r"
              + " WHERE t.id LIKE 'exposed-%' AND r.id = ?",
          base);
      strings("UPDATE recordings SET deleted_at = NOW(3) WHERE id = 'exposed-1001'");
      strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = 'exposed-1002'");
      String count = "Earlier recordings of others that someone may now see, and couldn't before: ";

      List<String> preview = previewed(exposing(true, false));
      assertEquals("0", preview.get(0), preview.get(1));
      assertTrue(preview.get(1).contains(count + "1000. "), preview.get(1));
      strings("UPDATE recordings SET deleted_at = NULL WHERE id = 'exposed-1001'");
      preview = previewed(exposing(true, false));
      assertTrue(preview.get(1).contains(count + "more than 1000. "), preview.get(1));

      // Two of Bob's roles that give the same count once
      strings("UPDATE recordings SET deleted_at = NOW(3) WHERE id LIKE 'exposed-%' AND CAST(SUBSTRING(id, 9) AS UNSIGNED) > 10");
      preview = previewed(exposing(true, true));
      assertTrue(preview.get(1).contains(count + "10. "), preview.get(1));

      // Ten users who launch only x-tool, and become reviewers: they see the same ten recordings, which count once, and
      // each of them is named. Only x-tool, so that nobody else's recordings of other tools count
      StringBuilder users = new StringBuilder();
      List<String> ten = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        String who = "x-user-" + i + "@example.com";
        ten.add(who);
        users.append("  - { certIdentity: ").append(who).append(", roles: [xusers] }\n");
      }
      String asUsers =
          exposing(false, false).replace("users:\n", "users:\n" + users)
              .replace("  operators:\n", "  xusers:\n  operators:\n")
              .replace("  x: { name: Zone X }\n", "  x: { name: Zone X, launch: { roles: { rules: { xusers: allow } } } }\n");
      String asReviewers = asUsers.replace("  xusers:\n", "  xusers: { reviewer: true }\n");
      assertTrue(asUsers.contains("x-user-9") && !asUsers.equals(asReviewers), asUsers);
      importTools(asUsers);
      preview = previewed(asReviewers);
      assertTrue(preview.get(1).contains(count + "10. "), preview.get(1));
      assertTrue(preview.get(1).contains("Roles whose users now see everyone's recordings: xusers"), preview.get(1));
      assertTrue(preview.get(1).contains("People who may now see them: " + String.join(", ", ten) + "\n"), preview.get(1));
      // So does the import's report, as applied
      List<String> reviewing = load(context.getBean(Database.class), asReviewers, null);
      assertEquals("0", reviewing.get(0), reviewing.get(1));
      assertTrue(reviewing.get(1).contains("People who may now see them: " + String.join(", ", ten) + "\n"), reviewing.get(1));
      // In the browser too: Bob, a reviewer by support, joining the role, he alone is named
      importTools(asUsers);
      String at = revisionNow();
      JsonNode joining = body(admin(alice, "POST", "/" + userId("bob@example.com") + "/preview",
          "{\"revision\":\"" + at + "\",\"roles\":[\"staff\",\"support\",\"auditors\",\"xusers\"]}"), 200).get("impact");
      assertEquals(10, joining.get("exposure").asInt(), joining.toString());
      assertEquals("[\"bob@example.com\"]", joining.get("exposedPeople").toString(), joining.toString());
      // The role becoming a reviewer: all ten, and the same ten recordings
      JsonNode reviewers =
          body(roles(alice, "POST", "/xusers/preview", "{\"revision\":\"" + at + "\",\"reviewer\":true}"), 200).get("impact");
      assertEquals(10, reviewers.get("exposure").asInt(), reviewers.toString());
      List<String> named = new ArrayList<>();
      reviewers.get("exposedPeople").forEach(p -> named.add(p.asString()));
      assertEquals(ten, named, reviewers.toString());

      // Who's named gains a recording of someone else, not one of their own. One recording, of someone outside: all ten
      strings("UPDATE recordings SET deleted_at = NOW(3) WHERE id LIKE 'exposed-%' AND id <> 'exposed-1'");
      preview = previewed(asReviewers);
      assertTrue(preview.get(1).contains(count + "1. "), preview.get(1));
      assertTrue(preview.get(1).contains("People who may now see them: " + String.join(", ", ten) + "\n"), preview.get(1));
      // One of theirs: the nine others
      ownedBy("exposed-1", ten.get(0));
      preview = previewed(asReviewers);
      assertTrue(preview.get(1).contains(count + "1. "), preview.get(1));
      assertTrue(
          preview.get(1).contains("People who may now see them: " + String.join(", ", ten.subList(1, 10)) + "\n"),
          preview.get(1));
      // Two of them: the one recording is the first one's, so only the second sees it
      String twoUsers = asUsers.replaceAll("(x-user-[2-9]@example.com, roles: )\\[xusers]", "$1[]");
      String twoReviewers = asReviewers.replaceAll("(x-user-[2-9]@example.com, roles: )\\[xusers]", "$1[]");
      assertNotEquals(asUsers, twoUsers);
      importTools(twoUsers);
      preview = previewed(twoReviewers);
      assertTrue(preview.get(1).contains(count + "1. "), preview.get(1));
      assertTrue(preview.get(1).contains("People who may now see them: " + ten.get(1) + "\n"), preview.get(1));
      // A recording of each: each sees the other's
      strings("UPDATE recordings SET deleted_at = NULL WHERE id = 'exposed-2'");
      ownedBy("exposed-2", ten.get(1));
      preview = previewed(twoReviewers);
      assertTrue(preview.get(1).contains(count + "2. "), preview.get(1));
      assertTrue(preview.get(1).contains("People who may now see them: " + ten.get(0) + ", " + ten.get(1) + "\n"),
          preview.get(1));
      // A zone without a recording policy: the gateway uses none of its tools, so repairing it shows them again, as
      // bringing it back from retirement does. The same count, and the same people
      importTools(twoReviewers);
      List<List<String>> shown = new ArrayList<>();
      for (String damage : List.of("recording_optional = NULL", "retired = 1")) {
        strings("UPDATE scopes SET " + damage + " WHERE id = 'zone:x'");
        try {
          preview = previewed(twoReviewers);
          assertEquals("0", preview.get(0), damage + ": " + preview.get(1));
          assertTrue(preview.get(1).contains(count + "2. "), damage + ": " + preview.get(1));
          String people = preview.get(1).lines()
              .filter(line -> line.startsWith("People who may now see them: ")).findFirst().orElseThrow();
          assertTrue(people.contains(ten.get(0)) && people.contains(ten.get(1)), damage + ": " + people);
          shown.add(preview.get(1).lines()
              .filter(line -> line.startsWith(count) || line.startsWith("People who may now see them: ")).toList());
        } finally {
          strings("UPDATE scopes SET recording_optional = 0, retired = 0 WHERE id = 'zone:x'");
        }
      }
      assertEquals(shown.get(1), shown.get(0));
      importTools(twoUsers);
      // As they were
      ownedBy("exposed-1", "alice@example.com");
      ownedBy("exposed-2", "alice@example.com");
      strings("UPDATE recordings SET deleted_at = NULL WHERE id LIKE 'exposed-%' AND CAST(SUBSTRING(id, 9) AS UNSIGNED) <= 10");
      importTools(asUsers);
      // And nothing if it's only another role that lets Bob launch it
      importTools(exposing(true, false));
      preview = previewed(exposing(true, true));
      assertTrue(preview.get(1).contains(count + "none"), preview.get(1));
      assertEquals(
          List.of("0", "Already current: importing it would change nothing. Revision: "
              + strings("SELECT CONCAT(revision, '-', revision_id) FROM configuration").get(0) + "\n"),
          previewed(exposing(true, false)));

      // Bob, disabled, but named as an admin in the settings: he may sign in, so he'd see them
      Database database = context.getBean(Database.class);
      importTools(exposing(false, false).replace("auditors]", "auditors], enabled: false"));
      String auditing = exposing(false, true).replace("auditors]", "auditors], enabled: false");
      assertTrue(previewed(auditing).get(1).contains(count + "none"));
      preview = previewed(database, auditing, "bob@example.com", false);
      assertTrue(preview.get(1).contains(count + "10. "), preview.get(1));
      List<String> applied = load(database, auditing, "bob@example.com");
      assertEquals("0", applied.get(0), applied.get(1));
      assertTrue(applied.get(1).contains(count + "10. "), applied.get(1));
      // And Alice is an admin as well then, with the role or without
      String noAdmin = auditing.replace("roles: [staff, admin, operators]", "roles: [staff, operators]");
      assertNotEquals(auditing, noAdmin);
      assertTrue(previewed(noAdmin).get(1).contains("People who are no longer admins: alice@example.com"));
      preview = previewed(database, noAdmin, "alice@example.com", false);
      assertFalse(preview.get(1).contains("admins: alice@example.com"), preview.get(1));
    } finally {
      strings("DELETE FROM recordings WHERE id LIKE 'exposed-%'");
      strings("DELETE FROM terminals WHERE id LIKE 'exposed-%'");
      importTools(tools);
    }
  }

  /** Each request reads it, as it does admin. Only 1 is on: a damaged flag shows nobody else's, here or in the pages. */
  @Test
  void theReviewerFlagIsReadAtEachRequest() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String report = record(alice, "b-report", "{}");
      String his = record(bob, "b-report", "{}");
      assertActions("REPLAY DOWNLOAD", report);
      strings("UPDATE roles SET reviewer = 0 WHERE id = 'support'");
      assertActions("none", report);
      assertActions("REPLAY DOWNLOAD", his);
      strings("UPDATE roles SET reviewer = 1 WHERE id = 'support'");
      assertActions("REPLAY DOWNLOAD", report);

      // Damaged: off for the gateway, and so for People and Roles
      for (String damaged : List.of("2", "-1", "127")) {
        strings("UPDATE roles SET reviewer = " + damaged + " WHERE id = 'support'");
        assertActions("none", report);
        assertActions("REPLAY DOWNLOAD", his);
        JsonNode person = get(alice, "/admin/people/" + userId("bob@example.com")).get("person");
        assertEquals("USER", person.get("kind").asString(), damaged + ": " + person);
        for (JsonNode role : get(alice, "/admin/roles").get("items")) {
          if (role.get("id").asString().equals("support")) {
            assertFalse(role.get("reviewer").asBoolean(), damaged + ": " + role);
            assertEquals("USER", role.get("kind").asString(), damaged + ": " + role);
          }
        }
        // An import repairs it, and counts what Bob then sees as newly exposed
        List<String> preview = previewed(withReviewers(REVIEWERS));
        assertEquals("0", preview.get(0), preview.get(1));
        assertTrue(preview.get(1).contains("Roles whose users now see everyone's recordings: support"), preview.get(1));
        assertTrue(preview.get(1).contains("People who may now see them: bob@example.com"), preview.get(1));
        String summary = importTools(withReviewers(REVIEWERS));
        assertNotEquals("Already current", summary);
        assertEquals(List.of("1"), strings("SELECT CAST(reviewer AS CHAR) FROM roles WHERE id = 'support'"));
        assertActions("REPLAY DOWNLOAD", report);
      }
    } finally {
      importTools(tools);
    }
  }

  /**
   * Bob as a user who launches b-report, and as a reviewer who doesn't: neither lets him see Alice's recording of it,
   * which only the launches of one with the kind of the other would. Imports switch between the two while he asks, on a
   * connection at READ COMMITTED as well as at the server's level: what he may see is always of one of them.
   */
  @Test
  void recordingRightsAreOfOneConfiguration() throws Exception {
    String asUser = withReviewers(REVIEWERS.replace("  support:\n    reviewer: true\n", "  support: {}\n"));
    String asReviewer = withReviewers(REVIEWERS).replace(B5, "b5: { name: System B5 }");
    assertNotEquals(asUser, asReviewer);
    String name = context.getBean(TerminaliaProperties.class).database().name();
    try (Database committed = database(name)) {
      rows(committed, "SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED");
      assertEquals(List.of("READ-COMMITTED"), rows(committed, "SELECT @@SESSION.transaction_isolation"));
      importTools(asUser);
      String hers = record(alice, "b-report", "{}");
      String aliceId = userId("alice@example.com");
      String bobId = userId("bob@example.com");
      List<ToolStore> stores = List.of(new ToolStore(committed), new ToolStore(context.getBean(Database.class)));
      // Each on its own
      for (String file : List.of(asUser, asReviewer)) {
        importTools(file);
        assertActions("none", hers);
        for (ToolStore store : stores) {
          assertFalse(store.recordingAccess(bobId).join().sees(aliceId, "b-report"), file);
        }
      }
      // And while they change
      java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
      CompletableFuture<Void> switching =
          CompletableFuture.runAsync(
              () -> {
                try {
                  for (int i = 0; i < 30; i++) {
                    importTools(i % 2 == 0 ? asUser : asReviewer);
                  }
                } catch (Exception e) {
                  throw new CompletionException(e);
                } finally {
                  done.set(true);
                }
              });
      Set<com.terminalia.tool.RecordingAccess.Kind> kinds = java.util.EnumSet.noneOf(com.terminalia.tool.RecordingAccess.Kind.class);
      Set<Boolean> launches = new java.util.HashSet<>();
      int asked = 0;
      while (!done.get()) {
        for (ToolStore store : stores) {
          var access = store.recordingAccess(bobId).join();
          kinds.add(access.kind());
          launches.add(access.tools().contains("b-report"));
          assertFalse(access.sees(aliceId, "b-report"), access.kind() + " " + access.tools());
          // Exactly one of the two
          assertEquals(access.kind() == com.terminalia.tool.RecordingAccess.Kind.USER, access.tools().contains("b-report"),
              access.kind() + " " + access.tools());
          asked++;
        }
      }
      switching.join();
      assertTrue(asked > 30, String.valueOf(asked));
      // Both were seen, so the check ran across the changes
      assertEquals(2, kinds.size(), kinds.toString());
      assertEquals(2, launches.size(), launches.toString());
      assertEquals(List.of("READ-COMMITTED"), rows(committed, "SELECT @@SESSION.transaction_isolation"));
    } finally {
      importTools(tools);
    }
  }

  /**
   * A definition that's JSON null can't be used, but the others can, and recordings are still listed. An import repairs
   * it, as it can compare it with the file.
   */
  @Test
  void aNullDefinitionHidesOnlyItsOwnTool() throws Exception {
    try {
      importTools(withReviewers(REVIEWERS));
      String report = record(alice, "b-report", "{}");
      String status = record(bob, "a-status", "{}");
      for (String damage : List.of("'null'", "' null '", "'[]'")) {
        strings(DEFINITION + damage + " WHERE t.id = 'b-report'");
        assertActions("none", report);
        assertActions("REPLAY DOWNLOAD", status);
        assertEquals(200, send(bob, "GET", "/api/v1/recordings?limit=100", null, false).statusCode());
        assertEquals(200, send(bob, "GET", "/api/v1/tools", null, false).statusCode());
        assertFalse(offered(bob).contains("b-report"), offered(bob));
        assertEquals(200, send(alice, "GET", "/api/v1/admin/people/" + userId("bob@example.com"), null, false).statusCode());
        assertEquals(200, send(alice, "GET", "/api/v1/admin/roles", null, false).statusCode());
        List<String> preview = previewed(withReviewers(REVIEWERS));
        assertEquals("0", preview.get(0), preview.get(1));
        String summary = importTools(withReviewers(REVIEWERS));
        assertNotEquals("Already current", summary);
        assertActions("REPLAY DOWNLOAD", report);
        assertTrue(offered(bob).contains("b-report"), offered(bob));
      }
    } finally {
      importTools(tools);
    }
  }



  /** Its owner, tool or path, which decide who may see it, was changed in the database. The terminal has them too. */
  @Test
  void aRecordingThatDoesntAgreeWithItsTerminalIsHidden() throws Exception {
    String bobId = get(bob, "/me").get("id").asString();
    try {
      importTools(withReviewers(REVIEWERS));
      String hers = record(alice, "b-direct", "{}");
      String his = record(bob, "a-status", "{}");
      assertActions("none", hers);
      assertActions("REPLAY DOWNLOAD", his);
      String stored = "SELECT CONCAT_WS(' ', user_id, tool_id, parent_id) FROM recordings WHERE id = ?";
      for (String change :
          List.of(
              "parent_id = 'system:b/b5'", "parent_id = 'system:b/b5', tool_id = 'b-report'", "user_id = '" + bobId + "'",
              "parent_id = 'tool:b-report'")) {
        List<String> before = strings(stored, hers);
        strings("UPDATE recordings SET " + change + " WHERE id = ?", hers);
        assertNotEquals(before, strings(stored, hers));
        assertActions("none", hers);
        assertEquals("none", actions(alice, hers), change);
        // The others are still there
        assertActions("REPLAY DOWNLOAD", his);
        strings(
            "UPDATE recordings r JOIN terminals t ON t.id = r.terminal_id SET r.user_id = t.user_id, r.tool_id = t.tool_id,"
                + " r.parent_id = t.parent_id WHERE r.id = ?",
            hers);
        assertEquals("REPLAY DOWNLOAD", actions(alice, hers));
      }
      // Damaged in the same way in both
      for (String table : List.of("recordings", "terminals")) {
        strings(
            "UPDATE " + table + " SET parent_id = 'tool:b-direct' WHERE id = (SELECT * FROM (SELECT "
                + (table.equals("recordings") ? "id" : "terminal_id") + " FROM recordings WHERE id = ?) x)",
            hers);
      }
      for (String what : List.of("", "/content", "/download")) {
        assertEquals(404, send(alice, "GET", "/api/v1/recordings/" + hers + what, null, false).statusCode());
      }
      assertFalse(get(alice, "/recordings?limit=100").toString().contains(hers));
      strings("UPDATE terminals SET parent_id = 'zone:b' WHERE id = (SELECT terminal_id FROM recordings WHERE id = ?)", hers);
      String audited = "SELECT DISTINCT outcome FROM audit_events WHERE details = ? AND occurred_at >= ALL"
          + " (SELECT occurred_at FROM audit_events WHERE details = ?)";
      await("it's audited", () -> strings(audited, hers, hers).equals(List.of("DENIED")));
    } finally {
      importTools(tools);
    }
  }

  /** Before the hourly clean-up deletes it, which could also fail for a while. */
  @Test
  void anExpiredRecordingIsHidden() throws Exception {
    String his = record(bob, "casual", "{}");
    assertActions("REPLAY DOWNLOAD", his);
    strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", his);
    assertEquals(1, strings(FINISHED, his).size());
    // That checks the terminal too: it still says that it was recorded
    assertActions("none", his);
    assertEquals("none", actions(alice, his));
    strings("UPDATE recordings SET expires_at = '2999-01-01' WHERE id = ?", his);
    assertActions("REPLAY DOWNLOAD", his);

    // Also while it's still running
    String running = launch(bob, "cat", "{}");
    String recording = recordingOf(running);
    assertTrue(get(bob, "/terminals/" + running).hasNonNull("recordingId"));
    strings("UPDATE recordings SET expires_at = '2020-01-01' WHERE id = ?", recording);
    JsonNode terminal = get(bob, "/terminals/" + running);
    assertFalse(terminal.hasNonNull("recordingId"));
    assertTrue(terminal.get("recorded").asBoolean());
    terminate(bob, running);
  }

  @Test
  void pagesOfRecordingsAreFull() throws Exception {
    List<String> copies = new ArrayList<>();
    try {
      importTools(withReviewers(REVIEWERS));
      List<String> sources = List.of(record(alice, "b-report", "{}"), record(alice, "b-restore", "{}"), record(bob, "b-report", "{}"));
      // Hidden ones between those that aren't, some of them at the same time
      List<String> visible = new ArrayList<>();
      for (int i = 0; i < 60; i++) {
        String id = java.util.UUID.randomUUID().toString();
        String source = sources.get(i % 4 == 3 ? 2 : i % 4 == 0 ? 0 : 1);
        String at = "2020-01-01 00:00:" + String.format("%02d", i / 8);
        strings(
            "INSERT INTO terminals SELECT ?, user_id, tool_id, parent_id, zone_name, system_name, tool_name, tool_version,"
                + " backend, host, command, state, termination_reason, exit_code, recording_required, recorded, ?, ended_at"
                + " FROM terminals WHERE id = (SELECT terminal_id FROM recordings WHERE id = ?)",
            id, java.time.LocalDateTime.parse(at.replace(' ', 'T')), source);
        strings(
            "INSERT INTO recordings (id, user_id, tool_id, parent_id, terminal_id, input_recorded, state, size_bytes,"
                + " duration_millis, started_at, expires_at) SELECT ?, user_id, tool_id, parent_id, ?, 0, state, size_bytes,"
                + " duration_millis, ?, expires_at FROM recordings WHERE id = ?",
            id, id, java.time.LocalDateTime.parse(at.replace(' ', 'T')), source);
        copies.add(id);
        if (!source.equals(sources.get(1))) {
          visible.add(at + " " + id);
        }
      }
      visible.sort(java.util.Comparator.reverseOrder());
      List<String> expected = visible.stream().map(v -> v.substring(20)).toList();
      String his = get(bob, "/me").get("id").asString();
      String her = get(alice, "/me").get("id").asString();
      assertEquals(expected, pages("", 7));
      assertEquals(expected, pages("&toolId=b-report", 10));
      assertEquals(List.of(), pages("&toolId=b-restore", 10));
      List<String> own = strings("SELECT id FROM recordings WHERE user_id = ? AND started_at < '2021-01-01'", his);
      assertEquals(expected.stream().filter(own::contains).toList(), pages("&userId=" + his, 4));
      assertEquals(expected.stream().filter(id -> !own.contains(id)).toList(), pages("&userId=" + her, 5));
      assertEquals(List.of(), pages("&userId=nobody", 5));

      // More hidden ones in front of them than a list looks through at first
      String numbers = "WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 50)";
      strings(
          "INSERT INTO terminals " + numbers + " SELECT CONCAT('bulk-', a.i, '-', b.i), user_id, tool_id, parent_id,"
              + " zone_name, system_name, tool_name, tool_version, backend, host, command, state, termination_reason,"
              + " exit_code, recording_required, recorded, '2020-06-01', ended_at FROM terminals t, n a, n b"
              + " WHERE t.id = (SELECT terminal_id FROM recordings WHERE id = ?)",
          sources.get(1));
      strings(
          "INSERT INTO recordings (id, user_id, tool_id, parent_id, terminal_id, input_recorded, state, size_bytes,"
              + " duration_millis, started_at, expires_at) SELECT t.id, t.user_id, t.tool_id, t.parent_id, t.id, 0, r.state,"
              + " r.size_bytes, r.duration_millis, t.created_at, r.expires_at FROM terminals t, recordings r"
              + " WHERE t.id LIKE 'bulk-%' AND r.id = ?",
          sources.get(1));
      assertEquals(List.of("2500"), strings("SELECT CAST(COUNT(*) AS CHAR) FROM recordings WHERE id LIKE 'bulk-%'"));
      // A user sees only their own: writing someone else's id differently doesn't make their recordings the user's
      var access = com.terminalia.tool.RecordingAccess.of(her, List.of(), List.of("b-report"));
      var store = new TerminalStore(context.getBean(Database.class));
      var end = java.time.LocalDateTime.parse("2021-01-01T00:00:00");
      for (String filter : List.of(his, his + " ", his + "   ", his.toUpperCase(java.util.Locale.ROOT))) {
        var page = store.recordings(access, false, filter, null, null, end, null, 1).join();
        assertEquals(List.of(), page.items(), filter);
        assertNull(page.next(), filter);
      }
      var hers = store.recordings(access, false, null, null, null, end, null, 100).join().items();
      assertTrue(hers.stream().allMatch(r -> r.userId().equals(her) && r.toolId().equals("b-report")), hers.toString());
      assertEquals(expected, pages("", 7));
      assertEquals(expected, pages("&toolId=b-report", 10));
      assertEquals(List.of(), pages("&toolId=b-restore", 10));
      assertEquals(expected.stream().filter(own::contains).toList(), pages("&userId=" + his, 4));
      assertEquals(expected.stream().filter(id -> !own.contains(id)).toList(), pages("&userId=" + her, 5));
    } finally {
      strings("DELETE FROM recordings WHERE id LIKE 'bulk-%'");
      strings("DELETE FROM terminals WHERE id LIKE 'bulk-%'");
      for (String id : copies) {
        strings("DELETE FROM recordings WHERE id = ?", id);
        strings("DELETE FROM terminals WHERE id = ?", id);
      }
      importTools(tools);
    }
  }

  /** A statement can't have more than 65,535 parameters, and what's in the database can't become SQL. */
  @Test
  void listsRecordingsWhateverTheNumberOfSettings() throws Exception {
    String recording = record(alice, "casual", "{}");
    var store = new TerminalStore(context.getBean(Database.class));
    var reviewer = List.of(new com.terminalia.tool.RecordingAccess.Role("role", false, true));
    List<String> tools = new java.util.ArrayList<>(List.of("x') OR 1 = 1 OR r.id IN ('", "x\\", "é", ""));
    var odd = com.terminalia.tool.RecordingAccess.of("nobody", reviewer, tools);
    assertEquals(List.of(), store.recordings(odd, false, null, null, null, null, null, 100).join().items());
    for (int i = 0; i < 70_000; i++) {
      tools.add("unknown-" + i);
    }
    tools.add("casual");
    var many = com.terminalia.tool.RecordingAccess.of("nobody", reviewer, tools);
    var found = store.recordings(many, false, null, null, null, null, null, 100).join().items();
    assertTrue(found.stream().anyMatch(r -> r.id().equals(recording)));
    assertTrue(found.stream().allMatch(r -> r.toolId().equals("casual")), found.toString());
  }

  /** What Bob sees of 2020, page by page. Each but the last is full, and the last one says so. */
  private static List<String> pages(String query, int size) throws Exception {
    List<String> found = new ArrayList<>();
    String cursor = "";
    while (true) {
      JsonNode page = get(bob, "/recordings?limit=" + size + "&startedBefore=2021-01-01T00:00:00Z" + query + cursor);
      page.get("items").forEach(each -> found.add(each.get("id").asString()));
      if (!page.hasNonNull("nextCursor")) {
        assertTrue(page.get("items").size() > 0 || found.isEmpty(), "an empty page after the last one");
        return found;
      }
      assertEquals(size, page.get("items").size());
      cursor = "&cursor=" + page.get("nextCursor").asString();
    }
  }

  /** Also by the request for its details, with which the page starts. */
  @Test
  void auditsRefusedViews() throws Exception {
    String hers = record(alice, "casual", "{}");
    assertEquals(404, send(bob, "GET", "/api/v1/recordings/" + hers, null, false).statusCode());
    String audited = "SELECT CONCAT(event_type, ' ', outcome, ' ', tool_id) FROM audit_events WHERE details = ?";
    await("it's audited", () -> strings(audited, hers).equals(List.of("VIEW_RECORDING DENIED casual")));
  }

  private static HttpResponse<String> preview(HttpClient client, String tool, String params) throws Exception {
    return send(client, "POST", "/api/v1/tools/" + tool + "/preview", "{\"params\":" + params + "}", true);
  }

  private static String texts(String preview) {
    List<String> texts = new ArrayList<>();
    Json.MAPPER.readTree(preview).get("command").forEach(a -> texts.add(a.get("text").asString()));
    return Json.write(texts);
  }

  /** Whatever sends the request, it may not be the gateway's page. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"ratio\":2.50000000000000001",
        "\"ratio\":0.99999999999999999",
        "\"ratio\":1e-350",
        "\"ratio\":1e999999999",
        "\"ratio\":\"1\"",
        "\"lines\":5.0",
        "\"lines\":99999999999999999999",
        "\"lines\":[5]",
        "\"lines\":5,\"lines\":6",
        "\"fix\":false",
        "\"secret:demo-token\":\"x\"",
      })
  void refusesWhatIsntExact(String params) throws Exception {
    String all = "{\"fix\":true," + params + "}";
    assertEquals(400, post(bob, ARGUMENTS, all).statusCode());
    assertEquals(400, preview(bob, ARGUMENTS, all).statusCode());
  }

  @Test
  void previewsOnlyCommandsTheUserMaySee() throws Exception {
    HttpResponse<String> shown = preview(bob, ARGUMENTS, "{\"fix\":true,\"token\":\"****\"}");
    assertEquals(200, shown.statusCode(), shown.body());
    assertEquals(
        "[\"/usr/bin/printf\",\"--fix\",\"--lines=5\",\"--token\",\"****\",\"****\"]",
        texts(shown.body()));
    assertTrue(Json.MAPPER.readTree(shown.body()).get("partial").asBoolean());
    assertEquals(400, preview(bob, ARGUMENTS, "{\"fix\":true,\"lines\":10}").statusCode());
    assertEquals(403, preview(bob, "cat", "{}").statusCode());
    assertEquals(403, preview(bob, "secret", "{}").statusCode());
    assertEquals(403, preview(bob, "no-such-tool", "{}").statusCode());
    get(bob, "/tools")
        .get("items")
        .forEach(t -> assertEquals(t.get("id").asString().equals(ARGUMENTS), t.has("command"), t.toString()));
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
        ImportFile.parse(tools).tools().stream().filter(t -> t.id().equals("login")).findFirst().orElseThrow();
    String good = Json.write(login);
    // Its only parameter is the sensitive one: a variant's limit of it would show its values
    assertEquals(1, login.params().size());
    assertEquals(2, good.split("\"limit\":null", -1).length, good);
    Map<String, String> stored =
        Map.of(
            "old-default", good.replace("\"defaultValue\":null", "\"defaultValue\":\"dummy-value\""),
            "old-enum",
                good.replace("\"type\":\"STRING\"", "\"type\":\"ENUM\"")
                    .replace("\"values\":[]", "\"values\":[\"dummy-value\"]"),
            "old-limit", good.replace("\"limit\":null", "\"limit\":{\"values\":[\"dummy-value\"],\"min\":null,\"max\":null}"),
            "old-good", good);
    Database database = context.getBean(Database.class);
    try {
      for (var tool : stored.entrySet()) {
        String definition = tool.getValue().replace("\"id\":\"login\"", "\"id\":\"" + tool.getKey() + "\"");
        assertEquals(!tool.getKey().equals("old-good"), definition.contains("dummy-value"));
        strings(
            "INSERT INTO scopes (id, kind, parent_id, name, retired) VALUES (?, 'TOOL', 'zone:general', 'Old', 0)"
                + " ON DUPLICATE KEY UPDATE retired = 0",
            "tool:" + tool.getKey());
        database
            .transaction(
                c ->
                    c.preparedQuery(
                            "INSERT INTO tool_versions (tool_id, version, definition, created_at)"
                                + " VALUES (?, 1, ?, NOW(3)) ON DUPLICATE KEY UPDATE definition = VALUES(definition)")
                        .execute(Tuple.of(tool.getKey(), definition))
                        .compose(
                            ignored ->
                                c.preparedQuery(
                                        "INSERT INTO tools (id, scope_id, version, updated_at)"
                                            + " VALUES (?, ?, 1, NOW(3)) ON DUPLICATE KEY UPDATE version = 1")
                                    .execute(Tuple.of(tool.getKey(), "tool:" + tool.getKey())))
                        .compose(
                            ignored ->
                                c.preparedQuery(
                                        "INSERT INTO launch_role_rules (scope_id, role_id, decision)"
                                            + " VALUES (?, 'staff', 'ALLOW') ON DUPLICATE KEY UPDATE decision = 'ALLOW'")
                                    .execute(Tuple.of("tool:" + tool.getKey()))))
            .get(10, TimeUnit.SECONDS);
      }
      String offered = get(bob, "/tools").toString();
      assertFalse(offered.contains("dummy-value"), offered);
      assertTrue(offered.contains("old-good"), offered);
      for (String id : List.of("old-default", "old-enum", "old-limit")) {
        assertFalse(offered.contains(id), offered);
        for (String params : List.of("{}", "{\"token\":\"another-value\"}", "{\"token\":\"dummy-value\"}")) {
          for (HttpResponse<String> response : List.of(post(bob, id, params), preview(bob, id, params))) {
            assertEquals(403, response.statusCode(), response.body());
            assertFalse(response.body().contains("dummy-value"));
          }
        }
      }
      // People: listed, but denied, with what's wrong, and nothing shows the value
      JsonNode access = get(alice, "/admin/people/" + userId("bob@example.com"));
      String people = access.toString();
      assertFalse(people.contains("dummy-value"), people);
      assertTrue(launchOf(access, "old-good").get("allowed").asBoolean(), people);
      Map<String, String> problems =
          Map.of(
              "old-default", "parameter token: a sensitive parameter can't have a default",
              "old-enum", "parameter token: only a string can be sensitive",
              "old-limit", "parameter token: its limit doesn't suit it");
      for (var expected : problems.entrySet()) {
        JsonNode launch = launchOf(access, expected.getKey());
        assertFalse(launch.get("allowed").asBoolean(), launch.toString());
        assertTrue(launch.get("problems").toString().contains(expected.getValue()), launch.toString());
      }
    } finally {
      // Only what this made, which an import would keep as retired, damaged as it is: no export would work then
      for (String id : stored.keySet()) {
        strings("DELETE FROM launch_role_rules WHERE scope_id = ?", "tool:" + id);
        strings("DELETE FROM tools WHERE id = ?", id);
        strings("DELETE FROM tool_versions WHERE tool_id = ?", id);
        strings("DELETE FROM scopes WHERE id = ?", "tool:" + id);
      }
      importTools(tools);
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
    // It's still there, but everyone can see that it's ending
    JsonNode ending = get(bob, "/terminals/" + id);
    assertEquals("RUNNING", ending.get("state").asString());
    assertEquals("USER_REQUEST", ending.get("terminationReason").asString());
    assertFalse(ending.has("endedAt"));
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
      importTools(tools.replace("displayName: Bob,", "displayName: Bob, enabled: false,"));
      assertEquals(403, send(bob, "GET", "/api/v1/me", null, false).statusCode());
      for (Browser browser : browsers) {
        assertEquals(1000, browser.closed.get(15, TimeUnit.SECONDS));
      }
      assertEquals("USER_DISABLED", get(alice, "/terminals/" + last).get("terminationReason").asString());
    } finally {
      importTools(tools);
    }
    assertEquals(200, send(bob, "GET", "/api/v1/me", null, false).statusCode());
  }

  /** What the marker has while the disk is away: nothing if it's not there. */
  @ParameterizedTest
  @ValueSource(strings = {"", "damaged", "00000000-0000-4000-8000-000000000000"})
  void recordsNothingWhileTheDiskIsAway(String other) throws Exception {
    Path recordings = context.getBean(TerminaliaProperties.class).recordings().directory();
    Path storageId = recordings.resolve("storage-id");
    String right = Files.readString(storageId);
    Set<Path> before = filesIn(recordings);
    Files.deleteIfExists(marker);
    try {
      if (other.isEmpty()) {
        Files.delete(storageId);
      } else {
        Files.writeString(storageId, other);
      }

      // Has to be recorded, so it doesn't run. More often than the limit of 3, so each gives its place back
      for (int i = 0; i < 4; i++) {
        HttpResponse<String> refused = post(bob, "marker", "{}");
        assertEquals(503, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("recordings can't be saved"), refused.body());
      }
      assertFalse(Files.exists(marker));
      String id = latest("marker");
      awaitRecording(id, "FAILED");
      await("its end is saved", () -> state(id).equals("FAILED"));
      assertFalse(get(bob, "/terminals/" + id).has("recorded"));
      List<String> why = audited(id, "END");
      assertEquals(1, why.size());
      assertTrue(why.get(0).contains(other.equals("damaged") ? "is damaged" : "isn't the directory"), why.get(0));

      // Goes on without
      HttpResponse<String> unrecorded = post(bob, "casual", "{}");
      assertEquals(201, unrecorded.statusCode(), unrecorded.body());
      JsonNode casual = Json.MAPPER.readTree(unrecorded.body());
      assertFalse(casual.get("recorded").asBoolean());
      assertFalse(casual.has("recordingId"));
      String casualId = casual.get("id").asString();
      awaitRecording(casualId, "FAILED");
      assertEquals(1, audited(casualId, "RECORD").size());
      await("it ended", () -> state(casualId).equals("EXITED"));
      assertFalse(get(bob, "/terminals/" + casualId).get("recorded").asBoolean());

      // Never recorded
      String off = launch(bob, SCRIPT, "{\"word\":\"one\"}");
      assertFalse(get(bob, "/terminals/" + off).get("recorded").asBoolean());
      assertEquals(List.of(), audited(off, "RECORD"));
      terminate(bob, off);
      Set<Path> after = filesIn(recordings);
      after.remove(storageId);
      before.remove(storageId);
      assertEquals(before, after);
    } finally {
      Files.writeString(storageId, right);
    }

    // It's back, and the gateway hasn't been restarted
    String id = launch(bob, "marker", "{}");
    awaitRecording(id, "COMPLETE");
    assertTrue(Files.exists(fileOf(id)));
    assertTrue(get(bob, "/terminals/" + id).get("recorded").asBoolean());
    // That stays known once the recording is gone
    strings("DELETE FROM recordings WHERE terminal_id = ?", id);
    assertTrue(get(bob, "/terminals/" + id).get("recorded").asBoolean());
  }

  /** The details of what failed. */
  private static List<String> audited(String terminal, String type) {
    return strings(
        "SELECT details FROM audit_events WHERE terminal_id = ? AND event_type = ? AND outcome = 'FAILED'", terminal, type);
  }

  private static Set<Path> filesIn(Path directory) throws IOException {
    try (var files = Files.list(directory)) {
      return files.collect(Collectors.toCollection(HashSet::new));
    }
  }

  /** Its writes after the header wait until {@code goesOn}, as on a disk that doesn't answer. */
  private static final class StallingFile implements RecordingFile {
    private final RecordingFile file;
    private final CountDownLatch stalled;
    private final CountDownLatch goesOn;
    private boolean hasHeader;

    StallingFile(RecordingFile file, CountDownLatch stalled, CountDownLatch goesOn) {
      this.file = file;
      this.stalled = stalled;
      this.goesOn = goesOn;
    }

    @Override
    public void write(byte[] data) throws IOException {
      if (hasHeader) {
        stalled.countDown();
        try {
          goesOn.await();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
      hasHeader = true;
      file.write(data);
    }

    @Override
    public void sync() throws IOException {
      file.sync();
    }

    @Override
    public long size() {
      return file.size();
    }

    @Override
    public void close() throws IOException {
      file.close();
    }
  }

  /** Both reading the marker and writing a recording wait for the disk here, and the others must not wait for them. */
  @Test
  void supervisesTerminalsWhileTheDiskStalls() throws Exception {
    TerminaliaProperties.Recordings config = context.getBean(TerminaliaProperties.class).recordings();
    Path storageId = config.directory().resolve("storage-id");
    Path kept = storageId.resolveSibling("storage-id.kept");
    CountDownLatch stalled = new CountDownLatch(1);
    CountDownLatch goesOn = new CountDownLatch(1);
    AtomicInteger files = new AtomicInteger();
    withManager(
        config.key(), file -> files.getAndIncrement() == 0 ? new StallingFile(file, stalled, goesOn) : file, 1,
        (manager, user, store) -> {
          String waiting = manager.launch(user, "stubborn", Map.of(), 80, 24).get(10, TimeUnit.SECONDS).id();
          String other = manager.launch(user, "stubborn", Map.of(), 80, 24).get(10, TimeUnit.SECONDS).id();
          Files.move(storageId, kept);
          try {
            // Reading it blocks for as long as nobody writes to it
            assertEquals(0, new ProcessBuilder("mkfifo", storageId.toString()).start().waitFor());
            TestBackends.deleteExpiredRecordingsSoon(manager);
            assertTrue(stalled.await(10, TimeUnit.SECONDS));
            // Longer than it would take to use up the shared threads, with one more waiting every second
            Thread.sleep(6000);

            // It ignores that it should end, so the check that runs every second has to kill it
            manager.terminate(user, other).get(10, TimeUnit.SECONDS);
            await("the other one is killed", () -> state(other).equals("TERMINATED"));

            // Launches do wait for the disk: the first has the only thread. The next one can still be cancelled
            var blocked = manager.launch(user, "marker", Map.of(), 80, 24);
            await("it waits for the disk", () -> launchers.getActiveCount() == 1);
            var queued = manager.launch(user, "leaky", Map.of(), 80, 24);
            await("the next one is queued", () -> launchers.getQueue().size() == 1);
            manager.terminate(user, latest("leaky")).get(5, TimeUnit.SECONDS);
            assertThrows(ExecutionException.class, () -> queued.get(5, TimeUnit.SECONDS));
            assertFalse(blocked.isDone());
          } finally {
            goesOn.countDown();
            // Opened for both, so this doesn't wait for a reader
            try (var pipe = Files.newByteChannel(storageId, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
              pipe.write(ByteBuffer.wrap(Files.readAllBytes(kept)));
            }
            Files.move(kept, storageId, StandardCopyOption.REPLACE_EXISTING);
          }
          // Nothing of it is lost
          manager.terminate(user, waiting).get(10, TimeUnit.SECONDS);
          awaitRecording(waiting, "COMPLETE");
        });
  }

  /** Copies of a recording whose files are pipes: whoever opens or reads one waits until it's written to. */
  private static List<String> stalledCopies(String recording, int count) throws Exception {
    Path directory = context.getBean(TerminaliaProperties.class).recordings().directory();
    List<String> copies = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String id = UUID.randomUUID().toString();
      strings(
          "INSERT INTO terminals (id, user_id, tool_id, tool_name, tool_version, backend, command, state, created_at,"
              + " ended_at, parent_id, zone_name, system_name, recording_required) SELECT ?, t.user_id, t.tool_id,"
              + " t.tool_name, t.tool_version, t.backend, t.command, t.state, t.created_at, t.ended_at, t.parent_id,"
              + " t.zone_name, t.system_name, t.recording_required FROM terminals t"
              + " JOIN recordings r ON r.terminal_id = t.id WHERE r.id = ?",
          id, recording);
      strings(
          "INSERT INTO recordings (id, user_id, terminal_id, tool_id, parent_id, input_recorded, state, size_bytes,"
              + " duration_millis, started_at, expires_at) SELECT ?, user_id, ?, tool_id, parent_id, input_recorded,"
              + " state, size_bytes, duration_millis, started_at, expires_at FROM recordings WHERE id = ?",
          id, id, recording);
      Path pipe = directory.resolve(id + ".cast.enc");
      assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
      copies.add(id);
    }
    return copies;
  }

  private static CompletableFuture<HttpResponse<String>> read(HttpClient client, String recording, String how) {
    URI uri = URI.create("https://" + authority + "/api/v1/recordings/" + recording + how);
    return client.sendAsync(HttpRequest.newBuilder(uri).build(), BodyHandlers.ofString());
  }

  /** While as many recordings as possible wait for the disk. */
  private static void everythingElseWorks(String recording) throws Exception {
    for (String how : List.of("/content", "/download")) {
      HttpResponse<String> refused = read(alice, recording, how).get(5, TimeUnit.SECONDS);
      assertEquals(503, refused.statusCode(), refused.body());
      assertTrue(refused.body().contains("\"busy\""), refused.body());
      assertEquals(Optional.empty(), refused.headers().firstValue("Content-Disposition"));
    }
    // Who may not see one is told so, as always: Bob, of Alice's
    String hers = UUID.randomUUID().toString();
    String alice = "(SELECT id FROM users WHERE cert_identity = 'alice@example.com')";
    try {
      strings(
          "INSERT INTO terminals (id, user_id, tool_id, tool_name, tool_version, backend, command, state, created_at,"
              + " ended_at, parent_id, zone_name, system_name, recording_required) SELECT ?, " + alice + ", t.tool_id,"
              + " t.tool_name, t.tool_version, t.backend, t.command, t.state, t.created_at, t.ended_at, t.parent_id,"
              + " t.zone_name, t.system_name, t.recording_required FROM terminals t"
              + " JOIN recordings r ON r.terminal_id = t.id WHERE r.id = ?",
          hers, recording);
      strings(
          "INSERT INTO recordings (id, user_id, terminal_id, tool_id, parent_id, input_recorded, state, size_bytes,"
              + " duration_millis, started_at, expires_at) SELECT ?, " + alice + ", ?, tool_id, parent_id, input_recorded,"
              + " state, size_bytes, duration_millis, started_at, expires_at FROM recordings WHERE id = ?",
          hers, hers, recording);
      for (String how : List.of("/content", "/download")) {
        assertEquals(404, read(bob, hers, how).get(5, TimeUnit.SECONDS).statusCode(), how);
      }
    } finally {
      // The denials are audited with the terminal, which stays: the recording is deleted, so nobody sees it again
      strings("UPDATE recordings SET deleted_at = NOW(3) WHERE id = ?", hers);
    }
    String denied = "SELECT CONCAT(event_type, ' ', outcome) FROM audit_events WHERE terminal_id = ? ORDER BY event_type";
    await("the denials are audited", () -> strings(denied, hers).equals(List.of("DOWNLOAD_RECORDING DENIED", "VIEW_RECORDING DENIED")));
    assertFalse(get(bob, "/recordings").get("items").isEmpty());

    // This one is ended because nobody is attached, the other one is killed
    String unrecorded = launch(bob, "flood", "{}");
    String stubborn = launch(bob, "stubborn", "{}");
    terminate(bob, stubborn);
    await("it's killed", () -> state(stubborn).equals("TERMINATED"));
    await("it's ended", () -> state(unrecorded).equals("TERMINATED"));
    assertEquals("DETACH_TIMEOUT", get(bob, "/terminals/" + unrecorded).get("terminationReason").asString());
  }

  @Test
  void saysThatARecordingCannotBeReadIfItsDiskStallsForLong() throws Exception {
    RecordingReads reads = context.getBean(RecordingReads.class);
    String terminal = launch(bob, "casual", "{}");
    awaitRecording(terminal, "COMPLETE");
    byte[] stored = Files.readAllBytes(fileOf(terminal));
    await("no recording is read", () -> TestReads.active(reads) == 0);
    var server = (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
    var connector = server.getTomcat().getConnector();
    long timeout = connector.getAsyncTimeout();
    List<String> copies = stalledCopies(recordingOf(terminal), 2);
    try {
      connector.setAsyncTimeout(1000);
      var replay = read(alice, copies.get(0), "/content");
      var download = read(alice, copies.get(1), "/download");
      for (var late : List.of(replay, download)) {
        HttpResponse<String> response = late.get(10, TimeUnit.SECONDS);
        assertEquals(503, response.statusCode(), response.body());
        assertTrue(response.body().contains("The recording can't be read at the moment"), response.body());
        assertEquals(Optional.empty(), response.headers().firstValue("Content-Disposition"));
      }
      assertEquals(2, TestReads.active(reads));
    } finally {
      connector.setAsyncTimeout(timeout);
      for (String copy : copies) {
        try (var pipe = Files.newByteChannel(fileOf(copy), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
          pipe.write(ByteBuffer.wrap(stored));
        }
        Files.delete(fileOf(copy));
        strings("DELETE FROM recordings WHERE id = ?", copy);
      }
    }
    await("both places are free again", () -> TestReads.active(reads) == 0);
  }

  @Test
  void stalledReplaysAndDownloadsHoldUpNothingElse() throws Exception {
    RecordingReads reads = context.getBean(RecordingReads.class);
    await("no recording is read", () -> TestReads.active(reads) == 0);
    String terminal = launch(bob, "casual", "{}");
    awaitRecording(terminal, "COMPLETE");
    String recording = recordingOf(terminal);
    String expected = read(alice, recording, "/content").get(5, TimeUnit.SECONDS).body();
    byte[] stored = Files.readAllBytes(fileOf(terminal));
    // The salt and the first chunk, which starts with its length
    int first = 32 + 4 + ByteBuffer.wrap(stored).getInt(32);
    assertTrue(first < stored.length);
    await("no recording is read", () -> TestReads.active(reads) == 0);

    List<String> copies = stalledCopies(recording, TestReads.MAX);
    List<SeekableByteChannel> pipes = new ArrayList<>();
    try {
      List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
      for (String copy : copies) {
        responses.add(read(alice, copy, responses.size() % 2 == 0 ? "/content" : "/download"));
      }
      await("all wait for their files to open", () -> TestReads.opening(reads) == TestReads.MAX);
      everythingElseWorks(recording);
      // These clients go before the file is open, and two more while they're being sent it
      responses.get(0).cancel(true);
      responses.get(1).cancel(true);

      for (String copy : copies) {
        // Opened for both, so this doesn't wait for the reader
        var pipe = Files.newByteChannel(fileOf(copy), StandardOpenOption.READ, StandardOpenOption.WRITE);
        pipes.add(pipe);
        pipe.write(ByteBuffer.wrap(stored, 0, first));
      }
      await("all are open", () -> TestReads.opening(reads) == 0);
      // Also for the clients that have gone, whose place is only free once the disk has answered
      assertEquals(TestReads.MAX, TestReads.active(reads));
      everythingElseWorks(recording);
      responses.get(2).cancel(true);
      responses.get(3).cancel(true);

      for (SeekableByteChannel pipe : pipes) {
        pipe.write(ByteBuffer.wrap(stored, first, stored.length - first));
      }
      for (int i = 4; i < responses.size(); i++) {
        HttpResponse<String> response = responses.get(i).get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(expected, response.body());
        assertEquals(i % 2 == 1, response.headers().firstValue("Content-Disposition").isPresent());
      }
      await("every place is free again", () -> TestReads.active(reads) == 0);
      assertEquals(expected, read(alice, recording, "/content").get(5, TimeUnit.SECONDS).body());
      // The first, one for each time others were refused, and the last
      String views = "SELECT id FROM audit_events WHERE terminal_id = ? AND event_type = 'VIEW_RECORDING'";
      await("all are audited", () -> strings(views, terminal).size() == 4);
    } finally {
      for (String copy : copies) {
        // Wakes whoever still waits, if this failed
        try (var pipe = Files.newByteChannel(fileOf(copy), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
          pipe.write(ByteBuffer.wrap(stored));
        }
        Files.delete(fileOf(copy));
        strings("DELETE FROM recordings WHERE id = ?", copy);
      }
      for (SeekableByteChannel pipe : pipes) {
        pipe.close();
      }
    }
  }

  /** Between creating the recording and cleaning up: once writing to it fails, and once starting the tool does. */
  @ParameterizedTest
  @CsvSource({"leaky, 1, recordings can't be saved", "missing, never, could not be started"})
  void keepsTheRowOfARecordingItCantDelete(String tool, String failing, String message) throws Exception {
    TerminaliaProperties.Recordings config = context.getBean(TerminaliaProperties.class).recordings();
    Path recordings = config.directory();
    Path away = recordings.resolveSibling("recordings-away");
    UnaryOperator<RecordingFile> goes =
        file -> {
          try {
            Files.move(recordings, away);
            Files.createDirectory(recordings);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
          return failing(failing).apply(file);
        };
    withManager(
        config.key(), goes, 4,
        (manager, user, store) -> {
          String id;
          try {
            var launch = manager.launch(user, tool, Map.of(), 80, 24);
            var error = assertThrows(ExecutionException.class, () -> launch.get(10, TimeUnit.SECONDS));
            assertTrue(String.valueOf(error.getMessage()).contains(message), error.getMessage());
            String terminal = latest(tool);
            awaitRecording(terminal, "FAILED");
            id = recordingOf(terminal);
            assertTrue(Files.exists(away.resolve(id + ".cast.enc")));
            assertEquals(Set.of(), filesIn(recordings));
          } finally {
            Files.delete(recordings);
            Files.move(away, recordings);
          }
          strings("UPDATE recordings SET expires_at = '2000-01-01' WHERE id = ?", id);
          manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
          assertFalse(Files.exists(recordings.resolve(id + ".cast.enc")));
          assertEquals(List.of(), strings(FINISHED, id));
        });
  }

  @Test
  void recordingsDontExpireWhileTheirDiskIsAway() throws Exception {
    Path directory = context.getBean(TerminaliaProperties.class).recordings().directory();
    Path away = directory.resolveSibling("recordings-away");
    withRecordings(
        "never",
        (manager, user, store) -> {
          String id = manager.launch(user, "leaky", Map.of(), 80, 24).get(10, TimeUnit.SECONDS).recordingId();
          await("it's recorded", () -> strings(FINISHED, id).size() == 1);
          strings("UPDATE recordings SET expires_at = '2000-01-01' WHERE id = ?", id);
          Path file = directory.resolve(id + ".cast.enc");

          // As if it had been unmounted: an empty directory is left
          Files.move(directory, away);
          try {
            Files.createDirectory(directory);
            manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
            assertEquals(1, strings(FINISHED, id).size());
            Files.delete(directory);
          } finally {
            Files.move(away, directory);
          }
          assertTrue(Files.exists(file));

          manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
          assertFalse(Files.exists(file));
          assertEquals(List.of(), strings(FINISHED, id));
        });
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
            c.identity(), c.database(), c.terminals(), c.local(), c.ssh(), c.podman(), c.secrets(), expiring, c.admin());
    String userId = get(bob, "/me").get("id").asString();
    var user = new TerminalManager.User(userId, false, new Audit.Actor(userId, null, null));
    var worker = (ThreadPoolExecutor) Executors.newFixedThreadPool(1, r -> {
      Thread thread = new Thread(r, "only-worker");
      thread.setDaemon(true);
      return thread;
    });
    try (Database database = new Database(c.database(), worker)) {
      var store = new TerminalStore(database);
      var recordings = new Recordings(expiring);
      try (var manager =
          new TerminalManager(
              config, new ToolStore(database), new UserStore(database, null), store, new Audit(database), recordings, worker,
              worker)) {
        manager.start();
        var launches = List.of(manager.launch(user, "leaky", Map.of(), 80, 24), manager.launch(user, "leaky", Map.of(), 80, 24));
        for (var launch : launches) {
          String recording = launch.get(10, TimeUnit.SECONDS).recordingId();
          await("it's recorded", () -> strings(FINISHED, recording).size() == 1);
        }
        manager.deleteExpiredRecordings().get(10, TimeUnit.SECONDS);
        for (var launch : launches) {
          String recording = launch.join().recordingId();
          assertEquals(List.of(), strings(FINISHED, recording));
          assertThrows(IOException.class, () -> recordings.read(recording, 100));
        }
      }
    } finally {
      worker.shutdown();
    }
  }

  /** Of the manager that a {@link ManagerTest} runs with. */
  private static ThreadPoolExecutor launchers;

  private interface ManagerTest {
    void run(TerminalManager manager, TerminalManager.User user, TerminalStore store) throws Exception;
  }

  /** Runs {@code test} with a manager whose recordings fail as {@link FailingFile} says; "never" for none. */
  private static void withRecordings(String failing, ManagerTest test) throws Exception {
    withRecordings(context.getBean(TerminaliaProperties.class).recordings().key(), failing, test);
  }

  private static void withRecordings(@Nullable String key, String failing, ManagerTest test) throws Exception {
    withManager(key, failing(failing), 4, test);
  }

  private static void withLaunchThreads(int threads, ManagerTest test) throws Exception {
    withManager(context.getBean(TerminaliaProperties.class).recordings().key(), failing("never"), threads, test);
  }

  private static UnaryOperator<RecordingFile> failing(String failing) {
    return file -> failing.equals("never") ? file : new FailingFile(file, failing);
  }

  private static void withManager(
      @Nullable String key, UnaryOperator<RecordingFile> wrapper, int launchThreads, ManagerTest test)
      throws Exception {
    withManager(context.getBean(TerminaliaProperties.class).database(), key, wrapper, launchThreads, test);
  }

  private static TerminaliaProperties.Database through(DatabaseProxy proxy, int poolSize) {
    var db = context.getBean(TerminaliaProperties.class).database();
    return new TerminaliaProperties.Database(
        List.of("127.0.0.1:" + proxy.port()), db.name(), db.user(), db.password(), poolSize, false, false,
        Duration.ofSeconds(2));
  }

  /** Runs {@code test} with a manager that reaches the database through {@code proxy}. */
  private static void withProxy(DatabaseProxy proxy, ManagerTest test) throws Exception {
    TerminaliaProperties config = context.getBean(TerminaliaProperties.class);
    var db = config.database();
    withManager(
        through(proxy, db.poolSize()),
        config.recordings().key(), failing("never"), 4, test);
  }

  private static void withManager(
      TerminaliaProperties.Database db, @Nullable String key, UnaryOperator<RecordingFile> wrapper, int launchThreads,
      ManagerTest test)
      throws Exception {
    TerminaliaProperties config = context.getBean(TerminaliaProperties.class);
    var files = new TerminaliaProperties.Recordings(config.recordings().directory(), key, config.recordings().retention());
    String userId = get(bob, "/me").get("id").asString();
    ExecutorService workers = Executors.newFixedThreadPool(4);
    launchers = (ThreadPoolExecutor) Executors.newFixedThreadPool(launchThreads);
    try (Database database = new Database(db, workers)) {
      var store = new TerminalStore(database);
      var recordings = new Recordings(files, wrapper);
      try (var manager =
          new TerminalManager(
              config, new ToolStore(database), new UserStore(database, null), store, new Audit(database), recordings, workers,
              launchers)) {
        manager.start();
        test.run(manager, new TerminalManager.User(userId, false, new Audit.Actor(userId, null, null)), store);
      }
    } finally {
      launchers.shutdown();
      workers.shutdown();
    }
  }

  private static List<String> strings(String sql, Object... values) {
    return context.getBean(Database.class)
        .read(c -> c.preparedQuery(sql).execute(Tuple.from(values)))
        .thenApply(
            rows -> {
              List<String> found = new ArrayList<>();
              rows.forEach(row -> found.add(String.valueOf(row.getValue(0))));
              return found;
            })
        .join();
  }

  /** The recording's row, also if it has expired. */
  private static final String FINISHED = "SELECT id FROM recordings WHERE id = ? AND size_bytes IS NOT NULL";

  private static String recordingOf(String terminal) {
    return strings("SELECT id FROM recordings WHERE terminal_id = ?", terminal).get(0);
  }

  private static void awaitRecording(String terminal, String state) throws Exception {
    await(
        "its recording is " + state,
        () -> strings("SELECT state FROM recordings WHERE terminal_id = ?", terminal).equals(List.of(state)));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        // tool   | fails | state     | reason           | exit | recording  | problem       | audit
        "leaky    | never | EXITED     |                  | 0 | COMPLETE   |               | exit code 0",
        "leaky    | sync1 | TERMINATED | RECORDING_FAILED |   | INCOMPLETE | WRITE_FAILED  | RECORDING_FAILED, exit code 0, recording incomplete",
        "stubborn | 2     | TERMINATED | RECORDING_FAILED |   | INCOMPLETE | WRITE_FAILED  | RECORDING_FAILED, recording incomplete",
        "casual   | sync2 | EXITED     |                  | 0 | INCOMPLETE | WRITE_FAILED  | exit code 0, recording incomplete",
        "casual   | 1     | EXITED     |                  | 0 | FAILED     | NOT_STARTED   | exit code 0",
      })
  void neverShowsAFailedRecordingAsComplete(
      String tool, String failing, String state, @Nullable String reason, @Nullable Integer exitCode, String recording,
      @Nullable String problem, String audited) throws Exception {
    withRecordings(
        failing,
        (manager, user, store) -> {
          String id = manager.launch(user, tool, Map.of(), 80, 24).get(10, TimeUnit.SECONDS).id();
          await("it ended", () -> strings("SELECT 1 FROM terminals WHERE id = ? AND ended_at IS NOT NULL", id).size() == 1);
          awaitRecording(id, recording);

          JsonNode terminal = get(bob, "/terminals/" + id);
          assertEquals(state, terminal.get("state").asString());
          assertEquals(reason, terminal.has("terminationReason") ? terminal.get("terminationReason").asString() : null);
          assertEquals(exitCode, terminal.has("exitCode") ? terminal.get("exitCode").asInt() : null);
          assertEquals(!recording.equals("FAILED"), terminal.has("recordingId"));
          assertEquals(
              List.of(audited), strings("SELECT details FROM audit_events WHERE terminal_id = ? AND event_type = 'END'", id));

          String path = "/recordings/" + recordingOf(id);
          JsonNode shown = get(bob, path);
          assertEquals(recording, shown.get("state").asString());
          assertEquals(problem, shown.has("problem") ? shown.get("problem").asString() : null);
          HttpResponse<String> content = send(bob, "GET", "/api/v1" + path + "/content", null, false);
          assertEquals(recording.equals("FAILED") ? 409 : 200, content.statusCode(), content.body());
          assertEquals(recording.equals("COMPLETE"), content.body().strip().endsWith("\"o\",\"\"]"), content.body());
        });
  }

  @Test
  void doesNotStartAToolThatMustBeRecordedButCannotBe() throws Exception {
    withRecordings(
        "1",
        (manager, user, store) -> {
          var launch = manager.launch(user, "leaky", Map.of(), 80, 24);
          var error = assertThrows(ExecutionException.class, () -> launch.get(10, TimeUnit.SECONDS));
          assertTrue(String.valueOf(error.getMessage()).contains("recordings can't be saved"), error.getMessage());
        });
  }

  @Test
  void othersCannotSeeARecordingsState() throws Exception {
    String id = launch(alice, "casual", "{}");
    awaitRecording(id, "COMPLETE");
    assertEquals(404, send(bob, "GET", "/api/v1/recordings/" + recordingOf(id), null, false).statusCode());
  }

  /** Three recordings a crash left unfinished: with everything, cut short, and with nothing usable. */
  private static List<String> unfinishedRecordings() throws Exception {
    List<String> terminals = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      String id = launch(bob, "casual", "{}");
      awaitRecording(id, "COMPLETE");
      terminals.add(id);
      strings("UPDATE recordings SET state = 'RECORDING', size_bytes = NULL, duration_millis = NULL WHERE terminal_id = ?", id);
    }
    Path cut = fileOf(terminals.get(1));
    byte[] stored = Files.readAllBytes(cut);
    Files.write(cut, java.util.Arrays.copyOf(stored, stored.length - 5));
    Files.write(fileOf(terminals.get(2)), new byte[10]);
    return terminals;
  }

  private static Path fileOf(String terminal) {
    return directory.resolve("recordings").resolve(recordingOf(terminal) + ".cast.enc");
  }

  /** The id of the user's terminal of {@code tool} that hasn't ended. */
  private static String unfinished(String tool) throws Exception {
    String sql = "SELECT id FROM terminals WHERE tool_id = ? AND ended_at IS NULL";
    await(tool + " is there", () -> strings(sql, tool).size() == 1);
    return strings(sql, tool).get(0);
  }

  private static void assertCancelled(CompletableFuture<?> launch, String id, String reason, String audited)
      throws Exception {
    var error = assertThrows(ExecutionException.class, () -> launch.get(5, TimeUnit.SECONDS));
    assertTrue(String.valueOf(error.getMessage()).contains("ended while it was starting"), error.getMessage());
    await("it's over", () -> strings("SELECT 1 FROM terminals WHERE id = ? AND ended_at IS NOT NULL", id).size() == 1);
    assertEquals(List.of("TERMINATED"), strings("SELECT state FROM terminals WHERE id = ?", id));
    assertEquals(List.of(reason), strings("SELECT termination_reason FROM terminals WHERE id = ?", id));
    assertEquals(
        List.of(audited), strings("SELECT details FROM audit_events WHERE terminal_id = ? AND event_type = 'END'", id));
  }

  /** Without the recovery of other tests' recordings, whose tasks are those of a CompletableFuture. */
  private static List<Runnable> queuedLaunches() {
    return launchers.getQueue().stream()
        .filter(task -> task.getClass().getName().startsWith(TerminalManager.class.getName()))
        .toList();
  }

  @Test
  void cancelsQueuedAndBlockedLaunches() throws Exception {
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          var blocked = manager.launch(user, "silent", Map.of(), 80, 24);
          String blockedId = unfinished("silent");
          // More often than the limit of 3 allows at once
          for (int i = 0; i < 4; i++) {
            var queued = manager.launch(user, "marker", Map.of(), 80, 24);
            String id = unfinished("marker");
            await("it's queued", () -> queuedLaunches().size() == 1);
            manager.terminate(user, id).get(5, TimeUnit.SECONDS);
            assertCancelled(queued, id, "USER_REQUEST", "USER_REQUEST, before it started");
            await("its recording is gone", () -> strings("SELECT 1 FROM recordings WHERE terminal_id = ?", id).isEmpty());
          }
          assertFalse(blocked.isDone());
          // They'd keep their commands and secrets in memory until a thread gets to them
          assertEquals(List.of(), queuedLaunches());
          manager.terminate(user, blockedId).get(5, TimeUnit.SECONDS);
          assertCancelled(blocked, blockedId, "USER_REQUEST", "USER_REQUEST, before it started");

          // The only thread is free again, and has skipped the cancelled ones
          String later = manager.launch(user, "casual", Map.of(), 80, 24).get(10, TimeUnit.SECONDS).id();
          awaitRecording(later, "COMPLETE");
          assertFalse(Files.exists(marker));
          manager.launch(user, "marker", Map.of(), 80, 24).get(10, TimeUnit.SECONDS);
          await("the tool runs if it isn't cancelled", () -> Files.exists(marker));
          Files.delete(marker);
        });
  }

  @Test
  void anAdministratorCancelsAStartOverHttp() throws Exception {
    var launch =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return post(bob, "silent", "{}");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    String id = unfinished("silent");
    assertEquals("STARTING", state(id));
    assertTrue(get(bob, "/terminals?state=STARTING").toString().contains(id));
    Thread.sleep(300);
    terminate(alice, id);
    HttpResponse<String> response = launch.get(5, TimeUnit.SECONDS);
    assertEquals(409, response.statusCode(), response.body());
    assertEquals("cancelled", Json.MAPPER.readTree(response.body()).get("code").asString());
    await("it's over", () -> state(id).equals("TERMINATED"));
    assertEquals("ADMIN_REQUEST", get(bob, "/terminals/" + id).get("terminationReason").asString());
    // Again changes nothing
    terminate(alice, id);
    assertEquals("ADMIN_REQUEST", get(bob, "/terminals/" + id).get("terminationReason").asString());
  }

  /** Repeated, as the order in which they're cancelled differs: a queued one must not start once a thread is free. */
  @RepeatedTest(4)
  void shuttingDownCancelsQueuedAndBlockedLaunches() throws Exception {
    List<CompletableFuture<?>> launches = new ArrayList<>();
    List<String> ids = new ArrayList<>();
    long[] closing = new long[1];
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          for (String tool : List.of("silent", "marker")) {
            launches.add(manager.launch(user, tool, Map.of(), 80, 24));
            ids.add(unfinished(tool));
          }
          Thread.sleep(300);
          closing[0] = System.nanoTime();
        });
    assertTrue(System.nanoTime() - closing[0] < TimeUnit.SECONDS.toNanos(5));
    for (int i = 0; i < 2; i++) {
      assertCancelled(launches.get(i), ids.get(i), "GATEWAY_RESTART", "GATEWAY_RESTART, before it started");
    }
    assertFalse(Files.exists(marker));
  }

  @Test
  void disablingAUserCancelsTheirLaunches() throws Exception {
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          var blocked = manager.launch(user, "silent", Map.of(), 80, 24);
          String blockedId = unfinished("silent");
          var queued = manager.launch(user, "marker", Map.of(), 80, 24);
          String queuedId = unfinished("marker");
          strings("UPDATE users SET enabled = 0 WHERE id = ?", user.id());
          try {
            await("they're over", () -> blocked.isDone() && queued.isDone());
          } finally {
            strings("UPDATE users SET enabled = 1 WHERE id = ?", user.id());
          }
          assertCancelled(blocked, blockedId, "USER_DISABLED", "USER_DISABLED, before it started");
          assertCancelled(queued, queuedId, "USER_DISABLED", "USER_DISABLED, before it started");
          assertFalse(Files.exists(marker));
        });
  }

  /**
   * The tool ignores being asked to end, and the gateway only waits for 1 second. One that starts late in that second
   * hasn't had that long itself, and another only starts after it.
   */
  @ParameterizedTest
  @ValueSource(ints = {700, 1400})
  void shuttingDownKillsAToolThatStartsMeanwhile(int startsAfterMillis) throws Exception {
    List<ProcessHandle> started = new java.util.concurrent.CopyOnWriteArrayList<>();
    CountDownLatch closing = new CountDownLatch(1);
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          Set<ProcessHandle> before = ProcessHandle.current().children().collect(Collectors.toSet());
          TestBackends.onceStarted(
              manager,
              () -> {
                ProcessHandle.current().children().filter(p -> !before.contains(p)).forEach(started::add);
                try {
                  closing.await();
                  Thread.sleep(startsAfterMillis);
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              });
          var launch = manager.launch(user, "stubborn", Map.of(), 80, 24);
          await("it runs", () -> !started.isEmpty());
          assertFalse(launch.isDone());
          closing.countDown();
        });
    try {
      assertEquals(List.of(), started.stream().filter(ProcessHandle::isAlive).toList());
    } finally {
      started.forEach(ProcessHandle::destroyForcibly);
    }
  }

  private static long sleeping() {
    return ProcessHandle.allProcesses()
        .filter(p -> p.info().commandLine().orElse("").endsWith(SLEEP) && !p.info().command().orElse("").endsWith("sh"))
        .count();
  }

  @Test
  void endsWhatAToolLeavesRunning() throws Exception {
    String id = launch(bob, "leaver", "{}");
    await("they run", () -> sleeping() == 2);
    await("it's over", () -> state(id).equals("EXITED"));
    assertEquals(0, sleeping());
    await("it's saved", () -> !savedEnd(id).isEmpty());
    assertEquals(List.of("EXITED 4", "exit code 4"), savedEnd(id));
    awaitRecording(id, "COMPLETE");
  }

  /** Too late to stop the start: the tool runs already, and even ignores being asked to end. */
  @Test
  void endsAToolThatStartsWhileItIsCancelled() throws Exception {
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          TestBackends.onceStarted(
              manager,
              () -> {
                try {
                  manager.terminate(user, unfinished("stubborn")).get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
          var launch = manager.launch(user, "stubborn", Map.of(), 80, 24);
          String id = unfinished("stubborn");
          assertCancelled(launch, id, "USER_REQUEST", "USER_REQUEST");
        });
  }

  private static DatabaseProxy proxy() throws IOException {
    String host = env("HOST", "");
    int colon = host.lastIndexOf(':');
    return new DatabaseProxy(
        colon < 0 ? host : host.substring(0, colon), colon < 0 ? 3306 : Integer.parseInt(host.substring(colon + 1)));
  }

  /** What the database has: state, reason, exit code, and the details of the end's audit entries. */
  private static List<String> savedEnd(String id) {
    List<String> saved =
        new ArrayList<>(
            strings(
                "SELECT CONCAT_WS(' ', state, termination_reason, exit_code) FROM terminals WHERE id = ?"
                    + " AND ended_at IS NOT NULL",
                id));
    saved.addAll(
        strings("SELECT details FROM audit_events WHERE terminal_id = ? AND event_type = 'END'", id));
    return saved;
  }

  private static String latest(String tool) {
    return strings("SELECT id FROM terminals WHERE tool_id = ? ORDER BY created_at DESC LIMIT 1", tool).get(0);
  }

  private static List<String> load(Database database, String yaml) {
    return load(database, yaml, null);
  }

  private static List<String> load(Database database, String yaml, @Nullable String admin) {
    var out = new java.io.ByteArrayOutputStream();
    var print = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    int code = ImportCommand.load(database, ImportFile.parse(yaml), admin, print, print);
    return List.of(String.valueOf(code), out.toString(StandardCharsets.UTF_8));
  }

  private static Database database(String name) {
    TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
    return new Database(
        new TerminaliaProperties.Database(
            db.hosts(), name, db.user(), db.password(), 1, false, true, db.responseTimeout()),
        Runnable::run);
  }

  private static String refused(Database database, boolean create) {
    var error = assertThrows(CompletionException.class, () -> database.prepare(create).join());
    return String.valueOf(error.getCause().getMessage());
  }

  private static List<String> rows(Database database, String sql) {
    List<String> found = new ArrayList<>();
    database.read(c -> c.query(sql).execute()).join().forEach(row -> found.add(String.valueOf(row.getValue(0))));
    return found;
  }

  /** Skips the test if the account may not create databases whose names start with terminalia_. */
  private static void createDatabase(String name) {
    boolean allowed;
    try {
      strings("CREATE DATABASE " + name);
      allowed = true;
    } catch (CompletionException e) {
      allowed = false;
    }
    assumeTrue(allowed, "The account may not create databases");
  }

  /**
   * The definitions of one import with the rules of another would offer something neither has. B moves Bob's grant from
   * cat to secret, renames both, and renames the parameter its variant of script narrows: listed, or looked up, it's
   * cat named Echo or secret named Vault B, never both or neither, and never the other way round.
   */
  @Test
  void neverMixesToolsAndRightsOfTwoImports() throws Exception {
    String other =
        tools
            .replace("limits: { word: [one] }", "limits: { term: [two] }")
            .replace("echo \\\"got $line {word}\\\"", "echo \\\"got $line {term}\\\"")
            .replace("params: { word: { type: enum, values: [one, two] } }", "params: { term: { type: enum, values: [one, two] } }")
            .replace("/bin/cat" + STAFF, "/bin/cat }")
            .replace("rules: { admin: allow }", "rules: { admin: allow, staff: allow }")
            .replace("- { id: cat, name: Echo,", "- { id: cat, name: Echo B,")
            .replace("- { id: secret, zone: hidden,", "- { id: secret, name: Vault B, zone: hidden,");
    assertEquals(3, other.split("\\bterm\\b", -1).length - 1);
    for (String changed : List.of("Echo B", "Vault B")) {
      assertTrue(other.contains(changed) && !tools.contains(changed), changed);
    }
    // Staff's grant moves from cat to secret; admin's grant of secret is in both
    assertTrue(tools.contains("/bin/cat" + STAFF) && !tools.contains("admin: allow, staff: allow"), tools);
    assertTrue(!other.contains("/bin/cat" + STAFF) && other.contains("admin: allow, staff: allow"), other);
    String user = get(bob, "/me").get("id").asString();
    var store = new ToolStore(context.getBean(Database.class));
    var imports = CompletableFuture.runAsync(() -> {
      for (int i = 0; i < 30; i++) {
        importTools(i % 2 == 0 ? other : tools);
      }
    });
    Set<String> seen = new java.util.TreeSet<>();
    int count = store.permitted(user).join().size();
    try {
      do {
        var all = store.permitted(user).join();
        assertEquals(count, all.size());
        // Listed: exactly one of the two, as its own import has it
        List<String> listed =
            all.stream()
                .filter(each -> List.of("cat", "secret").contains(each.tool().id()))
                .map(each -> each.tool().id() + " " + each.tool().name())
                .toList();
        assertTrue(listed.equals(List.of("cat Echo")) || listed.equals(List.of("secret Vault B")), listed.toString());
        seen.add(listed.get(0));
        // Looked up, each on its own: also never one with the other's definition
        var cat = store.permitted(user, "cat").join();
        var secret = store.permitted(user, "secret").join();
        cat.ifPresent(access -> assertEquals("Echo", access.tool().name()));
        secret.ifPresent(access -> assertEquals("Vault B", access.tool().name()));
        // A variant's limits are in its definition, which is read with the rules in one statement
        var script = all.stream().filter(each -> each.tool().id().equals(SCRIPT)).findFirst();
        for (var found : List.of(script, store.permitted(user, SCRIPT).join())) {
          var access = found.orElseThrow();
          String limited = access.tool().params().get(0).name() + " " + CommandResolver.limits(access.tool());
          assertTrue(limited.matches("word \\{word=.*one.*|term \\{term=.*two.*"), limited);
        }
      } while (!imports.isDone());
      imports.join();
      assertEquals(Set.of("cat Echo", "secret Vault B"), seen);
    } finally {
      imports.handle((done, error) -> null).join();
      importTools(tools);
    }
  }

  /**
   * Two first imports at once, with the same tool in different zones. READ COMMITTED has no locks on rows that don't
   * exist yet.
   */
  @Test
  void importsOneFileAtATime() throws Exception {
    String name = "terminalia_import_" + ProcessHandle.current().pid();
    String yaml =
        """
        format: 3
        zones: { %1$s: { name: Zone %1$s } }
        tools:
          - { id: shared, zone: %1$s, runAs: me, executable: /bin/true }
        """;
    createDatabase(name);
    try (Database a = database(name);
        Database b = database(name);
        Database other = database(name)) {
      a.prepare(true).join();
      for (Database each : List.of(a, b)) {
        // Stays so, as it has only one connection
        rows(each, "SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED");
        // Its name depends on the server and its version
        String level = "SHOW VARIABLES WHERE variable_name IN ('transaction_isolation', 'tx_isolation')";
        assertEquals(
            "READ-COMMITTED",
            each.read(c -> c.query(level).execute()).join().iterator().next().getString(1));
      }
      // Holds up both after they have read what's there, unless one waits for the other before that
      Promise<Void> release = Promise.promise();
      CountDownLatch holding = new CountDownLatch(1);
      var held =
          other.transaction(
              c ->
                  c.query("INSERT INTO roles (id, manage_terminals, admin) VALUES ('held', 0, 0)").execute()
                      .compose(
                          x -> {
                            holding.countDown();
                            return release.future();
                          }));
      assertTrue(holding.await(10, TimeUnit.SECONDS));
      var imports =
          Map.of(
              "a", new ToolStore(a).replaceAll(ImportFile.parse(yaml.formatted("a"))),
              "b", new ToolStore(b).replaceAll(ImportFile.parse(yaml.formatted("b"))));
      Thread.sleep(2000);
      assertTrue(imports.values().stream().noneMatch(CompletableFuture::isDone));
      release.complete();
      held.join();

      List<String> imported = new ArrayList<>();
      imports.forEach(
          (zone, done) -> {
            Throwable error = done.handle((summary, e) -> e).join();
            if (error == null) {
              imported.add(zone);
            } else {
              assertTrue(String.valueOf(error).contains("tool shared belongs to zone"), String.valueOf(error));
            }
          });
      assertEquals(1, imported.size(), imported.toString());
      assertEquals(
          List.of("zone:" + imported.get(0)), rows(other, "SELECT parent_id FROM scopes WHERE id = 'tool:shared'"));
      assertEquals(
          List.of("zone:" + imported.get(0), "zone:general"),
          rows(other, "SELECT id FROM scopes WHERE kind = 'ZONE' ORDER BY id"));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  @Test
  void createsTablesOnlyInAnEmptyDatabase() {
    String name = "terminalia_empty_" + ProcessHandle.current().pid();
    createDatabase(name);
    String tables = "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY 1";
    try (Database database = database(name);
        Database other = database(name)) {
      assertTrue(refused(database, false).contains("is empty"));
      assertEquals(List.of(), rows(database, tables));

      // Someone else's, or from before there were versions
      rows(database, "CREATE TABLE users (id INT PRIMARY KEY)");
      assertTrue(refused(database, true).contains("has tables, but not"));
      assertEquals(List.of("users"), rows(database, tables));
      rows(database, "DROP TABLE users");

      // It stopped before the end, or is still going on
      rows(database, "CREATE TABLE schema_version (version INT NOT NULL PRIMARY KEY)");
      assertTrue(refused(database, true).contains("isn't set up completely"));
      assertEquals(List.of("schema_version"), rows(database, tables));
      rows(database, "DROP TABLE schema_version");

      // Two at once: at least one succeeds, and there's one complete set of tables
      var both = List.of(database.prepare(true), other.prepare(true));
      long succeeded = both.stream().filter(p -> p.handle((ignored, error) -> error == null).join()).count();
      assertTrue(succeeded >= 1);
      database.prepare(true).join();
      other.prepare(false).join();
      assertEquals(rows(context.getBean(Database.class), tables), rows(database, tables));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** Another gateway like this one, as a process of its own that has to end by itself. Returns its exit code. */
  private static int runGateway(Path output) throws Exception {
    // Not as arguments, which every user of this machine could read
    Path config = directory.resolve("refused.properties");
    Files.write(config, Arrays.stream(settings).map(s -> s.substring("--".length())).toList());
    Process gateway =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), TerminaliaApplication.class.getName(),
                "--spring.config.additional-location=file:" + config)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      assertTrue(gateway.waitFor(40, TimeUnit.SECONDS), "It's still running");
      return gateway.exitValue();
    } finally {
      gateway.destroyForcibly();
    }
  }

  /** Neither a gateway nor an import touches it. */
  @Test
  void refusesTablesOfAnotherVersion() throws Exception {
    String id = launch(alice, "cat", "{}");
    Database database = context.getBean(Database.class);
    String claimed = "SELECT instance FROM gateway_leases";
    List<String> claim = strings(claimed);
    strings("UPDATE schema_version SET version = version + 1000");
    try {
      String why = "has version " + used("SELECT version FROM schema_version") + " of the tables";
      for (boolean create : new boolean[] {false, true}) {
        assertTrue(refused(database, create).contains(why));
      }
      Path output = directory.resolve("refused.log");
      assertEquals(1, runGateway(output));
      String said = Files.readString(output);
      assertTrue(said.contains(why), said);
      assertEquals(claim, strings(claimed));
    } finally {
      strings("UPDATE schema_version SET version = version - 1000");
    }
    database.prepare(false).join();
    // By this gateway, as nobody has opened it: the other one would have said that it was restarted
    String reason = "SELECT termination_reason FROM terminals WHERE id = ? AND ended_at IS NOT NULL";
    await("it ends", () -> !strings(reason, id).isEmpty());
    assertNotEquals(List.of("GATEWAY_RESTART"), strings(reason, id));
  }

  /** Not only what an import would write differently: also what queries don't agree on, or what says nothing. */
  @Test
  void anImportRepairsWhatOnlyLooksTheSame() throws Exception {
    Map<String, String> damage = new java.util.LinkedHashMap<>();
    damage.put("SELECT recording_optional FROM scopes WHERE id = 'zone:general'",
        "UPDATE scopes SET recording_optional = 2 WHERE id = 'zone:general'");
    damage.put("SELECT retired FROM scopes WHERE id = 'tool:cat'", "UPDATE scopes SET retired = 2 WHERE id = 'tool:cat'");
    damage.put("SELECT enabled FROM users WHERE cert_identity = 'bob@example.com'",
        "UPDATE users SET enabled = 2 WHERE cert_identity = 'bob@example.com'");
    damage.put("SELECT manage_terminals FROM roles WHERE id = 'admin'",
        "UPDATE roles SET manage_terminals = 2 WHERE id = 'admin'");
    damage.put("SELECT admin FROM roles WHERE id = 'admin'", "UPDATE roles SET admin = 2 WHERE id = 'admin'");
    damage.put("SELECT reviewer FROM roles WHERE id = 'admin'", "UPDATE roles SET reviewer = 2 WHERE id = 'admin'");
    try {
      importTools(tools);
      for (Map.Entry<String, String> each : damage.entrySet()) {
        List<String> before = strings(each.getKey());
        strings(each.getValue());
        assertNotEquals(before, strings(each.getKey()), each.getValue());
        assertNotEquals("Already current", importTools(tools), each.getValue());
        assertEquals(before, strings(each.getKey()), each.getValue());
        assertEquals("Already current", importTools(tools), each.getValue());
      }
      // A reviewer flag that was taken away: the import gives it back, and says so
      String reviewing = tools.replace("  staff: {}\n", "  staff: { reviewer: true }\n");
      assertNotEquals(tools, reviewing);
      String summary = importTools(reviewing);
      assertTrue(summary.contains("Roles whose users now see everyone's recordings: staff"), summary);
      strings("UPDATE roles SET reviewer = 0 WHERE id = 'staff'");
      summary = importTools(reviewing);
      assertTrue(summary.contains("Roles whose users now see everyone's recordings: staff"), summary);
    } finally {
      importTools(tools);
    }
  }

  private static Configuration.State state(Database database) {
    return database.transaction(Configuration::lock).join();
  }

  private static ImportFile named(String name) {
    return ImportFile.parse("format: 3\nusers: [{ certIdentity: sam@example.com, displayName: " + name + " }]");
  }

  private static void assertChangedSince(Configuration.Revision expected, Throwable error) {
    String why = String.valueOf(error);
    assertTrue(why.contains("the configuration has changed since revision " + expected), why);
  }

  @Test
  void onlyOneOfTwoWritersOfARevisionWins() throws Exception {
    String name = "terminalia_race_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database a = database(name);
        Database b = database(name)) {
      race(a, b);
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** Neither sees the other's lock: one of them only fails when it commits, and is then retried. */
  @Test
  void onlyOneOfTwoWritersOnTwoGaleraNodesWins() throws Exception {
    String second = System.getenv("TERMINALIA_MYSQL_HOST_2");
    assumeTrue(second != null, "Needs TERMINALIA_MYSQL_HOST_2, another node of the same Galera cluster");
    String name = "terminalia_galera_" + ProcessHandle.current().pid();
    createDatabase(name);
    TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
    try (Database a = node(db.hosts(), name);
        Database b = node(List.of(second), name)) {
      race(a, b);
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  private static Database node(List<String> hosts, String name) {
    TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
    return new Database(
        new TerminaliaProperties.Database(
            hosts, name, db.user(), db.password(), 1, true, true, db.responseTimeout()),
        Runnable::run);
  }

  private static void race(Database a, Database b) {
    a.prepare(true).join();
    b.prepare(false).join();
    Configuration.Revision current = state(a).revision();
    assertEquals(0, current.number());
    for (int round = 1; round <= 10; round++) {
      Configuration.Revision expected = current;
      var writers =
          List.of(
              new ToolStore(a).replaceAll(named("A" + round), expected),
              new ToolStore(b).replaceAll(named("B" + round), expected));
      List<String> won = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        String writer = (i == 0 ? "A" : "B") + round;
        try {
          current = writers.get(i).join().revision();
          won.add(writer);
        } catch (CompletionException e) {
          assertChangedSince(expected, e.getCause());
        }
      }
      assertEquals(1, won.size(), won.toString());
      assertEquals(round, current.number());
      for (Database each : List.of(a, b)) {
        assertEquals(current, state(each).revision());
        assertEquals(won, rows(each, "SELECT display_name FROM users"));
      }
      // Whoever won may try again, as after a lost connection
      ToolStore.Imported again = new ToolStore(b).replaceAll(named(won.get(0)), expected).join();
      assertNull(again.summary());
      assertEquals(current, again.revision());
    }
    assertEquals(List.of("10"), rows(b, "SELECT COUNT(*) FROM configuration_revisions"));
  }

  /** A retry checks again, against what it was first given. And an import doesn't forget that there was an edit. */
  @Test
  void aRetriedWriterIsStillTooLate() throws Exception {
    String name = "terminalia_retry_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database a = database(name);
        Database b = database(name)) {
      a.prepare(true).join();
      Configuration.Revision first = new ToolStore(a).replaceAll(named("Sam")).join().revision();
      assertFalse(state(a).adminEdited());
      // Its first attempt gives up before the other is done
      rows(b, "SET SESSION innodb_lock_wait_timeout = 1");
      Promise<Void> release = Promise.promise();
      CountDownLatch holding = new CountDownLatch(1);
      var edit =
          a.transaction(
              c ->
                  Configuration.lock(c)
                      .compose(
                          locked -> {
                            holding.countDown();
                            return release.future().map(locked);
                          })
                      .compose(
                          locked ->
                              Configuration.commit(
                                  c, locked, Configuration.Source.ADMIN, null,
                                  List.of(new Configuration.Change(new Configuration.Item("ROLE", "x"), "{}")))));
      assertTrue(holding.await(10, TimeUnit.SECONDS));
      var late = new ToolStore(b).replaceAll(named("Samuel"), first);
      Thread.sleep(1500);
      assertFalse(late.isDone());
      release.complete();
      Configuration.Revision edited = edit.join();
      assertChangedSince(first, assertThrows(CompletionException.class, late::join).getCause());
      assertEquals(new Configuration.State(edited, true), state(a));
      assertEquals(List.of("Sam"), rows(a, "SELECT display_name FROM users"));

      Configuration.Revision last = new ToolStore(b).replaceAll(named("Samuel"), edited).join().revision();
      assertEquals(edited.number() + 1, last.number());
      assertEquals(new Configuration.State(last, true), state(a));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  // Saving in the browser, through AdminWriter, as the Admin API does

  private static final String ALICE = "alice@example.com";

  private static String peopleYaml(String bob) {
    return "format: 3\nusers: [{ certIdentity: alice@example.com, displayName: Alice },"
        + " { certIdentity: bob@example.com, displayName: " + bob + " }]";
  }

  /** As the import would read it with the settings of the test: Alice is the admin they name. */
  private static ImportFile people(String bob) {
    return ImportFile.parse(peopleYaml(bob)).withAdmin(ALICE);
  }

  private static String idIn(Database database, String identity) {
    return rows(database, "SELECT id FROM users WHERE cert_identity = '" + identity + "'").get(0);
  }

  private static AdminWriter.Caller caller(Database database, String identity) {
    String id = idIn(database, identity);
    return new AdminWriter.Caller(id, new Audit.Actor(id, null, "127.0.0.1"));
  }

  private static CompletableFuture<AdminWriter.Saved> rename(
      Database database, Configuration.Revision at, String identity, String name) {
    return new AdminWriter(database, ALICE)
        .save(
            caller(database, ALICE), at, PersonEdit.change(idIn(database, identity), name, null, null),
            AdminWriter.Confirmed.NOTHING);
  }

  private static Throwable refusal(CompletableFuture<?> future) {
    return assertThrows(CompletionException.class, future::join).getCause();
  }

  private static void assertNeedsRevision(Database database, String bob) {
    Throwable refused = refusal(new ToolStore(database).replaceAll(people(bob)));
    assertTrue(String.valueOf(refused).contains("the file has no revision"), String.valueOf(refused));
  }

  private static String bobsName(Database database) {
    return rows(database, "SELECT display_name FROM users WHERE cert_identity = 'bob@example.com'").get(0);
  }

  /**
   * Files without a revision are taken until something is saved in the browser, and then never again: not after a
   * versioned import, nor after a restart. What's saved stays. A save against a revision an import has replaced is
   * refused.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aSaveInTheBrowserEndsUnversionedImports(boolean exported) throws Exception {
    String name = "terminalia_writers_" + ProcessHandle.current().pid() + "_" + exported;
    createDatabase(name);
    try {
      try (Database database = database(name)) {
        database.prepare(true).join();
        Configuration.Revision first = new ToolStore(database).replaceAll(people("Bob")).join().revision();
        new ToolStore(database).replaceAll(people("Bobby")).join();
        // The import committed first: the browser saw the first revision
        List<String> before = written(database);
        var stale = assertInstanceOf(AdminWriter.Conflict.class, refusal(rename(database, first, "bob@example.com", "Rob")));
        assertEquals(state(database).revision(), stale.current());
        assertEquals(before, written(database));

        // Saving what's there already is nothing
        Configuration.Revision at = state(database).revision();
        AdminWriter.Saved unchanged = rename(database, at, "bob@example.com", "Bobby").join();
        assertFalse(unchanged.changed());
        assertEquals(at, unchanged.revision());
        assertEquals(before, written(database));
        assertEquals("0", previewed(database, peopleYaml("Robert"), ALICE, false).get(0));

        AdminWriter.Saved saved = rename(database, at, "bob@example.com", "Rob").join();
        assertTrue(saved.changed());
        assertEquals(idIn(database, "bob@example.com"), saved.subject());
        assertEquals(new Configuration.State(saved.revision(), true), state(database));
        assertEquals(at.number() + 1, saved.revision().number());
        // What was previewed isn't taken now
        assertNeedsRevision(database, "Robert");
        assertEquals("Rob", bobsName(database));
        String alice = idIn(database, ALICE);
        assertEquals(
            List.of("ADMIN " + alice),
            rows(database, "SELECT CONCAT(source, ' ', user_id) FROM configuration_revisions WHERE revision = " + saved.revision().number()));
        assertEquals(
            List.of("USER " + saved.subject()),
            rows(database, "SELECT CONCAT(kind, ' ', item_id) FROM configuration_changes WHERE revision = " + saved.revision().number()));
        assertSameJson(
            List.of("{\"displayName\":{\"before\":\"Bobby\",\"after\":\"Rob\"}}"),
            rows(database, "SELECT details FROM configuration_changes WHERE revision = " + saved.revision().number()));
        assertEquals(
            List.of(alice + " 127.0.0.1 Changed user bob@example.com in the browser: displayName. Revision " + saved.revision().number()),
            rows(database, "SELECT CONCAT(user_id, ' ', source_address, ' ', details) FROM audit_events WHERE event_type = 'CONFIGURE' AND outcome = 'ALLOWED'"));

        // After a versioned import, too: an export, or a file of its own with the revision
        String current =
            exported
                ? Export.of(database).join()
                : "revision: " + state(database).revision() + "\n" + peopleYaml("Rob");
        assertEquals("0", load(database, current.replace("displayName: Alice", "displayName: Alicia"), ALICE).get(0));
        assertEquals(List.of("Alicia"), rows(database, "SELECT display_name FROM users WHERE cert_identity = '" + ALICE + "'"));
        assertTrue(state(database).adminEdited());
        AdminWriter.Saved again = rename(database, state(database).revision(), "bob@example.com", "Robin").join();
        assertNeedsRevision(database, "Robert");
        assertEquals("Robin", bobsName(database));
        assertEquals(new Configuration.State(again.revision(), true), state(database));
      }
      // And after a restart
      try (Database database = database(name)) {
        database.prepare(false).join();
        assertTrue(state(database).adminEdited());
        assertNeedsRevision(database, "Robert");
        assertEquals("Robin", bobsName(database));
      }
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** Each time with the first save in the browser: only one of the two can be first. */
  @Test
  void aSaveInTheBrowserRacesAnUnversionedImport() throws Exception {
    String name = "terminalia_first_save_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database a = database(name);
        Database b = database(name)) {
      raceTheFirstSave(a, b);
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  @Test
  void aSaveInTheBrowserRacesAnUnversionedImportOnTwoGaleraNodes() throws Exception {
    String second = System.getenv("TERMINALIA_MYSQL_HOST_2");
    assumeTrue(second != null, "Needs TERMINALIA_MYSQL_HOST_2, another node of the same Galera cluster");
    String name = "terminalia_galera_save_" + ProcessHandle.current().pid();
    createDatabase(name);
    TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
    try (Database a = node(db.hosts(), name);
        Database b = node(List.of(second), name)) {
      raceTheFirstSave(a, b);
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  private static void raceTheFirstSave(Database a, Database b) throws Exception {
    a.prepare(true).join();
    b.prepare(false).join();
    new ToolStore(a).replaceAll(people("Bob")).join();
    AdminWriter.Caller alice = caller(a, ALICE);
    String bob = idIn(a, "bob@example.com");
    Map<String, Integer> won = new TreeMap<>();
    ExecutorService starters = Executors.newFixedThreadPool(2);
    try {
      for (int round = 1; round <= 10; round++) {
        // Only so that there's a first save again
        rows(a, "UPDATE configuration SET admin_edited = 0");
        Configuration.Revision at = state(a).revision();
        CountDownLatch go = new CountDownLatch(1);
        String browser = "Browser" + round;
        ImportFile file = people("Import" + round);
        CompletableFuture<AdminWriter.Saved> save =
            CompletableFuture.supplyAsync(() -> awaited(go), starters)
                .thenCompose(
                    x ->
                        new AdminWriter(a, ALICE)
                            .save(alice, at, PersonEdit.change(bob, browser, null, null), AdminWriter.Confirmed.NOTHING));
        CompletableFuture<ToolStore.Imported> imported =
            CompletableFuture.supplyAsync(() -> awaited(go), starters)
                .thenCompose(x -> new ToolStore(b).replaceAll(file));
        go.countDown();
        boolean saved = !save.handle((x, e) -> e != null).join();
        boolean wasImported = !imported.handle((x, e) -> e != null).join();
        assertTrue(saved != wasImported, "round " + round + ": saved " + saved + ", imported " + wasImported);
        if (saved) {
          assertNeedsRevisionAfter(imported);
          assertEquals("Browser" + round, bobsName(b));
        } else {
          assertInstanceOf(AdminWriter.Conflict.class, refusal(save));
          assertEquals("Import" + round, bobsName(b));
        }
        for (Database each : List.of(a, b)) {
          assertEquals(new Configuration.State(state(a).revision(), saved), state(each));
          assertEquals(at.number() + 1, state(each).revision().number());
        }
        won.merge(saved ? "browser" : "import", 1, Integer::sum);
      }
    } finally {
      starters.shutdownNow();
    }
    System.out.println("The first save against an unversioned import: " + won);
  }

  private static boolean awaited(CountDownLatch go) {
    try {
      return go.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void assertNeedsRevisionAfter(CompletableFuture<?> imported) {
    Throwable refused = refusal(imported);
    assertTrue(String.valueOf(refused).contains("the file has no revision"), String.valueOf(refused));
  }

  /**
   * The admin the settings name keeps Terminalia administered only with a user of exactly that identity. Their stored
   * flag stays as it is when they're changed otherwise. Whoever is no longer an admin can't save.
   */
  @Test
  void onlyTheExactRecoveryIdentityKeepsAnAdmin() throws Exception {
    String name = "terminalia_recovery_" + ProcessHandle.current().pid();
    createDatabase(name);
    String roles = "format: 3\nroles: { admins: { admin: true } }\n";
    String users = "users:\n  - { certIdentity: alice@example.com, displayName: Alice, roles: [admins] }\n";
    try (Database database = database(name)) {
      database.prepare(true).join();
      new ToolStore(database).replaceAll(ImportFile.parse(roles + users)).join();
      AdminWriter writer = new AdminWriter(database, "root@example.com");
      String alice = idIn(database, ALICE);
      PersonEdit demoted = PersonEdit.change(alice, null, null, List.of());
      // Without their user
      var nobody =
          assertInstanceOf(
              AdminWriter.Invalid.class,
              refusal(writer.save(caller(database, ALICE), state(database).revision(), demoted, AdminWriter.Confirmed.NOTHING)));
      assertTrue(nobody.getMessage().contains("nobody could administer"), nobody.getMessage());
      // With one of another identity, as the database might find the same
      new ToolStore(database).replaceAll(ImportFile.parse(roles + users + "  - { certIdentity: Root@example.com }\n")).join();
      assertInstanceOf(
          AdminWriter.Invalid.class,
          refusal(writer.save(caller(database, ALICE), state(database).revision(), demoted, AdminWriter.Confirmed.NOTHING)));
      // With theirs, disabled as it is
      new ToolStore(database)
          .replaceAll(ImportFile.parse(roles + users + "  - { certIdentity: root@example.com, enabled: false }\n"))
          .join();
      String root = idIn(database, "root@example.com");
      writer.save(
              caller(database, ALICE), state(database).revision(), PersonEdit.change(root, "Recovery", null, List.of("admins")),
              new AdminWriter.Confirmed(true, false, 0))
          .join();
      assertEquals(List.of("Recovery 0"), rows(database, "SELECT CONCAT(display_name, ' ', enabled) FROM users WHERE id = '" + root + "'"));
      writer.save(caller(database, ALICE), state(database).revision(), demoted, AdminWriter.Confirmed.NOTHING).join();
      // Checked again with each save, from the configuration as it is
      List<String> before = written(database);
      assertInstanceOf(
          AdminWriter.Denied.class,
          refusal(
              writer.save(
                  caller(database, ALICE), state(database).revision(), PersonEdit.change(alice, "Al", null, null),
                  AdminWriter.Confirmed.NOTHING)));
      assertEquals(before, written(database));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** The configuration, its history and the audit entry are written together, or nothing is. */
  @Test
  void aSaveThatCantBeAuditedIsntSaved() throws Exception {
    String name = "terminalia_unaudited_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database database = database(name)) {
      database.prepare(true).join();
      new ToolStore(database).replaceAll(people("Bob")).join();
      List<String> before = written(database);
      Configuration.Revision at = state(database).revision();
      rows(database, "RENAME TABLE audit_events TO audit_events_gone");
      Throwable failed;
      try {
        failed = refusal(rename(database, at, "bob@example.com", "Rob"));
      } finally {
        rows(database, "RENAME TABLE audit_events_gone TO audit_events");
      }
      assertTrue(String.valueOf(failed).contains("audit_events"), String.valueOf(failed));
      assertEquals(before, written(database));
      assertFalse(state(database).adminEdited());
      // So a file without a revision is still taken
      assertEquals("0", load(database, peopleYaml("Robert"), ALICE).get(0));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  // The Admin API's changes, through the gateway

  /**
   * Undoes what a test saved in the browser. It isn't undone otherwise: a file without a revision is refused from then
   * on, as the tests' imports are.
   */
  private static void forgetBrowserEdits() {
    strings("UPDATE configuration SET admin_edited = 0");
    importTools(tools);
  }

  private static HttpResponse<String> admin(HttpClient client, String method, String path, String body) throws Exception {
    return send(client, method, "/api/v1/admin/people" + path, body, true);
  }

  private static JsonNode body(HttpResponse<String> response, int status) throws Exception {
    assertEquals(status, response.statusCode(), response.body());
    return Json.MAPPER.readTree(response.body());
  }

  private static String revisionNow() throws Exception {
    return get(alice, "/admin/people").get("revision").asString();
  }

  /** The configuration, without the audit log, which a refusal writes to. */
  private static List<String> configuration(Database database) {
    List<String> written = written(database);
    written.remove(3);
    return written;
  }

  private static String deniedSaves(Database database) {
    return rows(database, "SELECT COUNT(*) FROM audit_events WHERE event_type = 'CONFIGURE' AND outcome = 'DENIED'").get(0);
  }

  @Test
  void adminsChangePeopleInTheBrowser() throws Exception {
    Database database = context.getBean(Database.class);
    String dave = "dave-" + ProcessHandle.current().pid() + "-" + System.nanoTime() + "@example.com";
    String roles =
        tools.replaceFirst(
            "(?m)^roles:\n",
            "roles:\n  admins: { admin: true }\n  auditors: { reviewer: true }\n");
    try {
      importTools(roles);
      String bobId = userId("bob@example.com");
      String at = revisionNow();
      String rename = "{\"revision\":\"" + at + "\",\"displayName\":\"Robert\"}";
      String add = "{\"revision\":\"" + at + "\",\"certIdentity\":\"" + dave + "\",\"roles\":[\"staff\"]}";

      // Not by Bob, who learns nothing, not even whether the revision is current. His saves are logged
      List<String> before = configuration(database);
      int denied = Integer.parseInt(deniedSaves(database));
      for (HttpResponse<String> refused :
          List.of(
              admin(bob, "PUT", "/" + bobId, rename), admin(bob, "POST", "", add),
              admin(bob, "POST", "/preview", add), admin(bob, "POST", "/" + bobId + "/preview", rename),
              admin(bob, "PUT", "/" + bobId, rename.replace(at, "1-00000000-0000-0000-0000-000000000000")))) {
        assertEquals(403, refused.statusCode(), refused.body());
        assertFalse(refused.body().contains("evision"), refused.body());
      }
      await("Bob's saves are logged", () -> deniedSaves(database).equals(String.valueOf(denied + 3)));
      assertEquals(before, configuration(database));
      // Nor without the CSRF token
      assertEquals(403, send(alice, "PUT", "/api/v1/admin/people/" + bobId, rename, false).statusCode());

      JsonNode preview = body(admin(alice, "POST", "/preview", add), 200);
      assertTrue(preview.get("changed").asBoolean());
      assertEquals(at, preview.get("revision").asString());
      assertEquals(0, preview.get("impact").get("needs").size(), preview.toString());
      assertEquals(before, configuration(database));
      JsonNode added = body(admin(alice, "POST", "", add), 200);
      assertTrue(added.get("changed").asBoolean());
      String daveId = added.get("id").asString();
      assertEquals(userId(dave), daveId);
      String revision = added.get("revision").asString();
      assertEquals(revision, revisionNow());
      JsonNode last = get(alice, "/admin/people/" + daveId).get("lastChange");
      assertEquals(revision, last.get("revision").asString());
      assertEquals("ADMIN", last.get("source").asString());
      assertEquals("Alice", last.get("by").asString());
      assertTrue(strings(ADMIN_EDITED).get(0).endsWith("1"));

      // Someone has that identity now: added by another admin at the same time, this is what the other sees
      JsonNode taken = body(admin(alice, "POST", "", add.replace(at, revision)), 409);
      assertEquals("identity_taken", taken.get("code").asString());
      assertEquals(revision, taken.get("currentRevision").asString());
      // The browser saw the old revision
      before = configuration(database);
      JsonNode stale = body(admin(alice, "PUT", "/" + bobId, rename), 409);
      assertEquals("revision_conflict", stale.get("code").asString());
      assertEquals(revision, stale.get("currentRevision").asString());
      assertEquals(before, configuration(database));
      assertEquals(
          "invalid_change",
          body(admin(alice, "PUT", "/" + bobId, "{\"revision\":\"" + revision + "\",\"displayName\":\" \"}"), 400)
              .get("code").asString());
      body(admin(alice, "PUT", "/" + bobId, "{\"revision\":\"" + revision + "\",\"certIdentity\":\"x@example.com\"}"), 400);
      assertEquals(
          "invalid_change",
          body(admin(alice, "POST", "/" + bobId + "/preview", "{\"revision\":\"" + revision + "\",\"roles\":[null]}"), 400)
              .get("code").asString());
      body(admin(alice, "PUT", "/" + bobId, "{\"revision\":\"13\"}"), 400);
      assertEquals(404, admin(alice, "PUT", "/nobody", "{\"revision\":\"" + revision + "\",\"displayName\":\"X\"}").statusCode());
      assertEquals(before, configuration(database));

      // Becoming an admin has to be confirmed
      String admins = "{\"revision\":\"" + revision + "\",\"roles\":[\"staff\",\"admins\"]";
      // As an admin he sees others' recordings of what he launches: if earlier tests left any, that's confirmed too
      JsonNode needed = body(admin(alice, "PUT", "/" + bobId, admins + "}"), 409);
      assertEquals("confirmation_needed", needed.get("code").asString());
      JsonNode promoting = needed.get("preview").get("impact");
      int earlier = promoting.get("exposure").asInt();
      assertEquals(earlier > 0 ? "[\"ADMIN\",\"RECORDINGS\"]" : "[\"ADMIN\"]", promoting.get("needs").toString());
      assertEquals(earlier > 0 ? "[\"bob@example.com\"]" : "[]", promoting.get("exposedPeople").toString());
      assertEquals("[\"bob@example.com\"]", promoting.get("newAdmins").toString());
      assertEquals(before, configuration(database));
      revision = body(admin(alice, "PUT", "/" + bobId, admins + ",\"confirmed\":{\"admin\":true,\"recordings\":"
          + earlier + "}}"), 200).get("revision").asString();
      assertTrue(get(bob, "/me").get("admin").asBoolean());

      // Bob takes his own away: he's warned, not asked
      String own = "{\"revision\":\"" + revision + "\",\"roles\":[\"staff\"]}";
      JsonNode warned = body(admin(bob, "POST", "/" + bobId + "/preview", own), 200).get("impact");
      assertTrue(warned.get("ownAdminLost").asBoolean(), warned.toString());
      assertEquals("[]", warned.get("needs").toString());
      revision = body(admin(bob, "PUT", "/" + bobId, own), 200).get("revision").asString();
      assertEquals(403, status(bob, "/admin/people"));
      // Saving it again changes nothing
      JsonNode unchanged =
          body(admin(alice, "PUT", "/" + bobId, "{\"revision\":\"" + revision + "\",\"roles\":[\"staff\"]}"), 200);
      assertFalse(unchanged.get("changed").asBoolean());
      assertEquals(revision, unchanged.get("revision").asString());

      // Others' recordings, confirmed by how many: if there are more by the time it's saved, it's asked again
      String hers = launch(alice, "casual", "{}");
      awaitRecording(hers, "COMPLETE");
      String auditor = "{\"revision\":\"" + revision + "\",\"roles\":[\"staff\",\"auditors\"]";
      JsonNode exposed = body(admin(alice, "POST", "/" + bobId + "/preview", auditor + "}"), 200).get("impact");
      int count = exposed.get("exposure").asInt();
      assertTrue(count >= 1, exposed.toString());
      assertEquals("[\"RECORDINGS\"]", exposed.get("needs").toString());
      JsonNode more =
          body(admin(alice, "PUT", "/" + bobId, auditor + ",\"confirmed\":{\"recordings\":" + (count - 1) + "}}"), 409);
      assertEquals(count, more.get("preview").get("impact").get("exposure").asInt());
      body(admin(alice, "PUT", "/" + bobId, auditor + ",\"confirmed\":{\"recordings\":" + count + "}}"), 200);
      assertEquals(List.of("auditors", "staff"),
          strings("SELECT role_id FROM user_roles WHERE user_id = ? ORDER BY role_id", bobId));
    } finally {
      forgetBrowserEdits();
    }
  }

  private static final String ADMIN_EDITED = "SELECT CONCAT(revision, '-', admin_edited) FROM configuration";

  private static HttpResponse<String> roles(HttpClient client, String method, String path, String body) throws Exception {
    return send(client, method, "/api/v1/admin/roles" + path, body, true);
  }

  private static final String ALLOWED_SAVE =
      "SELECT COUNT(*) FROM audit_events WHERE event_type = 'CONFIGURE' AND outcome = 'ALLOWED' AND details = ?";

  private static boolean managesTerminals(String userId) throws Exception {
    return get(alice, "/admin/people/" + userId).get("person").get("manageTerminals").asBoolean();
  }

  @Test
  void adminsChangeRolesInTheBrowser() throws Exception {
    Database database = context.getBean(Database.class);
    try {
      importTools(tools);
      String bobId = userId("bob@example.com");
      String at = revisionNow();
      String add = "{\"revision\":\"" + at + "\",\"id\":\"auditors\",\"description\":\"Reads casts\"}";
      String change = "{\"revision\":\"" + at + "\",\"description\":\"Others\"}";
      String remove = "{\"revision\":\"" + at + "\"}";

      // Not by Bob, who learns nothing, not even whether the role or the revision is there. His saves are logged
      List<String> before = configuration(database);
      int denied = Integer.parseInt(deniedSaves(database));
      assertEquals(403, status(bob, "/admin/roles"));
      for (HttpResponse<String> refused :
          List.of(
              roles(bob, "POST", "", add), roles(bob, "PUT", "/staff", change), roles(bob, "POST", "/staff/deletion", remove),
              roles(bob, "POST", "/preview", add), roles(bob, "POST", "/staff/preview", change),
              roles(bob, "POST", "/nobody/deletion/preview", remove),
              // Also a change that would be refused as invalid: whether it is, he isn't told
              roles(bob, "PUT", "/staff", change.replace("{", "{\"id\":\"other\",")),
              roles(bob, "POST", "/staff/preview", change.replace("{", "{\"id\":\"other\",")))) {
        assertEquals(403, refused.statusCode(), refused.body());
        assertFalse(refused.body().contains("evision"), refused.body());
      }
      await("Bob's saves are logged", () -> deniedSaves(database).equals(String.valueOf(denied + 4)));
      assertEquals(before, configuration(database));
      assertEquals(403, send(alice, "POST", "/api/v1/admin/roles", add, false).statusCode());

      // Every role, with who has it and what it allows
      JsonNode listed = get(alice, "/admin/roles");
      assertEquals(at, listed.get("revision").asString());
      JsonNode adminRole = null;
      for (JsonNode role : listed.get("items")) {
        if (role.get("id").asString().equals("admin")) {
          adminRole = role;
        }
      }
      assertTrue(adminRole != null && adminRole.get("manageTerminals").asBoolean(), listed.toString());
      assertEquals("alice@example.com", adminRole.get("members").get(0).get("certIdentity").asString());
      // Despite its name, not an admin role: Alice is the admin the settings name. A reviewer, with its launch rule for
      // secret
      assertFalse(adminRole.get("admin").asBoolean(), adminRole.toString());
      assertTrue(adminRole.get("reviewer").asBoolean(), adminRole.toString());
      assertEquals("REVIEWER", adminRole.get("kind").asString(), adminRole.toString());
      JsonNode secret = null;
      for (JsonNode setting : adminRole.get("settings")) {
        secret = setting.get("scope").get("id").asString().equals("secret") ? setting : secret;
      }
      assertTrue(secret != null && secret.get("launch").asString().equals("ALLOW"), adminRole.toString());
      assertEquals("TOOL", secret.get("scope").get("kind").asString());
      assertFalse(adminRole.get("settings").toString().contains("thers"), adminRole.toString());

      JsonNode preview = body(roles(alice, "POST", "/preview", add), 200);
      assertTrue(preview.get("changed").asBoolean());
      assertEquals("[]", preview.get("impact").get("needs").toString());
      assertEquals(before, configuration(database));
      JsonNode added = body(roles(alice, "POST", "", add), 200);
      assertEquals("auditors", added.get("id").asString());
      String revision = added.get("revision").asString();
      assertEquals(revision, revisionNow());
      assertEquals(List.of("auditors Reads casts 0 0"),
          strings("SELECT CONCAT(id, ' ', description, ' ', manage_terminals, ' ', admin) FROM roles WHERE id = 'auditors'"));
      long number = Long.parseLong(revision.substring(0, revision.indexOf('-')));
      assertEquals(List.of("ROLE auditors"),
          strings("SELECT CONCAT(kind, ' ', item_id) FROM configuration_changes WHERE revision = ?", number));
      assertEquals(List.of("1"), strings(ALLOWED_SAVE, "Added role auditors in the browser. Revision " + number));

      // Another admin added it at the same time; the browser saw the old revision
      before = configuration(database);
      JsonNode taken = body(roles(alice, "POST", "", add.replace(at, revision)), 409);
      assertEquals("role_taken", taken.get("code").asString());
      assertEquals(revision, taken.get("currentRevision").asString());
      assertEquals("revision_conflict", body(roles(alice, "PUT", "/auditors", change), 409).get("code").asString());
      assertEquals("revision_conflict", body(roles(alice, "POST", "/auditors/deletion", remove), 409).get("code").asString());
      String now = "{\"revision\":\"" + revision + "\"";
      assertEquals("invalid_change", body(roles(alice, "POST", "", now + ",\"id\":\"Auditors!\"}"), 400).get("code").asString());
      body(roles(alice, "PUT", "/auditors", now + ",\"id\":\"other\"}"), 400);
      body(roles(alice, "PUT", "/auditors", now + ",\"description\":\"" + "x".repeat(256) + "\"}"), 400);
      assertEquals(404, roles(alice, "PUT", "/nobody", now + ",\"description\":\"X\"}").statusCode());
      assertEquals(404, roles(alice, "POST", "/nobody/deletion/preview", now + "}").statusCode());
      assertEquals(404, roles(alice, "POST", "/nobody/deletion", now + ",\"confirmed\":{\"removal\":true}}").statusCode());
      assertEquals(before, configuration(database));

      // What's so already is saved as nothing
      JsonNode unchanged = body(roles(alice, "PUT", "/auditors", now + ",\"description\":\"Reads casts\",\"admin\":false}"), 200);
      assertFalse(unchanged.get("changed").asBoolean());
      assertEquals(revision, unchanged.get("revision").asString());
      assertEquals(before, configuration(database));

      // Without staff, Bob could launch none of what it allows: a People save shows that before it's made
      JsonNode leaving = body(admin(alice, "POST", "/" + bobId + "/preview", now + ",\"roles\":[]}"), 200).get("impact");
      JsonNode bobs = leaving.get("launches").get(0);
      assertEquals("bob@example.com", bobs.get("certIdentity").asString());
      List<String> lost = new ArrayList<>();
      bobs.get("changes").forEach(c -> {
        assertFalse(c.get("allowed").asBoolean(), c.toString());
        lost.add(c.get("tool").get("id").asString());
      });
      assertTrue(lost.contains("cat") && lost.contains(SCRIPT) && !lost.contains("script"), lost.toString());
      assertEquals(before, configuration(database));

      // Bob joins it. Managing all terminals is shown, also for him, and not asked about
      revision = body(admin(alice, "PUT", "/" + bobId, now + ",\"roles\":[\"staff\",\"auditors\"]}"), 200).get("revision").asString();
      now = "{\"revision\":\"" + revision + "\"";
      JsonNode manage = body(roles(alice, "POST", "/auditors/preview", now + ",\"manageTerminals\":true}"), 200).get("impact");
      assertEquals("[\"bob@example.com\"]", manage.get("gainedManage").toString());
      assertEquals("[]", manage.get("needs").toString());
      assertEquals("alice@example.com", manage.get("you").asString());
      revision = body(roles(alice, "PUT", "/auditors", now + ",\"manageTerminals\":true}"), 200).get("revision").asString();
      assertTrue(managesTerminals(bobId));
      now = "{\"revision\":\"" + revision + "\"";

      // Making it an admin role has to be confirmed. As an admin, Bob sees others' recordings of what he launches: if
      // there are any, that's confirmed too, and he's named
      JsonNode needed = body(roles(alice, "PUT", "/auditors", now + ",\"admin\":true}"), 409);
      assertEquals("confirmation_needed", needed.get("code").asString());
      JsonNode promoting = needed.get("preview").get("impact");
      assertEquals("[\"bob@example.com\"]", promoting.get("newAdmins").toString());
      int exposed = promoting.get("exposure").asInt();
      assertEquals(exposed > 0 ? "[\"ADMIN\",\"RECORDINGS\"]" : "[\"ADMIN\"]", promoting.get("needs").toString());
      assertEquals(exposed > 0 ? "[\"bob@example.com\"]" : "[]", promoting.get("exposedPeople").toString());
      revision = body(roles(alice, "PUT", "/auditors", now + ",\"admin\":true,\"confirmed\":{\"admin\":true,\"recordings\":"
          + exposed + "}}"), 200).get("revision").asString();
      assertEquals(200, status(bob, "/admin/roles"));
      now = "{\"revision\":\"" + revision + "\"";

      // Removing it: what goes, and what Bob loses, which has to be confirmed by the server too
      JsonNode removal = body(roles(alice, "POST", "/auditors/deletion/preview", now + "}"), 200).get("impact");
      assertEquals("[\"REMOVAL\"]", removal.get("needs").toString());
      assertEquals("[\"bob@example.com\"]", removal.get("lostAdmins").toString());
      assertEquals("[\"bob@example.com\"]", removal.get("lostManage").toString());
      JsonNode loss = removal.get("removal").get("losses").get(0);
      assertEquals("bob@example.com", loss.get("member").get("certIdentity").asString());
      assertEquals("[\"staff\"]", loss.get("otherRoles").toString());
      assertTrue(loss.get("admin").asBoolean() && loss.get("manageTerminals").asBoolean(), loss.toString());
      before = configuration(database);
      for (String unconfirmed : List.of(now + "}", now + ",\"confirmed\":{\"admin\":true,\"disable\":true}}")) {
        JsonNode refused = body(roles(alice, "POST", "/auditors/deletion", unconfirmed), 409);
        assertEquals("confirmation_needed", refused.get("code").asString());
        assertEquals("[\"REMOVAL\"]", refused.get("preview").get("impact").get("needs").toString());
      }
      assertEquals(before, configuration(database));
      // Bob, still an admin, may remove it, and so his own admin rights
      revision = body(roles(bob, "POST", "/auditors/deletion", now + ",\"confirmed\":{\"removal\":true}}"), 200).get("revision").asString();
      assertEquals(403, status(bob, "/admin/roles"));
      assertFalse(managesTerminals(bobId));
      assertEquals(List.of(), strings("SELECT id FROM roles WHERE id = 'auditors'"));
      assertEquals(List.of("staff"), strings("SELECT role_id FROM user_roles WHERE user_id = ?", bobId));
      number = Long.parseLong(revision.substring(0, revision.indexOf('-')));
      assertEquals(List.of("ROLE auditors", "USER " + bobId),
          strings("SELECT CONCAT(kind, ' ', item_id) FROM configuration_changes WHERE revision = ? ORDER BY kind", number));
      assertEquals(
          List.of("1"),
          strings(ALLOWED_SAVE, "Removed role auditors in the browser: 1 membership, 0 settings. Revision " + number));
    } finally {
      forgetBrowserEdits();
    }
  }

  /** A role with members, and settings also for a retired tool, which go with it. */
  private static final String RETAINED =
      """
      format: 3
      roles:
        admins: { admin: true }
        support: { reviewer: true }
      users:
        - { certIdentity: alice@example.com, displayName: Alice, roles: [admins] }
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
      zones:
        b: { name: Production, launch: { roles: { rules: { support: allow } } } }
      tools:
        - { id: old, name: Old, zone: b, runAs: ops, executable: /bin/true, retired: true, launch: { roles: { rules: { support: deny } } } }
      """;

  private static List<String> roleRows(Database database) {
    List<String> found = new ArrayList<>();
    for (String sql :
        List.of(
            "SELECT GROUP_CONCAT(CONCAT(id, ':', COALESCE(description, ''), ':', manage_terminals, ':', admin, ':', reviewer)"
                + " ORDER BY id) FROM roles",
            "SELECT GROUP_CONCAT(CONCAT(role_id, ':', scope_id, ':', decision) ORDER BY role_id, scope_id) FROM launch_role_rules",
            "SELECT GROUP_CONCAT(CONCAT(user_id, ':', role_id) ORDER BY user_id, role_id) FROM user_roles")) {
      found.addAll(rows(database, sql));
    }
    return found;
  }

  private static CompletableFuture<AdminWriter.Saved> removeSupport(Database database, Configuration.Revision at) {
    return new AdminWriter(database, null)
        .save(caller(database, ALICE), at, new RoleRemoval("support"), new AdminWriter.Confirmed(false, false, 0, true));
  }

  /** The role, its memberships, its settings, the history and the audit entry go together, or nothing does. */
  @Test
  void aRoleRemovalThatCantBeAuditedRemovesNothing() throws Exception {
    String name = "terminalia_role_unaudited_" + ProcessHandle.current().pid();
    createDatabase(name);
    try (Database database = database(name)) {
      database.prepare(true).join();
      new ToolStore(database).replaceAll(ImportFile.parse(RETAINED)).join();
      List<String> before = written(database);
      List<String> rolesBefore = roleRows(database);
      assertTrue(rolesBefore.get(0).contains("support::0:0:1"), rolesBefore.toString());
      assertTrue(rolesBefore.get(1).contains("support:tool:old:DENY") && rolesBefore.get(1).contains("support:zone:b:ALLOW"),
          rolesBefore.toString());
      Configuration.Revision at = state(database).revision();
      rows(database, "RENAME TABLE audit_events TO audit_events_gone");
      Throwable failed;
      try {
        failed = refusal(removeSupport(database, at));
      } finally {
        rows(database, "RENAME TABLE audit_events_gone TO audit_events");
      }
      assertTrue(String.valueOf(failed).contains("audit_events"), String.valueOf(failed));
      assertEquals(before, written(database));
      assertEquals(rolesBefore, roleRows(database));
      assertFalse(state(database).adminEdited());
      // Once it can be audited
      removeSupport(database, at).join();
      assertEquals(List.of("admins::0:1:0", "null", idIn(database, ALICE) + ":admins"), roleRows(database));
    } finally {
      strings("DROP DATABASE " + name);
    }
  }

  /** As README has them: what the gateway needs, and what saving in the Admin pages needs on top of that. */
  private static void grantAsReadme(String database, String account, boolean admin) {
    grantAsReadme(database, account, admin, admin);
  }

  /** What saving a scope's launch rules needs, beyond what saving people and roles does. */
  private static void grantForRules(String database, String account) {
    strings("GRANT INSERT ON " + database + ".launch_role_rules TO '" + account + "'@'%'");
    strings("GRANT INSERT, DELETE ON " + database + ".launch_user_rules TO '" + account + "'@'%'");
    strings("GRANT UPDATE (launch_all, roles_replace, users_replace) ON " + database + ".scopes TO '" + account + "'@'%'");
  }

  /** @param rules whether to grant {@link #grantForRules} as well */
  private static void grantAsReadme(String database, String account, boolean admin, boolean rules) {
    if (rules) {
      grantForRules(database, account);
    }
    strings("GRANT SELECT ON " + database + ".* TO '" + account + "'@'%'");
    for (String table : List.of("gateway_leases", "terminals", "recordings")) {
      strings("GRANT INSERT, UPDATE, DELETE ON " + database + "." + table + " TO '" + account + "'@'%'");
    }
    for (String table : List.of("recording_storage", "audit_events")) {
      strings("GRANT INSERT ON " + database + "." + table + " TO '" + account + "'@'%'");
    }
    if (admin) {
      for (String table : List.of("users", "user_roles", "roles")) {
        strings("GRANT INSERT, UPDATE, DELETE ON " + database + "." + table + " TO '" + account + "'@'%'");
      }
      // Removing a role takes its launch rules along
      strings("GRANT DELETE ON " + database + ".launch_role_rules TO '" + account + "'@'%'");
      strings("GRANT UPDATE ON " + database + ".configuration TO '" + account + "'@'%'");
      for (String table : List.of("configuration_revisions", "configuration_changes")) {
        strings("GRANT INSERT ON " + database + "." + table + " TO '" + account + "'@'%'");
      }
    }
  }

  /** Every save in the Admin pages, with only the privileges README names for them. */
  @Test
  void theAdminPagesSaveWithThePrivilegesReadmeNames() throws Exception {
    String suffix = String.valueOf(ProcessHandle.current().pid());
    String name = "terminalia_grants_" + suffix;
    String account = "terminalia_rw_" + suffix;
    String password = "rw-" + UUID.randomUUID();
    createDatabase(name);
    boolean accountCreated = false;
    try {
      try (Database owner = database(name)) {
        owner.prepare(true).join();
        new ToolStore(owner).replaceAll(ImportFile.parse(RETAINED)).join();
      }
      try {
        strings("CREATE USER '" + account + "'@'%' IDENTIFIED BY '" + password + "'");
        accountCreated = true;
      } catch (CompletionException e) {
        assumeTrue(false, "The account may not create others: " + e.getCause());
      }
      grantAsReadme(name, account, true);
      TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
      try (Database database =
          new Database(
              new TerminaliaProperties.Database(db.hosts(), name, account, password, 1, false, false, db.responseTimeout()),
              Runnable::run)) {
        database.prepare(false).join();
        AdminWriter writer = new AdminWriter(database, null);
        AdminWriter.Caller alice = caller(database, ALICE);
        AdminWriter.Confirmed all = new AdminWriter.Confirmed(true, true, Integer.MAX_VALUE, true);
        writer.save(alice, state(database).revision(), PersonEdit.add("carol@example.com", null, null, List.of("support")), all).join();
        writer.save(alice, state(database).revision(), PersonEdit.change(idIn(database, "bob@example.com"), "Rob", false, null), all).join();
        writer.save(alice, state(database).revision(), RoleEdit.add("auditors", "Reads casts", true, false, null), all).join();
        // UPDATE on roles covers both flags
        writer.save(alice, state(database).revision(), RoleEdit.change("auditors", "", false, true, true), all).join();
        AdminWriter.Saved removed = writer.save(alice, state(database).revision(), new RoleRemoval("support"), all).join();
        assertTrue(removed.changed());
        assertEquals(List.of("admins::0:1:0,auditors::0:1:1", "null", idIn(database, ALICE) + ":admins"), roleRows(database));
        assertEquals("Rob", bobsName(database));
      }
    } finally {
      if (accountCreated) {
        strings("DROP USER '" + account + "'@'%'");
      }
      strings("DROP DATABASE " + name);
    }
  }

  private static CompletableFuture<AdminWriter.Saved> describeSupport(
      Database database, Configuration.Revision at, String description) {
    return new AdminWriter(database, ALICE)
        .save(caller(database, ALICE), at, RoleEdit.change("support", description, null, null, null), AdminWriter.Confirmed.NOTHING);
  }

  private static String supportDescription(Database database) {
    return rows(database, "SELECT description FROM roles WHERE id = 'support'").get(0);
  }

  /**
   * As for people: once a role is saved in the browser, a file without a revision is never taken again, also after a
   * versioned import and a restart. What's saved stays. A save against a revision an import has replaced is refused.
   */
  @Test
  void aRoleSaveInTheBrowserEndsUnversionedImports() throws Exception {
    String name = "terminalia_role_writers_" + ProcessHandle.current().pid();
    String roleFile = "roles: { support: { description: First } }\n";
    createDatabase(name);
    try {
      try (Database database = database(name)) {
        database.prepare(true).join();
        Configuration.Revision first =
            new ToolStore(database).replaceAll(ImportFile.parse(roleFile + peopleYaml("Bob")).withAdmin(ALICE)).join().revision();
        new ToolStore(database).replaceAll(ImportFile.parse(roleFile.replace("First", "Second") + peopleYaml("Bob")).withAdmin(ALICE)).join();
        assertEquals("0", previewed(database, roleFile.replace("First", "Third") + peopleYaml("Bob"), ALICE, false).get(0));
        // The import committed first: the browser saw the first revision
        List<String> before = written(database);
        assertInstanceOf(AdminWriter.Conflict.class, refusal(describeSupport(database, first, "Mine")));
        assertEquals(before, written(database));
        assertEquals("Second", supportDescription(database));

        AdminWriter.Saved saved = describeSupport(database, state(database).revision(), "Mine").join();
        assertTrue(saved.changed());
        assertEquals("support", saved.subject());
        assertEquals(new Configuration.State(saved.revision(), true), state(database));
        // The third file isn't taken now, and what was saved stays
        Throwable refused = refusal(new ToolStore(database).replaceAll(ImportFile.parse(roleFile.replace("First", "Third") + peopleYaml("Bob")).withAdmin(ALICE)));
        assertTrue(String.valueOf(refused).contains("the file has no revision"), String.valueOf(refused));
        assertEquals("Mine", supportDescription(database));

        // After a versioned import, too
        String current = Export.of(database).join();
        assertTrue(current.contains("Mine"), current);
        assertEquals("0", load(database, current.replace("displayName: Alice", "displayName: Alicia"), ALICE).get(0));
        assertEquals("Mine", supportDescription(database));
        describeSupport(database, state(database).revision(), "Ours").join();
        assertNeedsRevision(database, "Robert");
        assertEquals("Ours", supportDescription(database));
      }
      // And after a restart
      try (Database database = database(name)) {
        database.prepare(false).join();
        assertTrue(state(database).adminEdited());
        assertNeedsRevision(database, "Robert");
        assertEquals("Ours", supportDescription(database));
      }
    } finally {
      strings("DROP DATABASE " + name);
    }
  }


  /** Taking away what someone may launch leaves their terminals running. Disabling them ends those, once confirmed. */
  @Test
  void disablingSomeoneInTheBrowserEndsTheirTerminals() throws Exception {
    String id = launch(bob, "cat", "{}");
    Browser browser = new Browser(bob, id);
    await("it's attached", () -> state(id).equals("RUNNING"));
    String bobId = userId("bob@example.com");
    try {
      body(admin(alice, "PUT", "/" + bobId, "{\"revision\":\"" + revisionNow() + "\",\"roles\":[]}"), 200);
      Thread.sleep(6000);
      assertEquals("RUNNING", state(id));

      String disable = "{\"revision\":\"" + revisionNow() + "\",\"enabled\":false";
      JsonNode needed = body(admin(alice, "PUT", "/" + bobId, disable + "}"), 409).get("preview").get("impact");
      assertEquals("[\"DISABLE\"]", needed.get("needs").toString());
      assertEquals("[\"bob@example.com\"]", needed.get("disabled").toString());
      assertTrue(needed.get("runningTerminals").asInt() >= 1, needed.toString());
      assertEquals("RUNNING", state(id));
      body(admin(alice, "PUT", "/" + bobId, disable + ",\"confirmed\":{\"disable\":true}}"), 200);
      await(
          "it's ended",
          () -> strings("SELECT termination_reason FROM terminals WHERE id = ?", id).equals(List.of("USER_DISABLED")));
      assertEquals(403, status(bob, "/me"));
      await("its browser is told", () -> browser.closed.isDone());
    } finally {
      forgetBrowserEdits();
    }
  }

  /**
   * Read-only, admins may look but not save, whatever the database account may do. The import still changes the
   * configuration, and terminals and deleting recordings still work: also with only the privileges README names.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aReadOnlyGatewaySavesNothing(boolean restricted) throws Exception {
    String suffix = ProcessHandle.current().pid() + (restricted ? "_ro" : "_rw");
    String name = "terminalia_readonly_" + suffix;
    String account = "terminalia_ro_" + suffix;
    String password = "ro-" + UUID.randomUUID();
    createDatabase(name);
    ConfigurableApplicationContext readOnly = null;
    boolean accountCreated = false;
    try (Database database = database(name)) {
      database.prepare(true).join();
      new ToolStore(database).replaceAll(ImportFile.parse(tools).withAdmin(ALICE)).join();
      // Saved in the browser before it was read-only: that stays so
      rename(database, state(database).revision(), "bob@example.com", "Rob").join();
      new AdminWriter(database, ALICE)
          .save(
              caller(database, ALICE), state(database).revision(), RoleEdit.change("staff", "Everyone", null, null, null),
              AdminWriter.Confirmed.NOTHING)
          .join();
      TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
      String user = db.user();
      String secret = db.password();
      if (restricted) {
        try {
          strings("CREATE USER '" + account + "'@'%' IDENTIFIED BY '" + password + "'");
          accountCreated = true;
        } catch (CompletionException e) {
          assumeTrue(false, "The account may not create others: " + e.getCause());
        }
        grantAsReadme(name, account, false);
        user = account;
        secret = password;
      }
      String finalUser = user;
      String finalSecret = secret;
      List<String> own = new ArrayList<>();
      for (String setting : settings) {
        if (!List.of("--terminalia.database.name=", "--terminalia.database.user=", "--terminalia.database.password=",
                "--terminalia.database.create-schema=", "--terminalia.recordings.directory=")
            .stream().anyMatch(setting::startsWith)) {
          own.add(setting);
        }
      }
      own.addAll(
          List.of(
              "--terminalia.database.name=" + name, "--terminalia.database.user=" + finalUser,
              "--terminalia.database.password=" + finalSecret, "--terminalia.database.create-schema=false",
              "--terminalia.recordings.directory=" + Files.createDirectories(directory.resolve("recordings-" + suffix)),
              "--terminalia.admin.read-only=true"));
      readOnly = new SpringApplicationBuilder(TerminaliaApplication.class).run(own.toArray(String[]::new));
      String there = "localhost:" + readOnly.getEnvironment().getProperty("local.server.port");

      // Looking is allowed
      HttpResponse<String> list = send(there, alice, "GET", "/api/v1/admin/people", null, false);
      JsonNode people = body(list, 200);
      assertTrue(people.get("readOnly").asBoolean());
      String bobId = idIn(database, "bob@example.com");
      assertEquals(200, send(there, alice, "GET", "/api/v1/admin/people/" + bobId, null, false).statusCode());
      JsonNode listedRoles = body(send(there, alice, "GET", "/api/v1/admin/roles", null, false), 200);
      assertTrue(listedRoles.get("readOnly").asBoolean());
      // Saving isn't, nor seeing what a save would do
      String revision = people.get("revision").asString();
      List<String> before = configuration(database);
      String rename = "{\"revision\":\"" + revision + "\",\"displayName\":\"Robert\"}";
      for (HttpResponse<String> refused :
          List.of(
              send(there, alice, "PUT", "/api/v1/admin/people/" + bobId, rename, true),
              send(there, alice, "POST", "/api/v1/admin/people", "{\"revision\":\"" + revision + "\",\"certIdentity\":\"x@example.com\"}", true),
              send(there, alice, "POST", "/api/v1/admin/people/" + bobId + "/preview", rename, true),
              send(there, alice, "POST", "/api/v1/admin/roles", "{\"revision\":\"" + revision + "\",\"id\":\"auditors\"}", true),
              send(there, alice, "PUT", "/api/v1/admin/roles/staff", "{\"revision\":\"" + revision + "\",\"description\":\"X\"}", true),
              send(there, alice, "POST", "/api/v1/admin/roles/staff/deletion", "{\"revision\":\"" + revision + "\",\"confirmed\":{\"removal\":true}}", true),
              send(there, alice, "POST", "/api/v1/admin/roles/preview", "{\"revision\":\"" + revision + "\",\"id\":\"auditors\"}", true),
              send(there, alice, "POST", "/api/v1/admin/roles/staff/preview", "{\"revision\":\"" + revision + "\"}", true),
              send(there, alice, "POST", "/api/v1/admin/roles/staff/deletion/preview", "{\"revision\":\"" + revision + "\"}", true),
              send(there, alice, "PUT", "/api/v1/admin/roles/staff", "{\"revision\":\"" + revision + "\",\"id\":\"other\"}", true),
              send(there, alice, "POST", "/api/v1/admin/roles/staff/preview", "{\"revision\":\"" + revision + "\",\"id\":\"other\"}", true),
              send(there, alice, "PUT", "/api/v1/admin/rules/tools/cat", staffRule(revision, "DENY"), true),
              send(there, alice, "POST", "/api/v1/admin/rules/tools/cat/preview", staffRule(revision, "DENY"), true))) {
        assertEquals(403, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("terminalia.admin.read-only"), refused.body());
      }
      await("the refused saves are logged", () -> deniedSaves(database).equals("7"));
      JsonNode cat = body(send(there, alice, "GET", "/api/v1/admin/rules/tools/cat", null, false), 200);
      assertTrue(cat.get("readOnly").asBoolean());
      assertFalse(cat.get("editable").asBoolean(), cat.toString());
      assertEquals(before, configuration(database));

      // Terminals, and deleting recordings
      HttpResponse<String> launched =
          send(there, alice, "POST", "/api/v1/terminals", "{\"toolId\":\"casual\",\"params\":{},\"size\":{\"cols\":80,\"rows\":24}}", true);
      String terminal = body(launched, 201).get("id").asString();
      await(
          "its recording is complete",
          () -> rows(database, "SELECT state FROM recordings WHERE terminal_id = '" + terminal + "'").equals(List.of("COMPLETE")));
      String recording = rows(database, "SELECT id FROM recordings WHERE terminal_id = '" + terminal + "'").get(0);
      assertEquals(
          200,
          send(there, alice, "POST", "/api/v1/recordings/" + recording + "/deletion", "{\"reason\":\"A test\"}", true)
              .statusCode());

      // The import still works, and still needs a revision
      assertNeedsRevision(database, "Robert");
      String current = Export.of(database).join();
      assertEquals("0", load(database, current.replace("displayName: Rob", "displayName: Robert"), ALICE).get(0));
      assertEquals("Robert", bobsName(database));
      assertEquals(List.of("Everyone"), rows(database, "SELECT description FROM roles WHERE id = 'staff'"));
      assertTrue(state(database).adminEdited());
    } finally {
      if (readOnly != null) {
        readOnly.close();
      }
      if (accountCreated) {
        strings("DROP USER '" + account + "'@'%'");
      }
      strings("DROP DATABASE " + name);
    }
  }

  /** It must not say that nothing was changed when that isn't known. */
  @Test
  void theImportSaysWhatItKnows() throws Exception {
    String renamed = tools.replace("displayName: Bob,", "displayName: Robert,");
    try (DatabaseProxy proxy = proxy();
        Database database = new Database(through(proxy, 1), Runnable::run)) {
      proxy.loseNextCommitReply(true);
      List<String> unknown = load(database, renamed);
      assertTrue(proxy.hasLostReply());
      assertEquals("3", unknown.get(0), unknown.get(1));
      assertTrue(unknown.get(1).contains("may or may not have taken effect"), unknown.get(1));
      assertFalse(unknown.get(1).contains("nothing was changed"), unknown.get(1));
      assertEquals("Robert", get(bob, "/me").get("displayName").asString());

      // Still cut off: it can't even begin
      List<String> failed = load(database, tools);
      assertEquals("1", failed.get(0), failed.get(1));
      assertTrue(failed.get(1).contains("nothing was changed"), failed.get(1));
      assertEquals("Robert", get(bob, "/me").get("displayName").asString());

      proxy.restore();
      List<String> again = load(database, renamed);
      assertEquals("0", again.get(0), again.get(1));
      assertTrue(again.get(1).startsWith("Already current"), again.get(1));
      assertEquals("Robert", get(bob, "/me").get("displayName").asString());
    } finally {
      importTools(tools);
    }
  }

  /** The database goes away while a tool starts, and only comes back once its end couldn't be saved. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void savesEndsOnceTheDatabaseIsBack(boolean stalled) throws Exception {
    try (DatabaseProxy proxy = proxy()) {
      withProxy(
          proxy,
          (manager, user, store) -> {
            TestBackends.onceStarted(manager, stalled ? proxy::stall : proxy::cut);
            String id = manager.launch(user, "casual", Map.of(), 80, 24).get(20, TimeUnit.SECONDS).id();
            await("saving its end failed", () -> TestBackends.failedSaves(manager) >= 2);
            assertEquals(List.of(), savedEnd(id));
            Instant back = Instant.now();
            proxy.restore();
            await("it's saved", () -> !savedEnd(id).isEmpty());
            assertEquals(List.of("EXITED 0", "exit code 0"), savedEnd(id));
            awaitRecording(id, "COMPLETE");
            // When it ended, not when that could be saved
            for (String time : List.of("SELECT ended_at FROM terminals WHERE id = ?",
                "SELECT occurred_at FROM audit_events WHERE event_type = 'END' AND terminal_id = ?")) {
              assertTrue(
                  java.time.LocalDateTime.parse(strings(time, id).get(0)).isBefore(Database.utc(back)), time);
            }
            await("nothing is left to save", () -> TestBackends.failedSaves(manager) == 0);
            assertTrue(get(bob, "/terminals/" + id).get("recorded").asBoolean());
            // Its start may be saved after its end
            for (boolean recorded : new boolean[] {false, true}) {
              strings("UPDATE terminals SET recorded = NULL WHERE id = ?", id);
              store.started(id, recorded).get(5, TimeUnit.SECONDS);
              assertEquals(List.of("EXITED 0", "exit code 0"), savedEnd(id));
              assertEquals(recorded, get(bob, "/terminals/" + id).get("recorded").asBoolean());
            }
          });
    }
  }

  /** With more operations than connections: the stalled ones must fail, and give their connections back. */
  @Test
  void aStalledDatabaseFailsWhatWaitsForIt() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (DatabaseProxy proxy = proxy();
        Database database = new Database(through(proxy, 2), worker)) {
      var store = new TerminalStore(database);
      store.unfinished().get(5, TimeUnit.SECONDS);
      proxy.stall();
      List<CompletableFuture<?>> stalled = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        stalled.add(store.unfinished());
        stalled.add(database.transaction(c -> c.query("SELECT 1").execute()));
      }
      for (var operation : stalled) {
        assertThrows(ExecutionException.class, () -> operation.get(25, TimeUnit.SECONDS));
      }
      proxy.restore();
      store.unfinished().get(5, TimeUnit.SECONDS);
      database.transaction(c -> c.query("SELECT 1").execute()).get(5, TimeUnit.SECONDS);
    } finally {
      worker.shutdown();
    }
  }

  @Test
  void savesFailedStartsOnceTheDatabaseIsBack() throws Exception {
    try (DatabaseProxy proxy = proxy()) {
      withProxy(
          proxy,
          (manager, user, store) -> {
            TestBackends.onceStarted(
                manager,
                () -> {
                  proxy.cut();
                  throw new IllegalStateException("broken");
                });
            var launch = manager.launch(user, "casual", Map.of(), 80, 24);
            assertThrows(ExecutionException.class, () -> launch.get(20, TimeUnit.SECONDS));
            String id = latest("casual");
            // The end, and the deletion of the recording
            await("saving that failed", () -> TestBackends.failedSaves(manager) == 2);
            proxy.restore();
            await("it's saved", () -> !savedEnd(id).isEmpty());
            assertEquals(List.of("FAILED", "java.lang.IllegalStateException: broken"), savedEnd(id));
            await("no recording", () -> strings("SELECT 1 FROM recordings WHERE terminal_id = ?", id).isEmpty());
          });
    }
  }

  @Test
  void savesFailedEndsBeforeStopping() throws Exception {
    String[] id = new String[1];
    try (DatabaseProxy proxy = proxy()) {
      withProxy(
          proxy,
          (manager, user, store) -> {
            TestBackends.onceStarted(manager, proxy::cut);
            id[0] = manager.launch(user, "casual", Map.of(), 80, 24).get(20, TimeUnit.SECONDS).id();
            // Often enough that the next try would be late
            await("saving its end failed", () -> TestBackends.failedSaves(manager) >= 2);
            Thread.sleep(6000);
            assertEquals(List.of(), savedEnd(id[0]));
            proxy.restore();
          });
    }
    assertEquals(List.of("EXITED 0", "exit code 0"), savedEnd(id[0]));
  }

  /** The end is committed, but the gateway doesn't get to know: saving it again must not change or repeat anything. */
  @Test
  void savesAnEndOnlyOnceIfTheCommitIsNotAcknowledged() throws Exception {
    try (DatabaseProxy proxy = proxy()) {
      withProxy(
          proxy,
          (manager, user, store) -> {
            String id = manager.launch(user, "stubborn", Map.of(), 80, 24).get(20, TimeUnit.SECONDS).id();
            proxy.loseNextCommitReply(false);
            manager.terminate(user, id).get(5, TimeUnit.SECONDS);
            await("the reply is lost", proxy::hasLostReply);
            await("it was tried again", () -> TestBackends.failedSaves(manager) == 0 && !savedEnd(id).isEmpty());
            Thread.sleep(2500);
            assertEquals(List.of("TERMINATED USER_REQUEST", "USER_REQUEST"), savedEnd(id));
          });
    }
  }

  /** The launch is committed, but the gateway can't find that out, and so doesn't start it. */
  @Test
  void endsLaunchesThatWereSavedWithoutItsKnowledge() throws Exception {
    try (DatabaseProxy proxy = proxy()) {
      withProxy(
          proxy,
          (manager, user, store) -> {
            proxy.loseNextCommitReply(true);
            var launch = manager.launch(user, "marker", Map.of(), 80, 24);
            assertThrows(ExecutionException.class, () -> launch.get(20, TimeUnit.SECONDS));
            String id = unfinished("marker");
            proxy.restore();
            await("it's ended", () -> !savedEnd(id).isEmpty());
            assertEquals(
                List.of("FAILED", "Never started: it wasn't known whether its launch had been saved"), savedEnd(id));
            awaitRecording(id, "FAILED");
            assertFalse(Files.exists(marker));
            // Those it has are left alone
            String running = manager.launch(user, "stubborn", Map.of(), 80, 24).get(20, TimeUnit.SECONDS).id();
            manager.endUnknown().get(5, TimeUnit.SECONDS);
            assertEquals(List.of(), savedEnd(running));
          });
    }
  }

  /** The database can be read, but the end can't be saved, and the terminal isn't in memory any more. */
  @Test
  void showsAnEndThatIsNotSavedYet() throws Exception {
    withLaunchThreads(
        1,
        (manager, user, store) -> {
          String id = manager.launch(user, "stubborn", Map.of(), 80, 24).get(10, TimeUnit.SECONDS).id();
          strings("RENAME TABLE audit_events TO audit_events_away");
          try {
            manager.terminate(user, id).get(5, TimeUnit.SECONDS);
            await("it's forgotten", () -> TestBackends.isForgotten(manager, id));
            assertEquals(List.of("DETACHED"), strings("SELECT state FROM terminals WHERE id = ?", id));
            assertEquals("TERMINATED", manager.get(user, id).get(5, TimeUnit.SECONDS).state().getValue());
            var ended = manager.list(user, Set.of(TerminalState.TERMINATED), null, 100).get(5, TimeUnit.SECONDS);
            assertTrue(ended.items().stream().anyMatch(t -> t.id().equals(id)));
            var detached = manager.list(user, Set.of(TerminalState.DETACHED), null, 100).get(5, TimeUnit.SECONDS);
            assertFalse(detached.items().stream().anyMatch(t -> t.id().equals(id)));
            // Its recording is only shown once that's saved
            String recording = recordingOf(id);
            assertEquals("RECORDING", get(bob, "/recordings/" + recording).get("state").asString());
            assertEquals(
                409, send(bob, "GET", "/api/v1/recordings/" + recording + "/content", null, false).statusCode());
            // Nor does it count as one that never started
            manager.endUnknown().get(5, TimeUnit.SECONDS);
          } finally {
            strings("RENAME TABLE audit_events_away TO audit_events");
          }
          await("it's saved", () -> !savedEnd(id).isEmpty());
          assertEquals(List.of("TERMINATED USER_REQUEST", "USER_REQUEST"), savedEnd(id));
          awaitRecording(id, "COMPLETE");
        });
  }

  @Test
  void theNextStartEndsAndAuditsWhatACrashLeft() throws Exception {
    String id = launch(bob, "casual", "{}");
    awaitRecording(id, "COMPLETE");
    strings("DELETE FROM audit_events WHERE terminal_id = ? AND event_type = 'END'", id);
    strings("UPDATE terminals SET state = 'DETACHED', exit_code = NULL, ended_at = NULL WHERE id = ?", id);
    withLaunchThreads(1, (manager, user, store) -> {});
    assertEquals(
        List.of("TERMINATED GATEWAY_RESTART", "GATEWAY_RESTART, found at the next start"), savedEnd(id));
  }

  @Test
  void triesUnreadableRecordingsAgain() throws Exception {
    String wrongKey = unfinishedRecordings().get(0);
    String missing = unfinishedRecordings().get(0);
    Path elsewhere = directory.resolve("elsewhere");
    Files.move(fileOf(missing), elsewhere);
    String otherKey = java.util.Base64.getEncoder().encodeToString(new byte[32]);
    // Twice, as it has to be tried again also after that
    for (int i = 0; i < 2; i++) {
      withRecordings(
          otherKey,
          "never",
          (manager, user, store) -> {
            awaitRecording(wrongKey, "UNREADABLE");
            awaitRecording(missing, "UNREADABLE");
          });
    }
    String path = "/recordings/" + recordingOf(wrongKey);
    JsonNode shown = get(bob, path);
    assertFalse(shown.has("problem") || shown.has("sizeBytes"), shown.toString());
    assertEquals(409, send(bob, "GET", "/api/v1" + path + "/content", null, false).statusCode());

    withRecordings(
        "never",
        (manager, user, store) -> {
          awaitRecording(wrongKey, "COMPLETE");
          awaitRecording(missing, "UNREADABLE");
        });
    assertTrue(send(bob, "GET", "/api/v1" + path + "/content", null, false).body().contains("hello"));
    Files.move(elsewhere, fileOf(missing));
    withRecordings("never", (manager, user, store) -> awaitRecording(missing, "COMPLETE"));
  }

  @Test
  void savesThatARecordingIsUnreadableOnceThatWorks() throws Exception {
    String missing = unfinishedRecordings().get(0);
    Path elsewhere = directory.resolve("elsewhere");
    Files.move(fileOf(missing), elsewhere);
    String refused = "ALTER TABLE recordings DROP CONSTRAINT refused";
    strings(
        "ALTER TABLE recordings ADD CONSTRAINT refused CHECK (id <> '" + recordingOf(missing)
            + "' OR state <> 'UNREADABLE')");
    boolean[] refusing = {true};
    try {
      withRecordings(
          "never",
          (manager, user, store) -> {
            await("saving that failed", () -> TestBackends.failedSaves(manager) == 1);
            awaitRecording(missing, "RECORDING");
            strings(refused);
            refusing[0] = false;
            awaitRecording(missing, "UNREADABLE");
          });
    } finally {
      if (refusing[0]) {
        strings(refused);
      }
      Files.move(elsewhere, fileOf(missing));
    }
  }

  @Test
  void recoversRecordingsAfterACrash() throws Exception {
    List<String> terminals = unfinishedRecordings();
    withRecordings(
        "never",
        (manager, user, store) -> {
          awaitRecording(terminals.get(0), "COMPLETE");
          awaitRecording(terminals.get(1), "INCOMPLETE");
          awaitRecording(terminals.get(2), "FAILED");
        });
    String path = "/recordings/" + recordingOf(terminals.get(1));
    assertEquals("GATEWAY_STOPPED", get(bob, path).get("problem").asString());
    HttpResponse<String> content = send(bob, "GET", "/api/v1" + path + "/content", null, false);
    assertTrue(content.body().contains("hello"), content.body());
  }

  @Test
  void servesThePages() throws Exception {
    for (String path : List.of("/", "/terminals/x", "/recordings/x", "/index.js", "/replay.html",
        "/replay.js", "/player.js", "/format.js", "/download.js", "/offline.js", "/style.css", "/webjars/xterm__xterm/lib/xterm.js",
        "/webjars/xterm__xterm/css/xterm.css", "/webjars/xterm__addon-fit/lib/addon-fit.js")) {
      assertEquals(200, send(alice, "GET", path, null, false).statusCode(), path);
    }
    assertEquals(404, send(alice, "GET", "/no-such-page", null, false).statusCode());
  }

  /** The same JSON, whatever the order of keys it was written in. */
  private static void assertSameJson(List<String> expected, List<String> actual) {
    assertEquals(
        expected.stream().map(Json.MAPPER::readTree).toList(), actual.stream().map(Json.MAPPER::readTree).toList(),
        () -> "expected " + expected + ", got " + actual);
  }

  // ---------------------------------------------------------------------------------------------------- 4.8a step 7

  /** What README says an export and a preview may read: no more. */
  private static final List<String> README_READS =
      List.of(
          "schema_version", "configuration", "users", "user_roles", "roles", "scopes", "tools", "tool_versions",
          "launch_role_rules", "launch_user_rules", "recordings", "terminals");

  /** An export, and a preview of what it would change, with only the privileges README names for them. */
  @Test
  void exportsAndPreviewsWithThePrivilegesReadmeNames() throws Exception {
    String suffix = String.valueOf(ProcessHandle.current().pid());
    String name = "terminalia_reads_" + suffix;
    String account = "terminalia_rd_" + suffix;
    String password = "rd-" + UUID.randomUUID();
    createDatabase(name);
    boolean accountCreated = false;
    try {
      try (Database owner = database(name)) {
        owner.prepare(true).join();
        new ToolStore(owner).replaceAll(ImportFile.parse(tools).withAdmin(ALICE)).join();
      }
      try {
        strings("CREATE USER '" + account + "'@'%' IDENTIFIED BY '" + password + "'");
        accountCreated = true;
      } catch (CompletionException e) {
        assumeTrue(false, "The account may not create others: " + e.getCause());
      }
      for (String table : README_READS) {
        strings("GRANT SELECT ON " + name + "." + table + " TO '" + account + "'@'%'");
      }
      TerminaliaProperties.Database db = context.getBean(TerminaliaProperties.class).database();
      TerminaliaProperties.Database reads =
          new TerminaliaProperties.Database(db.hosts(), name, account, password, 1, false, false, db.responseTimeout());
      try (Database reader = new Database(reads, Runnable::run)) {
        String exported = Export.of(reader).join();
        assertTrue(exported.startsWith("format: 3\n") && exported.contains("id: " + SCRIPT), exported);
        String renamed = exported.replace("displayName: Bob\n", "displayName: Robert\n");
        assertNotEquals(exported, renamed);
        List<String> preview = previewed(reader, renamed, ALICE, false);
        assertEquals("0", preview.get(0), preview.get(1));
        assertTrue(preview.get(1).contains("bob@example.com"), preview.get(1));
      }
      // The launch rules are needed: without them, nothing is exported
      strings("REVOKE SELECT ON " + name + ".launch_role_rules FROM '" + account + "'@'%'");
      try (Database reader = new Database(reads, Runnable::run)) {
        assertThrows(CompletionException.class, () -> Export.of(reader).join());
      }
    } finally {
      if (accountCreated) {
        strings("DROP USER '" + account + "'@'%'");
      }
      strings("DROP DATABASE " + name);
    }
  }

  private static JsonNode changeOf(JsonNode changes, String tool) {
    for (JsonNode change : changes) {
      if (change.get("tool").get("id").asString().equals(tool)) {
        return change;
      }
    }
    throw new AssertionError(tool + " isn't in " + changes);
  }

  private static JsonNode memberOf(JsonNode losses, String identity) {
    for (JsonNode loss : losses) {
      if (loss.get("member").get("certIdentity").asString().equals(identity)) {
        return loss;
      }
    }
    throw new AssertionError(identity + " isn't in " + losses);
  }

  /**
   * Through the API: removing a role that denies is a gain, removing one that allows a loss, and a People preview shows
   * the gain too, each with the rules that decide now.
   */
  @Test
  void removalsAndPeoplePreviewsShowGainsAndLosses() throws Exception {
    try {
      importTools(tools);
      String bobId = userId("bob@example.com");
      // Written to the database: all may launch secret, but not blockers
      strings("INSERT INTO roles (id, description, manage_terminals, admin) VALUES ('blockers', NULL, 0, 0)");
      strings("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'blockers')", bobId);
      strings("UPDATE scopes SET launch_all = 'ALLOW' WHERE id = 'tool:secret'");
      strings("INSERT INTO launch_role_rules (scope_id, role_id, decision) VALUES ('tool:secret', 'blockers', 'DENY')");
      List<String> ids = new ArrayList<>();
      get(bob, "/tools").get("items").forEach(t -> ids.add(t.get("id").asString()));
      assertFalse(ids.contains("secret"), ids.toString());
      String now = "{\"revision\":\"" + revisionNow() + "\"";

      JsonNode gained =
          changeOf(
              memberOf(body(roles(alice, "POST", "/blockers/deletion/preview", now + "}"), 200)
                      .get("impact").get("removal").get("losses"), "bob@example.com")
                  .get("launches"),
              "secret");
      assertTrue(gained.get("allowed").asBoolean(), gained.toString());
      assertEquals("RULES", gained.get("because").asString());
      assertEquals("ALL", gained.get("sources").get(0).get("tier").asString(), gained.toString());
      assertEquals("ALLOW", gained.get("sources").get(0).get("decision").asString(), gained.toString());

      JsonNode lost =
          changeOf(
              memberOf(body(roles(alice, "POST", "/staff/deletion/preview", now + "}"), 200)
                      .get("impact").get("removal").get("losses"), "bob@example.com")
                  .get("launches"),
              "cat");
      assertFalse(lost.get("allowed").asBoolean(), lost.toString());
      assertEquals("RULES", lost.get("because").asString());

      JsonNode person = body(admin(alice, "POST", "/" + bobId + "/preview", now + ",\"roles\":[\"staff\"]}"), 200).get("impact");
      JsonNode bobs = person.get("launches").get(0);
      assertEquals("bob@example.com", bobs.get("certIdentity").asString());
      JsonNode again = changeOf(bobs.get("changes"), "secret");
      assertTrue(again.get("allowed").asBoolean(), again.toString());
      assertEquals("ALL", again.get("sources").get(0).get("tier").asString(), again.toString());
      assertEquals(1, bobs.get("changes").size(), bobs.toString());
    } finally {
      strings("DELETE FROM launch_role_rules WHERE role_id = 'blockers'");
      strings("DELETE FROM user_roles WHERE role_id = 'blockers'");
      strings("DELETE FROM roles WHERE id = 'blockers'");
      strings("UPDATE scopes SET launch_all = NULL WHERE id = 'tool:secret'");
      importTools(tools);
    }
  }
}
