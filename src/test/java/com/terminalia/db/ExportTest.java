package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.Configuration.Revision;
import com.terminalia.tool.ImportFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** An export, imported again just as it is, changes nothing. What can't be written so isn't written at all. */
class ExportTest {
  private static final Revision REVISION = new Revision(13, "87ec6580-4a48-4430-a8dc-7b697df2f592");

  /** Every kind of setting, of every type. */
  private static final String FILE =
      """
      format: 3
      roles:
        support:
          description: Support
          reviewer: true
        operators: { manageTerminals: true, admin: true }
        empty:
      users:
        - { certIdentity: CN=bob, displayName: Bob, roles: [support, operators], enabled: false }
        - { certIdentity: sam@example.com, displayName: Sam }
      zones:
        a:
          { name: A, recordingOptional: true,
            launch: { roles: { rules: { support: allow } }, users: { rules: { sam@example.com: allow } } },
            systems: { s: { name: S, launch: { roles: { rules: { support: deny } } } }, b5: { name: Recovery } } }
        general: { name: Everyday }
      tools:
        - id: t
          name: T
          description: Test
          zone: a
          system: s
          backend: ssh
          host: db-1:2222
          remoteUser: you
          executable: /bin/echo
          recording: off
          showCommand: true
          launch: { all: deny, roles: { mode: replace, rules: { support: deny } }, users: { mode: replace } }
          env: { LEVEL: high, TOKEN: "{secret:demo-token}" }
          args:
            - "text {service}"
            - "{secret:demo-token}"
            - { constant: --quiet, hidden: true }
            - { option: --count, param: count, joined: true }
            - { option: --ratio, param: ratio }
            - { param: note, hidden: true }
            - { param: password }
            - { param: big }
          params:
            count:
              { type: integer, label: Count, description: How many, min: 1, max: 9, default: 5, suggestions: [7, 3],
                optional: true, included: true }
            ratio: { type: number, min: 0.000001, max: 123456789.012345, default: 2.5, suggestions: [1, 0.5], optional: true }
            service: { type: enum, values: [billing, orders, "5", "yes"], required: true }
            note: { type: string, maxLength: 9, pattern: "[a-z-]*", allowLeadingDash: true, default: "" }
            password: { type: string, sensitive: true }
            big: { type: integer, min: -9223372036854775808, max: 9223372036854775807, required: false, default: 0 }
        - id: t-support
          name: T (support)
          description: Test
          zone: a
          system: s
          variantOf: t
          limits: { count: { min: 2, max: 5 }, service: [billing], ratio: [0.000001, 2.5] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - id: flags
          zone: a
          runAs: me
          executable: /bin/true
          recording: best_effort
          args: [{ flag: --all, param: all }]
          params: { all: { type: boolean, default: false } }
          launch: { roles: { rules: { support: deny } }, users: { rules: { CN=bob: allow } } }
        - id: flags-support
          name: flags (support)
          zone: a
          variantOf: flags
          limits: { all: [true] }
          launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: restore, zone: a, system: b5, runAs: me, executable: /opt/restore, launch: { users: { rules: { sam@example.com: deny, CN=bob: deny } } } }
        - id: p
          backend: podman
          launch: { all: deny, roles: { mode: replace }, users: { mode: replace } }
          runAs: me
          container:
            image: registry.example.com:5000/tools/x:1.2
            network: none
            memory: 256m
            pids: 64
            writable: true
            mounts: [{ source: /srv, target: /data, writable: true }, { source: /etc/x, target: /x }]
      """;

  /** As an import stores the file. */
  private static Snapshot stored(String yaml) {
    return Snapshot.EMPTY.replacedBy(ImportFile.parse(yaml));
  }

  /** Exported, and that exported again, it's the same. */
  private static String exported(Snapshot snapshot) {
    String yaml = Export.yaml(snapshot, REVISION);
    ImportFile file = ImportFile.parse(yaml);
    assertEquals(REVISION.toString(), file.revision());
    assertEquals(yaml, Export.yaml(snapshot.replacedBy(file), REVISION));
    return yaml;
  }

  /** Users' launch rules by scope, each by the user's identity: user IDs are made anew by each import. */
  private static Map<String, Map<String, String>> usersRules(Snapshot snapshot) {
    Map<String, String> identities = new TreeMap<>();
    snapshot.users().values().forEach(user -> identities.put(user.id(), user.certIdentity()));
    Map<String, Map<String, String>> rules = new TreeMap<>();
    snapshot.launch().forEach((scope, launch) -> {
      Map<String, String> byIdentity = new TreeMap<>();
      launch.users().forEach((user, decision) -> byIdentity.put(identities.get(user), decision));
      if (!byIdentity.isEmpty()) rules.put(scope, byIdentity);
    });
    return rules;
  }

  private static String without(String yaml, String regex) {
    String changed = yaml.replaceAll(regex, "");
    assertFalse(changed.equals(yaml), regex);
    return changed;
  }

  @Test
  void writesEverythingSoThatTheImportStoresItAsItIs() {
    String yaml = exported(stored(FILE));
    assertTrue(yaml.startsWith("format: 3\nrevision: 13-87ec6580-4a48-4430-a8dc-7b697df2f592\nzones:\n"), yaml);
    for (String expected :
        List.of(
            "certIdentity: CN=bob", "enabled: false", "remoteUser: you", "hidden: true", "joined: true",
            "min: -9223372036854775808", "- 0.000001", "max: 123456789.012345", "network: none", "- \"5\"",
            "manageTerminals: true", "empty: {}", "recording: best_effort", "variantOf: t", "variantOf: flags",
            "all: deny", "mode: replace", "reviewer: true")) {
      assertTrue(yaml.contains(expected), expected + " in\n" + yaml);
    }
    // Users' rules, Allow and Deny, on a zone and on tools, of a disabled user too: as the file has them
    Map<String, Map<String, String>> users = usersRules(stored(yaml));
    assertEquals(usersRules(stored(FILE)), users);
    assertEquals(
        Map.of(
            "zone:a", Map.of("sam@example.com", "ALLOW"),
            "tool:flags", Map.of("CN=bob", "ALLOW"),
            "tool:restore", Map.of("sam@example.com", "DENY", "CN=bob", "DENY")),
        users);
  }

  /** Only the references, which aren't resolved. Credentials written into a definition are, though: it says so. */
  @Test
  void writesSecretsAsTheyreReferredTo() {
    String yaml = exported(stored(FILE));
    assertTrue(yaml.contains("TOKEN: \"{secret:demo-token}\""), yaml);
    assertTrue(yaml.contains("- \"{secret:demo-token}\""), yaml);
  }

  /** Users only see names, and anything may be in them. Some would be taken for something else if they weren't quoted. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "true", "yes", "No", "on", "null", "~", "5", "1e3", "0x1F", "0o17", ".inf", "-x", "- x", "a: b", "a #b", "#c",
        "*a", "&a", "!t", "@x", "`x", "%x", "{x}", "[x]", "|x", ">x", "'x'", "\"x\"", "x\\\\y", "é 😀", "x ", " x",
        "a\\tb", "2026-12-26", "12:30", "=", "<<", "?x", ",x", "x,"
      })
  void keepsTextAsItIs(String text) {
    // In YAML's double quotes, where a backslash escapes what follows
    String quoted = "\"" + text.replace("\"", "\\\"") + "\"";
    // What isn't a placeholder of the tool's, or a name users would mistake for another
    boolean plain = !text.contains("{");
    boolean name = text.equals(text.strip()) && !text.contains("\\t");
    String yaml =
        FILE.replace("displayName: Sam", "displayName: " + quoted)
            .replace("description: Test", "description: " + quoted)
            .replace("LEVEL: high", "LEVEL: " + (plain ? quoted : "high"))
            .replace("- \"text {service}\"", plain ? "- " + quoted + "\n      - \"{service}\"" : "- \"text {service}\"")
            .replace("name: Recovery", "name: " + (name ? quoted : "Recovery"));
    exported(stored(yaml));
  }

  /**
   * Characters of more than 16 bits are two chars in Java. The YAML parser reads 1024 at a time, and once failed when a
   * pair began at the end of what it had read.
   */
  @ParameterizedTest
  @ValueSource(ints = {256, 400, 511, 512})
  void keepsLongIdentitiesOfCharactersOutsideTheBasicPlane(int length) {
    String identity = "spiffe://" + "😀".repeat(length - 9);
    for (int shift = 0; shift < 4; shift++) {
      // Moved by what's before it, across where the parser stops reading
      String yaml =
          FILE.replace("sam@example.com", "\"" + identity + "\"")
              .replace("displayName: Bob", "displayName: " + "B".repeat(shift + 1));
      exported(stored(yaml));
    }
  }

  /**
   * Breaks lines for YAML, or are invisible: what an import takes, the export writes so that it's read back as it is.
   * Names of zones and systems don't take them.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\\u0085Alex", "Al\\u0085ex", "\\u2028Alex", "Al\\u2029ex", "Al\\u00A0ex", "Al\\uFEFFex",
      "Al\\u200Bex", "Al\\u007Fex", "Al\\u0080ex", "Al\\u009Fex", "Al\\uE000ex", "Al\\uFFFDex", "Al\\U0001F600ex"})
  void keepsCharactersThatYamlTreatsSpecially(String escaped) {
    // In YAML's double quotes, where they're escaped
    String yaml =
        FILE.replace("displayName: Sam", "displayName: \"" + escaped + "\"")
            .replace("description: Test", "description: \"" + escaped + "\"");
    Snapshot stored = stored(yaml);
    String exported = exported(stored);
    assertEquals(List.of(), Configuration.changes(stored.items(), stored.replacedBy(ImportFile.parse(exported)).items()));
  }

  /** And keeps the rules of those that are, which the file lists for them then. */
  @Test
  void writesWhatsRetired() {
    Snapshot stored = stored(FILE);
    // Without the tool and its exception, with the system it's in
    Snapshot omitted =
        stored.replacedBy(
            ImportFile.parse(
                without(without(FILE, "(?m)^.*id: restore.*\n"), ", b5: \\{ name: Recovery \\}")));
    assertEquals(1, omitted.scopes().get("tool:restore").retired());
    String yaml = exported(omitted);
    assertTrue(yaml.contains("      b5:\n        name: Recovery\n        retired: true\n"), yaml);
    assertTrue(yaml.contains("  system: b5\n  retired: true\n"), yaml);
    Snapshot dropped = omitted;
    String droppedYaml = yaml;

    // Left out once more, it's still retired, and nothing else changes
    assertEquals(
        List.of(),
        Configuration.changes(
            dropped.items(),
            dropped.replacedBy(ImportFile.parse(without(droppedYaml, "(?m)^- id: restore\n(  .*\n)*"))).items()));
  }

  /** A retired tool needn't suit its zone's policy, which may have become stricter: only once it's back. */
  @Test
  void writesRetiredToolsThatNoLongerSuitTheirZone() {
    String flagsOut = without(FILE, "(?m)^  - id: flags-support\n(    .*\n)*");
    String lines = "(?m)^  - id: flags\n(    .*\n)*";
    Snapshot retired = stored(FILE).replacedBy(ImportFile.parse(without(flagsOut, lines)));
    String yaml = exported(retired);
    // With its variant, which is derived from it
    String tOut = without(without(yaml, "(?m)^- id: t-support\n(  .*\n)*"), "(?m)^- id: t\n(  .*\n)*");
    String stricter = tOut.replace("recordingOptional: true", "recordingOptional: false");
    assertFalse(stricter.equals(tOut));
    // Only flags is still in zone a, and it's retired
    Snapshot strict = retired.replacedBy(ImportFile.parse(stricter));
    exported(strict);
    String back = Export.yaml(strict, REVISION).replace("  zone: a\n  retired: true\n", "  zone: a\n");
    var refused = assertThrows(ImportFile.InvalidFileException.class, () -> ImportFile.parse(back));
    assertTrue(refused.getMessage().contains("tool flags: it has to be recorded"), refused.getMessage());
  }

  private static Snapshot with(
      Snapshot s, Map<String, Snapshot.User> users, Map<String, Snapshot.Role> roles, Map<String, Snapshot.Scope> scopes,
      Map<String, Snapshot.StoredTool> tools) {
    return new Snapshot(users, roles, scopes, tools, s.latestVersions(), s.launch(), s.variants());
  }

  private static void assertDamaged(Snapshot damaged, String expected) {
    var error = assertThrows(Export.DamagedException.class, () -> Export.yaml(damaged, REVISION));
    assertTrue(error.getMessage().contains(expected), error.getMessage());
  }

  @Test
  void writesNothingIfSomethingIsDamaged() {
    Snapshot s = stored(FILE);
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(s.tools());
    tools.put("p", new Snapshot.StoredTool("p", "tool:p", 1, "nonsense"));
    assertDamaged(with(s, s.users(), s.roles(), s.scopes(), tools), "tool p: its definition can't be read");
    tools = new TreeMap<>(s.tools());
    tools.put("p", new Snapshot.StoredTool("p", "tool:t", 1, s.tools().get("p").definition()));
    assertDamaged(with(s, s.users(), s.roles(), s.scopes(), tools), "tool tool:p");

    Map<String, Snapshot.User> users = new TreeMap<>(s.users());
    Snapshot.User sam = users.get("sam@example.com");
    users.put(sam.certIdentity(), new Snapshot.User(sam.id(), sam.certIdentity(), "Sam", 2, sam.roles()));
    assertDamaged(with(s, users, s.roles(), s.scopes(), s.tools()), "sam@example.com: enabled is 2");

    Map<String, Snapshot.Scope> scopes = new TreeMap<>(s.scopes());
    scopes.put("zone:a", new Snapshot.Scope("zone:a", "ZONE", null, "A", 0, null));
    assertDamaged(with(s, s.users(), s.roles(), scopes, s.tools()), "zone zone:a: recordingOptional is null");

    // A reviewer flag that's neither on nor off
    Map<String, Snapshot.Role> roles = new TreeMap<>(s.roles());
    Snapshot.Role support = roles.get("support");
    roles.put("support", new Snapshot.Role("support", support.description(), support.manageTerminals(), support.admin(), 2));
    assertDamaged(with(s, s.users(), roles, s.scopes(), s.tools()), "role support: reviewer is 2");
    // Launch rules that aren't as an import writes them
    for (String[] change :
        new String[][] {
          {"all", "MAYBE", "launch: all is MAYBE"},
          {"role", "nobody", "launch: roles: nobody isn't stored"},
          {"user", "999", "launch: users: 999 isn't stored"},
          {"replace", "2", "launch: roles: replace is 2"},
          {"nothing", "", "its launch rules change nothing"},
        }) {
      Map<String, Snapshot.Launch> launch = new TreeMap<>(s.launch());
      Snapshot.Launch was = launch.get("tool:t");
      launch.put(
          "tool:t",
          switch (change[0]) {
            case "all" -> new Snapshot.Launch(change[1], was.rolesReplace(), was.roles(), was.usersReplace(), was.users());
            case "role" -> new Snapshot.Launch(was.all(), was.rolesReplace(), Map.of(change[1], "ALLOW"), was.usersReplace(), was.users());
            case "user" -> new Snapshot.Launch(was.all(), was.rolesReplace(), was.roles(), was.usersReplace(), Map.of(change[1], "DENY"));
            case "replace" -> new Snapshot.Launch(was.all(), Integer.parseInt(change[1]), was.roles(), was.usersReplace(), was.users());
            default -> new Snapshot.Launch(null, 0, Map.of(), 0, Map.of());
          });
      Snapshot damaged =
          new Snapshot(s.users(), s.roles(), s.scopes(), s.tools(), s.latestVersions(), launch, s.variants());
      assertDamaged(damaged, change[2]);
    }
    // A variant whose base isn't there to derive it from
    Map<String, Snapshot.Variant> variants = new TreeMap<>(s.variants());
    variants.put("t-support", new Snapshot.Variant("restore"));
    assertDamaged(
        new Snapshot(s.users(), s.roles(), s.scopes(), s.tools(), s.latestVersions(), s.launch(), variants),
        "tool t-support");
    assertThrows(Export.DamagedException.class, () -> Export.yaml(s, new Revision(0, REVISION.id())));
  }

  /** A zone, system or tool that isn't of one of those kinds would be left out, and stay retired as it is. */
  @Test
  void writesNothingIfAScopeIsntOfAKindItKnows() {
    Snapshot s = stored(FILE);
    for (String[] scope :
        new String[][] {
          {"zone:z", "OTHER", "zone:z is of the kind OTHER, which isn't a zone, a system or a tool"},
          {"zone:z", "zone", "zone:z is of the kind zone"},
          {"system:a/x", "ZONE", "system:a/x isn't the id of a zone"},
          {"zone:x", "SYSTEM", "zone:x isn't the id of a system"},
          {"system:a", "SYSTEM", "system:a isn't the id of a system"},
          {"zone:t", "TOOL", "zone:t isn't the id of a tool"},
        }) {
      Map<String, Snapshot.Scope> scopes = new TreeMap<>(s.scopes());
      String parent = scope[1].equals("ZONE") || scope[1].equals("OTHER") ? null : "zone:a";
      scopes.put(scope[0], new Snapshot.Scope(scope[0], scope[1], parent, "Z", 1, 0));
      assertDamaged(with(s, s.users(), s.roles(), scopes, s.tools()), scope[2]);
    }
    // Nor one in a zone
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(s.scopes());
    scopes.put("zone:z", new Snapshot.Scope("zone:z", "ZONE", "zone:a", "Z", 1, 0));
    assertDamaged(with(s, s.users(), s.roles(), scopes, s.tools()), "zone:z isn't the id of a zone");
  }

  /** What's written is read back, and compared with what's stored, whatever the import would make of it. */
  @Test
  void writesNothingThatIsntJustWhatsStored() {
    Snapshot s = stored(FILE);
    Map<String, Snapshot.User> users = new TreeMap<>(s.users());
    Snapshot.User sam = users.remove("sam@example.com");
    users.put("sam@example.org", sam);
    var error =
        assertThrows(
            Export.DamagedException.class,
            () -> Export.yaml(with(s, users, s.roles(), s.scopes(), s.tools()), REVISION));
    assertTrue(error.getMessage().contains("user sam@example.org is stored, but wouldn't be written"), error.getMessage());
    assertTrue(error.getMessage().contains("user sam@example.com would be written, but isn't stored"), error.getMessage());
  }

  private static Snapshot withDefinition(Snapshot s, String tool, String definition) {
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(s.tools());
    Snapshot.StoredTool stored = tools.get(tool);
    tools.put(tool, new Snapshot.StoredTool(tool, stored.scope(), stored.version(), definition));
    return with(s, s.users(), s.roles(), s.scopes(), tools);
  }

  /** Launching ignores them, but an export would leave them out, and so change the definition. */
  @Test
  void writesNothingIfADefinitionHasFieldsTwiceOrThatAToolDoesntHave() {
    Snapshot s = stored(FILE);
    String definition = s.tools().get("t").definition();
    assertTrue(definition.startsWith("{"), definition);
    for (String added : List.of("\"name\":\"Other\",", "\"bogus\":1,", "\"id\":\"t\",")) {
      String damaged = "{" + added + definition.substring(1);
      ToolStore.tool(damaged);
      assertDamaged(withDefinition(s, "t", damaged), "tool t: its definition can't be read");
    }
    // What each parameter says of its type isn't read back, but it's written: false for a number isn't as it would be
    exported(withDefinition(s, "t", definition));
    assertDamaged(
        withDefinition(s, "t", definition.replace("\"numeric\":true", "\"numeric\":false")),
        "tool t: its definition can't be read");
  }

  /**
   * A value of another type than the field's, which launching would take for something: a number for the choice it is in
   * the list, null for false, text for a number. The export would write what it was taken for.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "t|\"backend\":\"SSH\"|\"backend\":2",
        "flags|\"backend\":\"LOCAL\"|\"backend\":0",
        "t|\"recording\":\"OFF\"|\"recording\":0",
        "t|\"type\":\"INTEGER\"|\"type\":4",
        "t|\"showCommand\":true|\"showCommand\":null",
        "flags|\"showCommand\":false|\"showCommand\":null",
        "t|\"showCommand\":true|\"showCommand\":1",
        "t|\"showCommand\":true|\"showCommand\":\"true\"",
        "t|\"sensitive\":true|\"sensitive\":null",
        "t|\"name\":\"T\"|\"name\":5",
        "t|\"name\":\"T\"|\"name\":true",
        "t|\"name\":\"T\"|\"name\":null",
        "t|\"name\":\"T\",|''",
        "t|\"runAs\":\"you\"|\"runAs\":null",
        "p|\"image\":\"registry.example.com:5000/tools/x:1.2\"|\"image\":null",
        "t|\"maxLength\":9|\"maxLength\":\"9\"",
        "t|\"maxLength\":9|\"maxLength\":9.0",
        "t|\"min\":1|\"min\":\"1\"",
        "p|\"pids\":64|\"pids\":\"64\"",
        "p|\"writable\":true|\"writable\":null",
        "t|\"defaultValue\":\"5\"|\"defaultValue\":5",
      })
  void writesNothingIfADefinitionHasAValueOfAnotherType(String tool, String field, String damaged) {
    Snapshot s = stored(FILE);
    String definition = s.tools().get(tool).definition();
    assertTrue(definition.contains(field), definition);
    String changed = definition.replaceFirst(java.util.regex.Pattern.quote(field), damaged);
    assertDamaged(withDefinition(s, tool, changed), "tool " + tool + ": its definition can't be read");
  }

  /** Stored by an earlier version, which didn't have them: they're off, or empty. */
  @ParameterizedTest
  @ValueSource(strings = {"\"showCommand\":false", "\"allowLeadingDash\":false", "\"suggestions\":[]", "\"sensitive\":false"})
  void writesDefinitionsWithoutFieldsThatAreNew(String field) {
    Snapshot s = stored(FILE);
    String definition = s.tools().get("flags").definition();
    assertTrue(definition.contains(field), definition);
    String without = definition.contains("," + field) ? definition.replace("," + field, "") : definition.replace(field + ",", "");
    assertFalse(without.contains(field), without);
    exported(withDefinition(s, "flags", without));
  }

  /** What the import says is wrong can quote what's in the definition, such as credentials written into an argument. */
  @Test
  void saysWhatsDamagedWithoutItsValues() {
    String secret = "dummy-value-{service}";
    Snapshot s = stored(FILE.replace("- \"text {service}\"", "- \"" + secret + "\""));
    String definition = s.tools().get("t").definition();
    String optional =
        definition.replaceFirst(
            "(\"name\":\"service\"[^}]*\"optional\":)false", "$1true");
    assertFalse(optional.equals(definition), definition);
    var error = assertThrows(Export.DamagedException.class, () -> Export.yaml(withDefinition(s, "t", optional), REVISION));
    assertTrue(error.getMessage().contains("an import would refuse these as they're stored: tool t."), error.getMessage());
    assertFalse(error.getMessage().contains("dummy-value"), error.getMessage());
    assertFalse(error.getMessage().contains("{service}"), error.getMessage());
  }
}
