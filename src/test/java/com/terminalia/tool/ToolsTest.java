package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.web.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The import file, and the commands its tools resolve to. */
class ToolsTest {
  private static final ToolPath PATH = new ToolPath(ToolPath.GENERAL, "General", null, null);

  private static final String FILE =
      """
      format: 3
      tools:
        - id: t
          runAs: nobody
          executable: /bin/echo
          args: ["-n", "{lines}", "/logs/{service}.log", "{text}", "{secret}"]
          params:
            lines: { type: integer, min: 1, max: 100, default: 10 }
            service: { type: enum, values: [billing, orders, auth] }
            text: { type: string, pattern: "[^;]*", default: "" }
            secret: { type: string, sensitive: true }
        - { id: t-billing, variantOf: t, limits: { service: [billing], lines: { max: 20 } } }
      """;

  /** As the gateway has a tool its rules let the user launch: only a variant's own limits narrow it. */
  private static ToolAccess access(String yaml, int tool) {
    return new ToolAccess(ImportFile.parse(yaml).tools().get(tool), 1, PATH, true);
  }

  private static ToolAccess access(String yaml) {
    return access(yaml, 0);
  }

  private static CommandResolver.Resolved resolve(Object... params) throws IOException {
    return resolveTool(0, params);
  }

  private static CommandResolver.Resolved resolveTool(int tool, Object... params) throws IOException {
    Map<String, Object> given = new HashMap<>();
    for (int i = 0; i < params.length; i += 2) {
      given.put((String) params[i], params[i + 1]);
    }
    given.putIfAbsent("secret", "open-sesame");
    return CommandResolver.resolve(access(FILE, tool), given, new Secrets(null));
  }

  private static ApiException refused(Object... params) {
    return assertThrows(ApiException.class, () -> resolve(params));
  }

  private static ApiException refusedByTheVariant(Object... params) {
    return assertThrows(ApiException.class, () -> resolveTool(1, params));
  }

  @Test
  void expandsPlaceholdersWithinTheirArguments() throws IOException {
    var resolved = resolve("service", "billing", "lines", 5, "text", "a b $(id) `id` {lines} \\ $1");
    assertEquals(List.of("-n", "5", "/logs/billing.log", "a b $(id) `id` {lines} \\ $1", "open-sesame"), resolved.args());
    assertEquals("****", resolved.maskedArgs().get(4));
  }

  @Test
  void putsSecretsInArgumentsAndEnvironmentButNotFromParameters(@TempDir Path directory) throws IOException {
    Files.writeString(directory.resolve("db-password"), "hunter2hunter2\n");
    ToolAccess access =
        access(
            """
            format: 3
            tools:
              - id: t
                runAs: nobody
                executable: /bin/echo
                args: ["--password={secret:db-password}", "{text}"]
                env: { TOKEN: "Bearer {secret:db-password}", MODE: fast }
                params: { text: { type: string } }
            """);
    Secrets secrets = new Secrets(directory);
    var resolved = CommandResolver.resolve(access, Map.of("text", "{secret:db-password}"), secrets);
    assertEquals(List.of("--password=hunter2hunter2", "{secret:db-password}"), resolved.args());
    assertEquals(List.of("--password=****", "{secret:db-password}"), resolved.maskedArgs());
    assertEquals(Map.of("TOKEN", "Bearer hunter2hunter2", "MODE", "fast"), resolved.env());
    assertEquals("x****y", resolved.masker().mask("xhunter2hunter2y"));
    Files.writeString(directory.resolve("db-password"), "short");
    assertThrows(IOException.class, () -> CommandResolver.resolve(access, Map.of("text", ""), secrets));
  }

  @Test
  void refusesInvalidValues() {
    assertEquals(400, refused().status().value(), "service is required");
    assertEquals(400, refused("service", "../../etc/passwd").status().value());
    assertEquals(400, refused("service", "billing", "lines", 0).status().value());
    assertEquals(400, refused("service", "billing", "lines", "5").status().value());
    assertEquals(400, refused("service", "billing", "lines", 1.5).status().value());
    assertEquals(400, refused("service", "billing", "text", "-rf").status().value());
    assertEquals(400, refused("service", "billing", "text", "a;b").status().value());
    assertEquals(400, refused("service", "billing", "text", "a\nb").status().value());
    assertEquals(400, refused("service", "billing", "text", List.of("a")).status().value());
    assertEquals(400, refused("service", "billing", "other", "x").status().value());
  }

  @Test
  void refusesSensitiveValuesTooShortToMask() throws IOException {
    ApiException error = refused("service", "billing", "secret", "1234567");
    assertEquals(400, error.status().value());
    assertEquals("params.secret", error.fields().get(0).field());
    assertFalse(error.fields().toString().contains("1234567"));
    var resolved = resolve("service", "billing", "secret", "12345678");
    assertEquals("pin ****", resolved.masker().mask("pin 12345678"));
    assertThrows(IllegalArgumentException.class, () -> new Masker(List.of("long-enough", "short")));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "sensitive: true }  | sensitive: true, default: long-enough } | can't have a default",
        "sensitive: true }  | sensitive: true, maxLength: 7 }         | maxLength can't be less",
        "secret: { type: string | secret: { type: integer, min: 1, max: 9999999999 | only a string",
        "secret: { type: string | secret: { type: enum, values: [long-enough]      | only a string",
        "service: [billing] | secret: [long-enough]                   | can't be listed",
      })
  void refusesWhatWouldShowSensitiveValues(String from, String to, String expected) {
    String changed = FILE.replace(from, to);
    assertFalse(changed.equals(FILE));
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
  }

  /** As an older version may have stored it. */
  @Test
  void doesNotQuoteTheValuesOfASensitiveEnum() {
    Tool.Param param =
        new Tool.Param(
            "p", null, null, Tool.Type.ENUM, true, true, null, null, null, null, null, List.of("dummy-value"), false,
            false, false, List.of());
    String error = String.valueOf(CommandResolver.check(param, "another-value"));
    assertEquals("isn't allowed", error);
  }

  @Test
  void aVariantsLimitsMustAllowTheWholeLaunch() throws IOException {
    assertEquals("20", resolveTool(1, "service", "billing", "lines", 20).args().get(1));
    // Each limit on its own isn't enough
    assertEquals(403, refusedByTheVariant("service", "billing", "lines", 21).status().value());
    assertEquals(403, refusedByTheVariant("service", "orders", "lines", 20).status().value());
    // Its base isn't limited
    assertEquals("100", resolve("service", "auth", "lines", 100).args().get(1));
  }

  @Test
  void readsTheExamples() throws Exception {
    ImportFile file = ImportFile.parse(Files.readString(Path.of("examples/tools.yaml")));
    assertEquals(9, file.tools().size());
    assertEquals("dbread", file.tools().get(2).runAs());
    assertEquals("system:databases/reporting", file.paths().get("db-console").parentId());
    assertEquals("zone:general", file.paths().get("python").parentId());
    ImportFile.parse(Files.readString(Path.of("examples/dev-tools.yaml")).replace("@ACCOUNT@", "dev"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "runAs: nobody=>runAs: root",
        "executable: /bin/echo=>executable: echo",
        "{text}=>{unknown}",
        "max: 100,=>maks: 100,",
        ", default: 10 }=>, default: 1000 }",
        "[billing]=>[billling]",
        "variantOf: t,=>variantOf: nobody,",
        "lines: { max: 20 }=>lines: { min: 200 }",
        "text: { type: string, pattern: \"[^;]*\", default=>text: { type: string, required: false, description",
        "runAs: nobody=>runAs: nobody\n    host: example.com",
      })
  void refusesMistakes(String change) {
    String[] parts = change.split("=>", 2);
    String changed = FILE.replace(parts[0], parts[1]);
    assertTrue(!changed.equals(FILE));
    assertThrows(RuntimeException.class, () -> ImportFile.parse(changed));
  }

  private static final String ZONES =
      """
      format: 3
      zones:
        a: { name: Service A, recordingOptional: true, systems: { files: { name: Files }, plain: } }
        b: { systems: { files: { name: Files } } }
      tools:
        - { id: t, zone: a, system: files, recording: off, runAs: me, executable: /bin/echo }
        - { id: u, zone: b, runAs: me, executable: /bin/echo }
        - { id: v, runAs: me, executable: /bin/echo }
      """;

  @Test
  void readsZonesAndSystems() {
    ImportFile file = ImportFile.parse(ZONES);
    assertEquals(new ToolPath("a", "Service A", "files", "Files"), file.paths().get("t"));
    assertEquals(new ToolPath("b", "b", null, null), file.paths().get("u"));
    assertEquals(new ToolPath("general", "General", null, null), file.paths().get("v"));
    assertEquals(
        List.of("a Service A true", "b b false", "general General false"),
        file.zones().stream().map(z -> z.id() + " " + z.name() + " " + z.recordingOptional()).toList());
    assertEquals("plain", file.zones().get(0).systems().get(1).name());
    for (ToolPath path : file.paths().values()) {
      assertEquals(path, ToolPath.of(path.parentId(), path.zoneName(), path.systemName()));
    }

    ImportFile renamed = ImportFile.parse(ZONES.replace("zones:", "zones:\n  general: { name: Everyday }"));
    assertEquals(new ToolPath("general", "Everyday", null, null), renamed.paths().get("v"));
    // The longest there may be: the database has room for it
    assertEquals(136, ToolPath.systemId("z".repeat(64), "s".repeat(64)).length());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "zone: b,                | zone: c,                  | there's no zone c",
        "zone: a, system: files  | zone: a, system: other    | has no system other",
        "zone: b,                | zone: b, system: plain,   | has no system plain",
        "id: v,                  | id: v, system: files,    | zone general has no system files",
        "recordingOptional: true | recordingOptional: false  | it has to be recorded",
        "zone: b,                | zone: b, recording: best_effort, | it has to be recorded",
        "b: { systems            | b: { name: Service A, systems | a zone named Service A is defined twice",
        "b: { systems            | b: { name: General, systems | a zone named General is defined twice",
        "plain: }                | plain: { name: Files } }  | a system named Files is defined twice",
        "b: { systems            | B: { systems              | zone id is missing or not valid",
        "{ files: { name: Files } } } | { a/b: } }            | system id is missing or not valid",
        "name: Service A         | name: 'Service  A'        | single spaces",
        "name: Service A         | name: ''                  | single spaces",
        "name: Service A         | name: \"A\\u200bB\"       | single spaces",
        "name: Service A         | name: \"\\u00a0A\"        | single spaces",
      })
  void refusesZonesThatDontFit(String from, String to, String expected) {
    String changed = ZONES.replace(from, to);
    assertFalse(changed.equals(ZONES));
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"docker://alpine", "docker-archive:/tmp/x.tar", "oci:/tmp/x", "dir:/tmp/x", "--pull=always", "https://x/y", "a b"})
  void refusesImagesThatArentPlainNames(String image) {
    assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(container(image)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"alpine", "localhost/tool:1.2", "docker.io/library/python:3.13-slim", "localhost:5000/a/b_c:v1"})
  void acceptsImageNames(String image) {
    assertEquals(1, ImportFile.parse(container(image)).tools().size());
  }

  private static String container(String image) {
    return "format: 3\ntools: [{ id: c, backend: podman, runAs: nobody, container: { image: '" + image + "' } }]";
  }
}
