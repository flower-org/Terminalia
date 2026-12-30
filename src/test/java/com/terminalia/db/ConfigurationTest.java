package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.ImportFile;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** What an import changes, and what the history says about it. */
class ConfigurationTest {
  private static final String FILE =
      """
      format: 3
      roles:
        support:
          description: Helps
          reviewer: true
        admin: { admin: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
        - { certIdentity: sam@example.com, displayName: Sam, roles: [admin, support] }
      zones:
        a: { name: Zone A, launch: { roles: { rules: { support: allow } } }, systems: { a3: { name: Recovery } } }
      tools:
        - id: verify
          zone: a
          system: a3
          runAs: ops
          executable: /bin/echo
          args: ["--password=hunter2", "{database}", "{count}"]
          env: { TOKEN: env-secret, OTHER: other-secret }
          params:
            database: { type: enum, values: [reporting-db, production-db] }
            count: { type: integer, min: 1, max: 9, default: 3 }
        - id: check
          zone: a
          runAs: ops
          executable: /bin/printf
          args: ["{database}", "{count}"]
          params:
            database: { type: enum, values: [reporting-db, production-db] }
            count: { type: integer, min: 1, max: 9, default: 2 }
        - { id: check-reporting, zone: a, variantOf: check, limits: { database: [reporting-db], count: { min: 1, max: 4 } } }
        - { id: plain, runAs: ops, executable: /bin/true }
      """;

  private static final Snapshot STORED = Snapshot.EMPTY.replacedBy(ImportFile.parse(FILE));

  /** Its details by kind and id, but for users their identity. */
  private static Map<String, String> changes(Snapshot before, Snapshot after) {
    Map<String, String> users = new TreeMap<>();
    after.users().forEach((identity, user) -> users.put(user.id(), identity));
    Map<String, String> found = new TreeMap<>();
    for (Configuration.Change change : Configuration.changes(before.items(), after.items())) {
      String id = change.item().id();
      found.put(change.item().kind() + " " + users.getOrDefault(id, id), change.details());
    }
    return found;
  }

  private static Map<String, String> imported(String yaml) {
    return changes(STORED, STORED.replacedBy(ImportFile.parse(yaml)));
  }

  private static String without(String line) {
    String changed = FILE.replaceAll("(?m)^.*" + line + ".*\n", "");
    assertFalse(changed.equals(FILE), line);
    return changed;
  }

  private static String with(String from, String to) {
    assertTrue(FILE.contains(from), from);
    return FILE.replace(from, to);
  }

  @Test
  void listsEverythingThatsNew() {
    Map<String, String> found = changes(Snapshot.EMPTY, STORED);
    assertEquals(
        List.of(
            "ROLE admin", "ROLE support", "SYSTEM system:a/a3", "TOOL tool:check", "TOOL tool:check-reporting",
            "TOOL tool:plain", "TOOL tool:verify",
            "USER bob@example.com", "USER sam@example.com", "ZONE zone:a", "ZONE zone:general"),
        List.copyOf(found.keySet()));
    assertTrue(found.get("TOOL tool:verify").contains("\"version\":{\"after\":1}"), found.toString());
    for (String secret : List.of("hunter2", "secret", "reporting-db", "production-db")) {
      assertFalse(found.toString().contains(secret), secret);
    }
  }

  /** However it's written. */
  @Test
  void findsNoChangeInTheSameConfiguration() {
    assertEquals(Map.of(), imported(FILE));
    assertEquals(
        Map.of(),
        imported(
            FILE.replace("{ TOKEN: env-secret, OTHER: other-secret }", "{ OTHER: other-secret, TOKEN: env-secret }")
                .replace("{ database: [reporting-db], count: { min: 1, max: 4 } }",
                    "{ count: { max: 4, min: 1 }, database: [reporting-db] }")
                .replace("roles: [admin, support]", "roles: [support, admin]")
                .replace("- { id: plain,", "- { name: plain, id: plain,")));
  }

  @Test
  void aFileMayHaveOnlyUsers() {
    ImportFile file = ImportFile.parse("format: 3\nusers: [{ certIdentity: sam@example.com, displayName: Sam }]");
    assertEquals(
        List.of("USER sam@example.com", "ZONE zone:general"),
        List.copyOf(changes(Snapshot.EMPTY, Snapshot.EMPTY.replacedBy(file)).keySet()));
  }

  @Test
  void saysWhatHasChanged() {
    assertEquals(
        Map.of("USER bob@example.com", "{\"displayName\":{\"before\":\"Bob\",\"after\":\"Robert\"}}"),
        imported(with("displayName: Bob", "displayName: Robert")));
    assertEquals(
        Map.of("USER bob@example.com", "{\"roles\":{\"before\":[\"support\"],\"after\":[\"admin\",\"support\"]}}"),
        imported(with("displayName: Bob, roles: [support]", "displayName: Bob, roles: [support, admin]")));
    assertEquals(
        Map.of("ROLE support", "{\"reviewer\":{\"before\":true,\"after\":false}}"),
        imported(with("reviewer: true", "reviewer: false")));
    Map<String, String> denied = imported(with("support: allow", "support: deny"));
    assertEquals(List.of("ZONE zone:a"), List.copyOf(denied.keySet()));
    assertTrue(
        denied.get("ZONE zone:a").contains("\"support\":{\"before\":\"ALLOW\",\"after\":\"DENY\"}"), denied.toString());
    assertEquals(
        Map.of("SYSTEM system:a/a3", "{\"name\":{\"before\":\"Recovery\",\"after\":\"Restore\"}}"),
        imported(with("name: Recovery", "name: Restore")));
    // Its place isn't part of its definition
    assertEquals(
        Map.of("TOOL tool:verify", "{\"parent\":{\"before\":\"system:a/a3\",\"after\":\"zone:a\"}}"),
        imported(with("    system: a3\n", "")));
    assertEquals(
        Map.of(
            "TOOL tool:verify",
            "{\"executable\":{\"before\":\"/bin/echo\",\"after\":\"/bin/cat\"},\"version\":{\"before\":1,\"after\":2}}"),
        imported(with("/bin/echo", "/bin/cat")));
  }

  /** Only that they have changed. */
  @Test
  void keepsValuesThatMayBeSecretOutOfTheHistory() {
    String version = "\"version\":{\"before\":1,\"after\":2}}";
    assertEquals(
        Map.of("TOOL tool:verify", "{\"args\":{\"hidden\":\"changed\"}," + version),
        imported(with("hunter2", "hunter3")));
    assertEquals(
        Map.of(
            "TOOL tool:verify",
            "{\"env\":{\"MORE\":{\"hidden\":\"added\"},\"OTHER\":{\"hidden\":\"removed\"},"
                + "\"TOKEN\":{\"hidden\":\"changed\"}}," + version),
        imported(with("{ TOKEN: env-secret, OTHER: other-secret }", "{ TOKEN: new-secret, MORE: more-secret }")));
    assertEquals(
        Map.of("TOOL tool:verify", "{\"params\":{\"count\":{\"hidden\":\"changed\"}}," + version),
        imported(with("default: 3", "default: 4")));
    String database = "      database: { type: enum, values: [reporting-db, production-db] }\n";
    String count = "      count: { type: integer, min: 1, max: 9, default: 3 }\n";
    String verify = FILE.substring(FILE.indexOf("  - id: verify"), FILE.indexOf("  - id: check\n"));
    assertEquals(
        Map.of(
            "TOOL tool:verify",
            "{\"paramOrder\":{\"before\":[\"database\",\"count\"],\"after\":[\"count\",\"database\"]}," + version),
        imported(FILE.replace(verify, verify.replace(database + count, count + database))));
    // A variant's limits are its parameters'
    assertEquals(
        Map.of("TOOL tool:check-reporting", "{\"params\":{\"count\":{\"hidden\":\"changed\"}}," + version),
        imported(with("max: 4 }", "max: 5 }")));
  }

  @Test
  void whatsNoLongerThereIsDisabledRetiredOrDeleted() {
    assertEquals(
        Map.of(
            "USER bob@example.com",
            "{\"enabled\":{\"before\":true,\"after\":false},\"roles\":{\"before\":[\"support\"],\"after\":[]}}"),
        imported(without("bob@example.com")));

    // Its own place keeps its rules, so they haven't changed
    String tool = FILE.substring(FILE.indexOf("  - id: verify"), FILE.indexOf("  - id: check\n"));
    String retiredFile = FILE.replace(tool, "");
    Snapshot retired = STORED.replacedBy(ImportFile.parse(retiredFile));
    Map<String, String> gone = Map.of("TOOL tool:verify", "{\"retired\":{\"before\":false,\"after\":true}}");
    assertEquals(gone, changes(STORED, retired));
    assertEquals(Map.of(), changes(retired, retired.replacedBy(ImportFile.parse(retiredFile))));
    assertEquals(
        Map.of("TOOL tool:verify", "{\"retired\":{\"before\":true,\"after\":false}}"),
        changes(retired, retired.replacedBy(ImportFile.parse(FILE))));

    Map<String, String> found = imported(without("admin: \\{ admin").replace("[admin, support]", "[support]"));
    assertEquals(List.of("ROLE admin", "USER sam@example.com"), List.copyOf(found.keySet()));
    assertEquals("{\"admin\":{\"before\":true},\"manageTerminals\":{\"before\":false},\"reviewer\":{\"before\":false}}", found.get("ROLE admin"));
  }

  /** Someone may have changed the database without an import. */
  @Test
  void repairsWhatIsDamaged() {
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(STORED.tools());
    tools.put("plain", new Snapshot.StoredTool("plain", "tool:plain", 1, "nonsense hunter2"));
    Map<String, Long> latest = new TreeMap<>(STORED.latestVersions());
    latest.put("plain", 4L);
    Map<String, Snapshot.Launch> launch = new TreeMap<>(STORED.launch());
    Snapshot.Launch zone = launch.get("zone:a");
    launch.put("zone:a", new Snapshot.Launch(zone.all(), zone.rolesReplace(), Map.of("support", "nonsense"),
        zone.usersReplace(), zone.users()));
    Snapshot damaged =
        new Snapshot(STORED.users(), STORED.roles(), STORED.scopes(), tools, latest, launch, STORED.variants());
    Snapshot repaired = damaged.replacedBy(ImportFile.parse(FILE));
    Map<String, String> found = changes(damaged, repaired);
    assertEquals(List.of("TOOL tool:plain", "ZONE zone:a"), List.copyOf(found.keySet()));
    assertFalse(found.get("TOOL tool:plain").contains("nonsense"), found.toString());
    assertEquals(5, repaired.tools().get("plain").version());
    assertEquals(STORED.launch(), repaired.launch());
  }

  /** Some queries take any number but 0 for true, and others only 1. */
  @Test
  void repairsWhatIsNeitherTrueNorFalse() {
    Map<String, Snapshot.User> users = new TreeMap<>();
    STORED.users().forEach(
        (id, u) -> users.put(id, new Snapshot.User(u.id(), u.certIdentity(), u.displayName(), 2, u.roles())));
    Map<String, Snapshot.Role> roles = new TreeMap<>();
    STORED.roles().forEach((id, r) -> roles.put(id, new Snapshot.Role(id, r.description(), 3, 4, r.reviewer())));
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(STORED.scopes());
    scopes.put("zone:a", new Snapshot.Scope("zone:a", "ZONE", null, "Zone A", 5, 6));
    Snapshot damaged =
        new Snapshot(users, roles, scopes, STORED.tools(), STORED.latestVersions(), STORED.launch(), STORED.variants());
    Snapshot repaired = damaged.replacedBy(ImportFile.parse(FILE));
    assertEquals(STORED, repaired);
    Map<String, String> found = changes(damaged, repaired);
    assertEquals("{\"enabled\":{\"before\":2,\"after\":true}}", found.get("USER bob@example.com"));
    assertEquals(
        "{\"admin\":{\"before\":4,\"after\":true},\"manageTerminals\":{\"before\":3,\"after\":false}}",
        found.get("ROLE admin"));
    assertEquals(
        "{\"recordingOptional\":{\"before\":6,\"after\":false},\"retired\":{\"before\":5,\"after\":false}}",
        found.get("ZONE zone:a"));
  }
}
