package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.TerminaliaProperties;
import com.terminalia.TerminaliaProperties.SanType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** Mistakes in the import file are refused, rather than taken for something that could allow more. */
class ImportFileTest {
  private static final YAMLMapper YAML = new YAMLMapper();

  /** Has each setting there is. */
  private static final String FILE =
      """
      roles:
        support:
          description: Support
          manageTerminals: false
          admin: false
          access:
            - { zone: a, system: s, launch: allow, ownRecordings: replay, othersRecordings: download }
            - { tool: t, launch: allow, limits: { count: { min: 2, max: 5 }, service: [billing] } }
      users:
        - { certIdentity: CN=bob, displayName: Bob, roles: [support], enabled: false }
      zones:
        a: { name: A, recordingOptional: true, ownReplay: false, systems: { s: { name: S } } }
      tools:
        - id: t
          name: T
          description: Test
          zone: a
          system: s
          backend: ssh
          host: db-1
          remoteUser: you
          executable: /bin/echo
          recording: off
          showCommand: true
          explicitLaunch: true
          env: { LEVEL: high }
          args:
            - text
            - { constant: --quiet, hidden: true }
            - { flag: --all, param: all }
            - { option: --count, param: count, joined: true }
            - { param: service }
            - { param: note }
            - { param: password }
          params:
            all: { type: boolean, default: true }
            count:
              { type: integer, label: Count, description: How many, min: 1, max: 9, default: 5, suggestions: [7],
                optional: true, included: true }
            service: { type: enum, values: [billing, orders], required: true }
            note: { type: string, maxLength: 9, pattern: "[a-z-]*", allowLeadingDash: true }
            password: { type: string, sensitive: true }
        - id: p
          backend: podman
          runAs: me
          container:
            image: x
            network: none
            memory: 256m
            pids: 64
            writable: false
            mounts: [{ source: /srv, target: /data, writable: false }]
      """;

  /** Each place in the file: the way to it, of names and numbers. */
  private static void places(JsonNode node, List<Object> path, List<List<Object>> found) {
    if (!path.isEmpty()) {
      found.add(path);
    }
    if (node instanceof ArrayNode array) {
      for (int i = 0; i < array.size(); i++) {
        places(array.get(i), with(path, i), found);
      }
    } else if (node instanceof ObjectNode object) {
      object.properties().forEach(e -> places(e.getValue(), with(path, e.getKey()), found));
    }
  }

  private static List<Object> with(List<Object> path, Object next) {
    List<Object> longer = new ArrayList<>(path);
    longer.add(next);
    return longer;
  }

  private static String withoutValue(List<Object> path) {
    JsonNode tree = YAML.readTree(FILE);
    JsonNode parent = tree;
    for (Object step : path.subList(0, path.size() - 1)) {
      parent = step instanceof Integer i ? parent.get(i) : parent.get((String) step);
    }
    if (path.get(path.size() - 1) instanceof Integer i) {
      ((ArrayNode) parent).setNull(i);
    } else {
      ((ObjectNode) parent).putNull((String) path.get(path.size() - 1));
    }
    return YAML.writeValueAsString(tree);
  }

  @Test
  void nothingMayBeThereWithoutAValue() {
    // As it's written again below, too
    ImportFile.parse(YAML.writeValueAsString(YAML.readTree(FILE)));
    List<List<Object>> places = new ArrayList<>();
    places(YAML.readTree(FILE), List.of(), places);
    assertTrue(places.size() > 90, "" + places.size());
    var allowed = new TreeSet<String>();
    for (List<Object> path : places) {
      try {
        ImportFile.parse(withoutValue(path));
        allowed.add(path.toString());
      } catch (ImportFile.InvalidFileException e) {
        String message = String.valueOf(e.getMessage());
        // These have only their id then. What names their system, or limits, is wrong, not they
        if (!path.equals(List.of("zones", "a"))) {
          assertTrue(message.contains(path.get(path.size() - 1) + (path.get(path.size() - 1) instanceof Integer ? "]" : "")
              + " has no value"), path + ": " + message);
        }
      }
    }
    assertEquals("[[roles, support], [zones, a, systems, s]]", allowed.toString());
    assertDoesNotThrow(() -> ImportFile.parse("zones: { a: }"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "enabled: false | enabled: ''",
        "enabled: false | enabled: 'false'",
        "enabled: false | enabled: 0",
        "sensitive: true | sensitive: 'true'",
        "explicitLaunch: true | explicitLaunch: 'true'",
        "recordingOptional: true | recordingOptional: 1",
        "maxLength: 9 | maxLength: ''",
        "maxLength: 9 | maxLength: 9.5",
        "pids: 64 | pids: 64.5",
        "min: 1, | min: '',",
        "recording: off | recording: ''",
        "recording: off | recording: 0",
        "type: enum | type: 2",
        "pattern: \"[a-z-]*\" | pattern: []",
        "limits: { count: { min: 2, max: 5 }, service: [billing] } | limits: ''",
        "limits: { count: { min: 2, max: 5 }, service: [billing] } | limits: [billing]",
        "count: { min: 2, max: 5 } | count: ''",
        "ownRecordings: replay | ownRecordings: ''",
        "ownRecordings: replay | ownRecordings: true",
        "ownReplay: false | ownReplay: 'false'",
        "system: s, launch | system: [], launch",
        "system: s, launch | system: '', launch",
        "values: [billing, orders] | values: ''",
        "values: [billing, orders] | values: [billing, []]",
        "values: [billing, orders] | values: billing",
        "suggestions: [7] | suggestions: [[]]",
        "default: 5 | default: []",
        "displayName: Bob | displayName: ''",
        "name: T | name: ''",
        "host: db-1 | host: ''",
        "remoteUser: you | remoteUser: ''",
        "executable: /bin/echo | executable: ''",
        "memory: 256m | memory: ''",
        "network: none | network: ''",
      })
  void refusesValuesOfTheWrongKind(String from, String to) {
    String changed = FILE.replace(from, to.replace("\\n", "\n"));
    assertFalse(changed.equals(FILE), from);
    // Only that is wrong
    ImportFile.parse(FILE);
    assertThrows(RuntimeException.class, () -> ImportFile.parse(changed));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "# nothing", "null", "{}", "--- {}", "[]", "text", "zones: {}\n---\nusers: []"})
  void refusesFilesThatArentSettings(String file) {
    assertThrows(RuntimeException.class, () -> ImportFile.parse(file));
  }

  @Test
  void keepsWhatsEmptyOrFalseOnPurpose() {
    ImportFile file =
        ImportFile.parse(
            FILE.replace("- text", "- \"\"").replace("LEVEL: high", "LEVEL: \"\"").replace("[billing, orders]", "[\"\", billing]")
                .replace("maxLength: 9,", "maxLength: 9, default: \"\",").replace("min: 1, max: 9", "min: 0, max: 9"));
    Tool tool = file.tools().get(0);
    assertEquals("", tool.args().get(0).text());
    assertEquals(Map.of("LEVEL", ""), tool.env());
    assertEquals(List.of("", "billing"), tool.params().get(2).values());
    assertEquals("", tool.params().get(3).defaultValue());
    assertEquals(0, Objects.requireNonNull(tool.params().get(1).min()).signum());
    assertFalse(file.users().get(0).enabled());
  }

  /** Jackson would take the first for zone "a", and not say that the second refers to nothing. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "description: Support | description: &a b | zone: a, system | zone: *a, system | an alias (*)",
        "description: Support | description: Helpers | zone: a, system | zone: *a, system | an alias (*)",
        "description: Support | description: &x Support | zone: a, system | zone: a, system | an anchor (&)",
        "roles: [support] | roles: &x [support] | zone: a, system | zone: a, system | an anchor (&)",
        "container: | container: &x | zone: a, system | zone: a, system | an anchor (&)",
        "description: Support | &x description: Support | zone: a, system | zone: a, system | an anchor (&)",
        "enabled: false | enabled: !!str false | zone: a, system | zone: a, system | a tag (!)",
        "roles: [support] | roles: !!set [support] | zone: a, system | zone: a, system | a tag (!)",
      })
  void refusesReferences(String from, String to, String zone, String otherZone, String expected) {
    String changed = FILE.replace(from, to).replace(zone, otherZone);
    assertFalse(changed.equals(FILE), from);
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
    assertTrue(String.valueOf(error.getMessage()).startsWith("line "), error.getMessage());
  }

  @Test
  void takesTheirCharactersInQuotes() {
    ImportFile file = ImportFile.parse(FILE.replace("- text", "- \"*a\"").replace("LEVEL: high", "LEVEL: 'a & b!'"));
    assertEquals("*a", file.tools().get(0).args().get(0).text());
    assertEquals(Map.of("LEVEL", "a & b!"), file.tools().get(0).env());
  }

  private static ImportFile parameter(String type, String value) {
    return ImportFile.parse(
        """
        roles: { r: { access: [{ tool: t, launch: allow, limits: { p: [%s] } }] } }
        tools:
          - { id: t, runAs: me, executable: /bin/echo, args: ["{p}"], params: { p: { type: %s, default: %s } } }
        """
            .formatted(value, type, value));
  }

  /** The limit would otherwise allow another text than the one in the file. */
  @ParameterizedTest
  @ValueSource(
      strings = {"1.50", "9007199254740993.0", "007", "1_000", "0x1F", "0o17", "1e3", "+5", "-0", "True", "2026-12-25"})
  void keepsTextAsItsWritten(String value) {
    for (String written : List.of(value, "\"" + value + "\"")) {
      ImportFile file = parameter("string, allowLeadingDash: true, suggestions: [" + written + "]", written);
      Tool.Param param = file.tools().get(0).params().get(0);
      assertEquals(value, param.defaultValue());
      assertEquals(List.of(value), param.suggestions());
      var limits = Objects.requireNonNull(Objects.requireNonNull(file.permissions().get(0).launch()).limits());
      assertEquals(List.of(value), Objects.requireNonNull(limits.get("p")).values());
    }
    ImportFile file = parameter("enum, values: [" + value + "]", "\"" + value + "\"");
    assertEquals(List.of(value), file.tools().get(0).params().get(0).values());
    Tool tool = ImportFile.parse(FILE.replace("- text", "- " + value).replace("LEVEL: high", "LEVEL: " + value)).tools().get(0);
    assertEquals(value, tool.args().get(0).text());
    assertEquals(Map.of("LEVEL", value), tool.env());
  }

  /** Not a number there could be a limit for. As text, it needs quotes. */
  @ParameterizedTest
  @ValueSource(strings = {".inf", "-.inf", ".nan"})
  void refusesWhatIsntADecimal(String value) {
    assertThrows(RuntimeException.class, () -> parameter("number, min: 0, max: 9", value));
    assertThrows(RuntimeException.class, () -> parameter("string, allowLeadingDash: true", value));
    ImportFile file = parameter("string, allowLeadingDash: true", "\"" + value + "\"");
    assertEquals(value, file.tools().get(0).params().get(0).defaultValue());
  }

  /** Quotes make it text, which isn't a number, or true or false. */
  @ParameterizedTest
  @CsvSource({"boolean, false", "'integer, min: 0, max: 9', 5", "'number, min: 0, max: 9', 0.5"})
  void refusesTextForOtherTypes(String type, String value) {
    parameter(type, value);
    String quoted = "\"" + value + "\"";
    for (String wrong : List.of(quoted, "maybe", "\"\"")) {
      var error = assertThrows(ImportFile.InvalidFileException.class, () -> parameter(type, wrong));
      // Both the default and the limit
      assertEquals(2, String.valueOf(error.getMessage()).lines().count(), error.getMessage());
    }
  }

  /** Where text is needed, quotes aren't. */
  @Test
  void takesNumbersAsTheyreWrittenForText() {
    ImportFile file =
        ImportFile.parse(
            FILE.replace("- text", "- 1.50").replace("LEVEL: high", "LEVEL: 8080").replace("constant: --quiet", "constant: 10")
                .replace("[billing, orders]", "[billing, 15, true]").replace("memory: 256m", "memory: 512"));
    Tool tool = file.tools().get(0);
    assertEquals("1.50", tool.args().get(0).text());
    assertEquals("10", tool.args().get(1).text());
    assertEquals(Map.of("LEVEL", "8080"), tool.env());
    assertEquals(List.of("billing", "15", "true"), tool.params().get(2).values());
    assertEquals("512", Objects.requireNonNull(file.tools().get(1).container()).memory());
  }

  @Test
  void hasTheAdminOfTheSettings() {
    ImportFile file = ImportFile.parse(FILE);
    assertEquals(file, file.withAdmin(null));
    ImportFile with = file.withAdmin("sam@example.com");
    assertEquals(new ImportFile.User("sam@example.com", "sam@example.com", List.of(), true), with.users().get(1));
    assertEquals(2, with.users().size());
    assertEquals(with, with.withAdmin("sam@example.com"));
    assertTrue(with.disabledAdmin().isEmpty());
    // The file disables Bob, which the import only takes if he is already
    assertEquals("CN=bob", file.withAdmin("CN=bob").disabledAdmin().orElseThrow().certIdentity());
    assertEquals(1, file.withAdmin("CN=bob").users().size());
    assertTrue(ImportFile.parse(FILE.replace("manageTerminals: false\n    admin: false", "admin: true")).roles().get(0).admin());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0-87ec6580-4a48-4430-a8dc-7b697df2f592", "13-87ec6580-4a48-4430-a8dc-7b697df2f592",
        "999999999999999999-00000000-0000-0000-0000-000000000000",
      })
  void takesTheRevisionOfAnExport(String revision) {
    assertEquals(revision, ImportFile.parse("revision: " + revision + "\n" + FILE).revision());
    assertEquals(null, ImportFile.parse(FILE).revision());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"\"", "13", "\"13\"", "13-", "-87ec6580-4a48-4430-a8dc-7b697df2f592", "013-87ec6580-4a48-4430-a8dc-7b697df2f592",
        "13-87EC6580-4A48-4430-A8DC-7B697DF2F592", "13-87ec6580-4a48-4430-a8dc-7b697df2f59", "13 87ec6580-4a48-4430-a8dc-7b697df2f592",
        "1000000000000000000-87ec6580-4a48-4430-a8dc-7b697df2f592", "[13]", "null", "\"13-87ec6580-4a48-4430-a8dc-7b697df2f592 \"",
        "~", "Null", "NULL", "", "!!null ''",
      })
  void refusesRevisionsThatArentAnExports(String revision) {
    assertThrows(RuntimeException.class, () -> ImportFile.parse("revision: " + revision + "\n" + FILE));
  }

  @Test
  void keepsWhatsRetired() {
    ImportFile file =
        ImportFile.parse(
            FILE.replace("systems: { s: { name: S } }", "systems: { s: { name: S, retired: true } }")
                .replace("  - id: t\n", "  - id: t\n    retired: true\n")
                .replace("recordingOptional: true", "recordingOptional: false"));
    assertTrue(file.zones().get(0).systems().get(0).retired());
    assertFalse(file.zones().get(0).retired());
    assertEquals(java.util.Set.of("t"), file.retired());
    assertEquals(
        java.util.Set.of(),
        ImportFile.parse(FILE.replace("  - id: t\n", "  - id: t\n    retired: false\n")).retired());
  }

  /** What's in something retired can't be used either. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "{ s: { name: S } } | { s: { name: S, retired: true } } | system s is retired, so the tool must be as well",
        "ownReplay: false, | ownReplay: false, retired: true, | zone a: system s: the zone is retired",
        "{ s: { name: S } } | { s: { name: S, retired: false } }, retired: true | zone a is retired, so the tool must",
      })
  void refusesWhatsInUseInWhatsRetired(String from, String to, String expected) {
    String changed = FILE.replace(from, to);
    assertFalse(changed.equals(FILE), from);
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(changed));
    assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
  }

  /** The database ignores spaces at the end, so such a user would keep the one without them out. */
  @ParameterizedTest
  @ValueSource(strings = {"sam@example.com ", " sam@example.com", "sam@example.com\t", "sam@example.com\n", " "})
  void refusesIdentitiesWithSpacesAround(String identity) {
    String yaml = FILE.replace("certIdentity: CN=bob", "certIdentity: " + quoted(identity));
    var refused = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(yaml));
    assertTrue(String.valueOf(refused.getMessage()).contains("certIdentity"), refused.getMessage());
    var setting = assertThrows(IllegalArgumentException.class, () -> new TerminaliaProperties.Identity(SanType.EMAIL, identity));
    assertTrue(String.valueOf(setting.getMessage()).startsWith("terminalia.identity.admin"), setting.getMessage());
  }

  /** Counted as the database does: an emoji is one character there, and two in Java. */
  @ParameterizedTest
  @ValueSource(strings = {"x", "😀"})
  void identitiesCanBeLongerThanNames(String character) {
    for (int length : List.of(255, 256, 512)) {
      String identity = character.repeat(length);
      String name = length == 255 ? identity : character.repeat(254) + "…";
      assertEquals(identity, new TerminaliaProperties.Identity(SanType.EMAIL, identity).admin());
      assertEquals(
          new ImportFile.User(identity, name, List.of(), true),
          ImportFile.parse(FILE).withAdmin(identity).users().get(1));
      // The parser can fail on an emoji at the end of its buffer
      if (character.equals("x")) {
        ImportFile.User listed =
            ImportFile.parse(FILE.replace("CN=bob, displayName: Bob", identity)).users().get(0);
        assertEquals(new ImportFile.User(identity, name, List.of("support"), false), listed);
      }
    }
    String tooLong = character.repeat(513);
    assertThrows(IllegalArgumentException.class, () -> new TerminaliaProperties.Identity(SanType.EMAIL, tooLong));
  }

  @Test
  void refusesWhatIsTooLongForTheDatabase() {
    for (String yaml :
        List.of(
            FILE.replace("CN=bob", "x".repeat(513)), FILE.replace("displayName: Bob", "displayName: " + "x".repeat(256)))) {
      var refused = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(yaml));
      assertTrue(String.valueOf(refused.getMessage()).contains("has more than"), refused.getMessage());
    }
    // Set, but to nothing
    assertNull(new TerminaliaProperties.Identity(SanType.EMAIL, "").admin());
  }

  private static String quoted(String text) {
    return '"' + text.replace("\t", "\\t").replace("\n", "\\n") + '"';
  }

  /** What has the errors, without what they say, for messages that mustn't quote the file. */
  @Test
  void saysWhichItemsHaveErrors() {
    String yaml =
        """
        roles:
          ops: { access: [{ zone: nowhere, launch: allow }] }
        users:
          - { certIdentity: CN=bob, displayName: "", roles: [ops] }
          - { certIdentity: CN=bob }
        zones:
          z: { name: Z, systems: { s: { name: "  S" } } }
        tools:
          - id: t
            runAs: me
            executable: /bin/echo
            args: ["dummy-value-{word}"]
            params: { word: { type: string, optional: true } }
          - { id: fine, runAs: me, executable: /bin/true }
        """;
    var error = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(yaml));
    assertTrue(error.getMessage().contains("dummy-value-{word}"), error.getMessage());
    assertEquals(
        List.of(
            new ImportFile.Location("user", "CN=bob"), ImportFile.Location.FILE, new ImportFile.Location("zone", "z"),
            new ImportFile.Location("tool", "t"), new ImportFile.Location("role", "ops")),
        error.locations());
    assertFalse(error.locations().toString().contains("dummy-value"), error.locations().toString());
    assertTrue(
        assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse("a: [")).locations().isEmpty());
  }
}
