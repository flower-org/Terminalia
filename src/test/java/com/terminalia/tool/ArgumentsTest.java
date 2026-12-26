package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Json;
import com.terminalia.db.ToolStore;
import com.terminalia.web.ApiException;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The kinds of arguments, what may be left out, and the command's preview. */
class ArgumentsTest {
  private static final String FILE =
      """
      roles: { limited: {}, free: {} }
      tools:
        - id: t
          runAs: nobody
          executable: /bin/echo
          showCommand: true
          args:
            - install
            - { constant: --internal, hidden: true }
            - { constant: "--key={secret:api-key}" }
            - { flag: --fix, param: fix }
            - { option: --enabled, param: enabled }
            - { option: --lines, param: lines, joined: true }
            - { option: --ratio, param: ratio }
            - { option: --comment, param: comment }
            - { option: --token, param: token }
            - "/logs/{service}.log"
            - { param: package }
          params:
            package: { type: enum, values: [nginx, curl] }
            fix: { type: boolean, default: false }
            enabled: { type: boolean, optional: true }
            lines: { type: integer, min: 0, max: 100, default: 10, optional: true, included: true, suggestions: [10, 50] }
            ratio: { type: number, min: -1, max: 1.50, default: 0.50, optional: true }
            comment: { type: string, optional: true }
            token: { type: string, sensitive: true, optional: true }
            service: { type: enum, values: [billing, orders], default: billing }
      permissions:
        - { role: limited, tool: t, constraints: { fix: [true], ratio: [0.50, 1], enabled: [false] } }
        - { role: free, tool: t, constraints: { package: [nginx] } }
      """;

  @TempDir static Path directory;
  private static Secrets secrets = new Secrets(null);

  @BeforeAll
  static void writeSecret() throws IOException {
    Files.writeString(directory.resolve("api-key"), "hunter2hunter2");
    secrets = new Secrets(directory);
  }

  /** With the permission of that number, or all. */
  private static ToolAccess access(String yaml, int... permissions) {
    ImportFile file = ImportFile.parse(yaml);
    var limits = file.permissions().stream().map(ImportFile.Permission::constraints).toList();
    return new ToolAccess(
        file.tools().get(0), 1,
        permissions.length == 0 ? limits : Arrays.stream(permissions).mapToObj(limits::get).toList());
  }

  private static Map<String, @Nullable Object> given(@Nullable Object... params) {
    Map<String, @Nullable Object> given = new HashMap<>();
    for (int i = 0; i < params.length; i += 2) {
      given.put(String.valueOf(params[i]), params[i + 1]);
    }
    if (!given.containsKey("package")) {
      given.put("package", "nginx");
    }
    return given;
  }

  private static String run(@Nullable Object... params) throws IOException {
    return String.join(" ", CommandResolver.resolve(access(FILE, 1), given(params), secrets).args());
  }

  private static final String START = "install --internal --key=hunter2hunter2 ";
  private static final String END = "/logs/billing.log nginx";

  @Test
  void leavesOutWhatIsntIncluded() throws IOException {
    assertEquals(START + "--lines=10 " + END, run());
    assertEquals(START + END, run("lines", null));
    assertEquals(START + "--lines=0 " + END, run("lines", 0));
    assertEquals(START + "--lines=10 --ratio 0.5 " + END, run("ratio", 0.5));
    // An explicit null can't leave out what isn't optional: it has its default, as before
    assertEquals(START + "--lines=10 " + END, run("service", null, "fix", null));
    assertEquals(400, refused(1, "package", null));
  }

  @Test
  void tellsFlagsFromBooleanValues() throws IOException {
    assertEquals(START + "--fix " + END, run("lines", null, "fix", true));
    assertEquals(START + END, run("lines", null, "fix", false));
    assertEquals(START + "--enabled true " + END, run("lines", null, "enabled", true));
    assertEquals(START + "--enabled false " + END, run("lines", null, "enabled", false));
  }

  @Test
  void keepsEmptyStringsAndBoundaries() throws IOException {
    var args = CommandResolver.resolve(access(FILE, 1), given("lines", null, "comment", ""), secrets).args();
    assertEquals(List.of("--comment", "", "/logs/billing.log", "nginx"), args.subList(3, args.size()));
    args = CommandResolver.resolve(access(FILE, 1), given("lines", null, "comment", "a b 'c' {package}"), secrets).args();
    assertEquals(List.of("--comment", "a b 'c' {package}"), args.subList(3, 5));
  }

  @Test
  void writesNumbersInOneWay() throws IOException {
    assertEquals(START + "--ratio 0 " + END, run("lines", null, "ratio", -0.0));
    assertEquals(START + "--ratio 1 " + END, run("lines", null, "ratio", 1));
    assertEquals(START + "--ratio 0.0000001 " + END, run("lines", null, "ratio", 1e-7));
    assertEquals(400, refused(1, "ratio", 1.51));
    for (String unsupported : List.of("1.0000000000000001", "0.99999999999999999", "1e-350", "1e999999999")) {
      assertEquals(400, refused(1, "ratio", new BigDecimal(unsupported)), unsupported);
    }
    assertEquals(START + "--ratio 0.999999999999999 " + END, run("lines", null, "ratio", new BigDecimal("0.999999999999999000")));
    assertEquals(400, refused(1, "ratio", Double.POSITIVE_INFINITY));
    assertEquals(400, refused(1, "ratio", "0.5"));
    assertEquals(400, refused(1, "ratio", true));
  }

  private static int refused(int permission, @Nullable Object... params) {
    return assertThrows(
            ApiException.class,
            () -> CommandResolver.resolve(access(FILE, permission), given(params), secrets))
        .status()
        .value();
  }

  /** The executable's own default could be anything. */
  @Test
  void whatIsLimitedCantBeLeftOut() throws IOException {
    Object[] allowed = {"fix", true, "ratio", 1, "enabled", false, "package", "curl"};
    CommandResolver.resolve(access(FILE, 0), given(allowed), secrets);
    for (String name : List.of("fix", "ratio", "enabled")) {
      Map<String, @Nullable Object> without = given(allowed);
      without.remove(name);
      assertEquals(403, status(without), name);
      without.put(name, null);
      assertEquals(403, status(without), name);
    }
    assertEquals(403, refused(0, "fix", false, "ratio", 1, "enabled", false));
    // Neither role allows both a curl and no --fix
    assertEquals(
        403,
        assertThrows(
                ApiException.class, () -> CommandResolver.resolve(access(FILE), given("package", "curl"), secrets))
            .status()
            .value());
  }

  private static int status(Map<String, @Nullable Object> given) {
    return assertThrows(ApiException.class, () -> CommandResolver.resolve(access(FILE, 0), given, secrets))
        .status()
        .value();
  }

  /** The import refuses such a name, but an earlier version of it didn't. */
  @Test
  void parametersCantStandInForSecrets() throws IOException {
    Tool tool = access(FILE).tool();
    String stored = Json.write(tool).replace("\"name\":\"comment\"", "\"name\":\"secret:api-key\"")
        .replace("\"param\":\"comment\"", "\"param\":\"secret:api-key\"");
    ToolAccess access = new ToolAccess(ToolStore.tool(stored), 1, List.of(Map.of()));
    assertTrue(access.problems().toString().contains("secret:api-key: the name isn't valid"));
    assertTrue(access(FILE).problems().isEmpty());
    var args = CommandResolver.resolve(access, given(), secrets).args();
    assertFalse(args.contains("--comment"), args.toString());
  }

  /** As if the tool had been changed without its permissions. */
  @Test
  void limitsThatDontSuitTheToolAllowNothing() throws IOException {
    Tool tool = access(FILE).tool();
    for (Map<String, Limit> limits :
        List.of(
            Map.of("renamed", new Limit(List.of("x"), null, null)),
            Map.of("comment", new Limit(null, null, BigDecimal.TEN)))) {
      ToolAccess access = new ToolAccess(tool, 1, List.of(limits));
      assertEquals(1, access.problems().size(), access.problems().toString());
      Map<String, ?> params = given("comment", "x");
      for (Executable use :
          List.<Executable>of(
              () -> CommandResolver.resolve(access, params, secrets),
              () -> CommandResolver.preview(access, params))) {
        assertEquals(403, assertThrows(ApiException.class, use).status().value());
      }
      // Another permission still does
      CommandResolver.preview(new ToolAccess(tool, 1, List.of(limits, Map.of())), params);
    }
  }

  @Test
  void previewsWhatWouldRunWithoutItsSecrets() throws IOException {
    // No secrets there: it would fail if it read one
    var preview = CommandResolver.preview(access(FILE, 1), given("token", "short", "fix", true));
    assertEquals(
        "/bin/echo install --key=**** --fix --lines=10 --token **** /logs/billing.log nginx",
        String.join(" ", preview.command().stream().map(CommandResolver.Shown::text).toList()));
    assertTrue(preview.partial());
    assertEquals(
        List.of("--key=****", "****"),
        preview.command().stream().filter(CommandResolver.Shown::masked).map(CommandResolver.Shown::text).toList());
    assertFalse(preview.toString().contains("internal"));
    ToolAccess shown = access(FILE.replace("hidden: true", "hidden: false"), 1);
    assertFalse(CommandResolver.preview(shown, given()).partial());
    var resolved = CommandResolver.resolve(access(FILE, 1), given("token", "open-sesame"), secrets);
    assertFalse(resolved.maskedArgs().toString().contains("open-sesame"));
    assertEquals("a ****", resolved.masker().mask("a open-sesame"));
    assertThrows(ApiException.class, () -> CommandResolver.preview(access(FILE, 0), given()));
    ToolAccess secretive = access(FILE.replace("showCommand: true", "showCommand: false"));
    assertThrows(ApiException.class, () -> CommandResolver.preview(secretive, given()));
  }

  @Test
  void laysOutTheFormInTheOrderOfTheCommand() {
    assertEquals(
        List.of(true, false, false),
        CommandResolver.layout(access(FILE).tool()).stream().limit(3).map(CommandResolver.Part::executable).toList());
    assertEquals(
        "/bin/echo:null install:null --key=****:null --fix:fix --enabled:enabled --lines:lines --ratio:ratio"
            + " --comment:comment --token:token null:service null:package",
        String.join(
            " ",
            CommandResolver.layout(access(FILE).tool()).stream().map(p -> p.text() + ":" + p.param()).toList()));
  }

  @Test
  void storesToolsAsTheyWere() {
    Tool tool = access(FILE).tool();
    assertEquals(tool, ToolStore.tool(Json.write(tool)));
    // As the version before there were other kinds of arguments stored it
    String old =
        """
        {"id":"read-file","name":"Read","description":null,"backend":"LOCAL","host":null,"runAs":"me",\
        "executable":"/usr/bin/head","args":["-n","{lines}","/etc/{file}"],"env":{},"container":null,"params":[\
        {"name":"file","label":"File","description":null,"type":"ENUM","required":true,"sensitive":false,\
        "defaultValue":null,"min":null,"max":null,"maxLength":null,"pattern":null,"values":["hosts"],\
        "allowLeadingDash":false},{"name":"lines","label":null,"description":null,"type":"INTEGER","required":false,\
        "sensitive":false,"defaultValue":"20","min":1,"max":1000,"maxLength":null,"pattern":null,"values":[],\
        "allowLeadingDash":false}],"recording":"REQUIRED"}""";
    String yaml =
        """
        tools:
          - id: read-file
            name: Read
            runAs: me
            executable: /usr/bin/head
            args: ["-n", "{lines}", "/etc/{file}"]
            params:
              file: { type: enum, label: File, values: [hosts] }
              lines: { type: integer, min: 1, max: 1000, default: 20 }
        """;
    // Equal, so importing it again doesn't make a new version
    assertEquals(ImportFile.parse(yaml).tools().get(0), ToolStore.tool(old));
    Tool grouped = ImportFile.parse(yaml.replace("runAs:", "zone: Service A\n    system: Files\n    runAs:")).tools().get(0);
    assertEquals("Service A Files", grouped.zone() + " " + grouped.system());
    assertEquals(grouped, ToolStore.tool(Json.write(grouped)));
    for (String name : List.of("''", "' A'", "'A '", "\"A\\nB\"", "Service  A", "\"\\u00a0\"", "\"\\u00a0A\"", "\"A\\u2003B\"",
        "\"A\\u200bB\"", "x".repeat(65))) {
      String invalid = yaml.replace("runAs:", "zone: " + name + "\n    runAs:");
      assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(invalid), name);
    }
    assertTrue(Json.write(ToolStore.tool(old)).contains("\"args\":[\"-n\",\"{lines}\",\"/etc/{file}\"]"));
  }

  /** Whatever YAML takes them for. */
  @Test
  void keepsPlainArgumentsAsWritten() {
    var tool =
        ImportFile.parse("tools: [{ id: t, runAs: me, executable: /bin/echo, args: [-n, 5, 1.50, 007, yes, '', \"a b\"] }]")
            .tools()
            .get(0);
    assertEquals(
        List.of("-n", "5", "1.50", "007", "yes", "", "a b"), tool.args().stream().map(Tool.Arg::text).toList());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "{ type: string, optional: true } | { type: string, included: true } | included is for an optional",
        "{ type: string, optional: true } | { type: string, included: false } | included is for an optional",
        "{ type: string, optional: true } | { type: string, optional: true, required: true } | both required and optional",
        "{ type: string, optional: true } | { type: string, required: false } | required or optional",
        "{ flag: --fix, param: fix } | { flag: --fix, param: package } | needs a boolean",
        "{ flag: --fix, param: fix } | { flag: --fix, param: enabled } | can't be optional",
        "{ flag: --fix, param: fix } | { flag: --fix } | must be a constant",
        "{ flag: --fix, param: fix } | { flag: --fix, param: fix, joined: true } | joined is for an option",
        "{ flag: --fix, param: fix } | { flag: --fix, option: --x, param: fix } | must be a constant",
        "{ flag: --fix, param: fix } | { flag: '', param: fix } | name isn't valid",
        "{ flag: --fix, param: fix } | { flag: '{service}', param: fix } | name isn't valid",
        "{ param: package } | { param: packages } | no parameter",
        "{ param: package } | { constant: a, param: package } | must be a constant",
        "{ param: package } | {} | must be a constant",
        "{ param: package } | null | is empty",
        "{ param: package } | { constant: 'a{package}' } | plain text",
        "option: --lines, | option: --lines=, | leave it out",
        "/logs/{service}.log | /logs/{comment}.log | always there",
        "max: 1.50 | max: 1.50e999999999 | at most 15 digits",
        "max: 1.50 | max: 0.99999999999999999 | at most 15 digits",
        "max: 1.50 | max: -1.5 | min is more than max",
        "max: 100 | max: -1 | min is more than max",
        "default: 0.50, | default: 1.0000000000000001, | at most 15 digits",
        "default: 0.50, | default: 1e-350, | at most 15 digits",
        "ratio: [0.50, 1] | ratio: [0.99999999999999999] | at most 15 digits",
        "ratio: [0.50, 1] | ratio: { max: 0.99999999999999999 } | at most 15 digits",
        "ratio: [0.50, 1] | ratio: { min: 1, max: 0.5 } | min is more than max",
        "ratio: [0.50, 1] | ratio: { min: 1.6 } | none of the tool's values",
        "ratio: [0.50, 1] | ratio: { max: -2 } | none of the tool's values",
        "{ option: --comment, param: comment } | { param: comment } | without a name can't be optional",
        "package: { type: | \"secret:package\": { type: | name isn't valid",
        "default: 0.50, | default: '1e0', | must be a number",
        "ratio: [0.50, 1] | ratio: ['0.50'] | must be a number",
        "suggestions: [10, | suggestions: [101, | must be at most",
        "default: 0.50, | default: 0.50, suggestions: [2], | must be at most",
        "type: boolean, optional: true | type: boolean, optional: true, suggestions: [true] | for strings and numbers",
        "sensitive: true, | sensitive: true, suggestions: [open-sesame], | can't have suggestions",
        "max: 100 | max: 100.5 | must be integers",
        "max: 1.50, | | needs min and max",
        "ratio: [0.50, 1] | ratio: [2] | must be at most",
      })
  void refusesContradictions(String from, @Nullable String to, String expected) {
    String changed = FILE.replace(from, to == null ? "" : to);
    assertFalse(changed.equals(FILE));
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"{ param: package, param: package }", "{ param: package, hiden: true }", "{ parameter: package }", "[package]"})
  void refusesUnknownForms(String argument) {
    assertThrows(RuntimeException.class, () -> ImportFile.parse(FILE.replace("{ param: package }", argument)));
  }
}
