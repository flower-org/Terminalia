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
      roles:
        support:
          description: Helps
          access:
            - { zone: a, launch: allow, othersRecordings: replay }
            - { tool: verify, launch: allow, limits: { database: [reporting-db], count: { min: 1, max: 4 } } }
        admin: { admin: true }
      users:
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
        - { certIdentity: sam@example.com, displayName: Sam, roles: [admin, support] }
      zones:
        a: { name: Zone A, systems: { a3: { name: Recovery } } }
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
            "ROLE admin", "ROLE support", "SYSTEM system:a/a3", "TOOL tool:plain", "TOOL tool:verify",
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
    ImportFile file = ImportFile.parse("users: [{ certIdentity: sam@example.com, displayName: Sam }]");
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
        Map.of(
            "ROLE support",
            "{\"access\":{\"zone:a\":{\"othersRecordings\":{\"before\":\"REPLAY\",\"after\":\"DOWNLOAD\"}}}}"),
        imported(with("othersRecordings: replay", "othersRecordings: download")));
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
    assertEquals(
        Map.of(
            "TOOL tool:verify",
            "{\"paramOrder\":{\"before\":[\"database\",\"count\"],\"after\":[\"count\",\"database\"]}," + version),
        imported(with(database + count, count + database)));
    assertEquals(
        Map.of("ROLE support", "{\"access\":{\"tool:verify\":{\"limits\":{\"count\":{\"hidden\":\"changed\"}}}}}"),
        imported(with("max: 4 }", "max: 5 }")));
  }

  @Test
  void whatsNoLongerThereIsDisabledRetiredOrDeleted() {
    assertEquals(
        Map.of(
            "USER bob@example.com",
            "{\"enabled\":{\"before\":true,\"after\":false},\"roles\":{\"before\":[\"support\"],\"after\":[]}}"),
        imported(without("bob@example.com")));

    // The role keeps what it had for the tool, so that hasn't changed
    String tool = FILE.substring(FILE.indexOf("  - id: verify"), FILE.indexOf("  - { id: plain"));
    String retiredFile = without("tool: verify").replace(tool, "");
    Snapshot retired = STORED.replacedBy(ImportFile.parse(retiredFile));
    Map<String, String> gone = Map.of("TOOL tool:verify", "{\"retired\":{\"before\":false,\"after\":true}}");
    assertEquals(gone, changes(STORED, retired));
    assertEquals(Map.of(), changes(retired, retired.replacedBy(ImportFile.parse(retiredFile))));
    assertEquals(
        Map.of("TOOL tool:verify", "{\"retired\":{\"before\":true,\"after\":false}}"),
        changes(retired, retired.replacedBy(ImportFile.parse(FILE))));

    Map<String, String> found = imported(without("admin: \\{ admin").replace("[admin, support]", "[support]"));
    assertEquals(List.of("ROLE admin", "USER sam@example.com"), List.copyOf(found.keySet()));
    assertEquals("{\"admin\":{\"before\":true},\"manageTerminals\":{\"before\":false}}", found.get("ROLE admin"));
  }

  /** Someone may have changed the database without an import. */
  @Test
  void repairsWhatIsDamaged() {
    Map<String, Snapshot.StoredTool> tools = new TreeMap<>(STORED.tools());
    tools.put("plain", new Snapshot.StoredTool("plain", "tool:plain", 1, "nonsense hunter2"));
    List<Snapshot.Permission> permissions =
        STORED.permissions().stream()
            .map(p -> new Snapshot.Permission(
                p.role(), p.scope(), p.launch(), p.limits() == null ? null : "nonsense", p.own(), p.others()))
            .toList();
    Snapshot damaged =
        new Snapshot(
            STORED.users(), STORED.roles(), STORED.scopes(), tools, Map.of("plain", 4L, "verify", 1L), permissions);
    Snapshot repaired = damaged.replacedBy(ImportFile.parse(FILE));
    Map<String, String> found = changes(damaged, repaired);
    assertEquals(List.of("ROLE support", "TOOL tool:plain"), List.copyOf(found.keySet()));
    assertFalse(found.toString().contains("nonsense"), found.toString());
    assertEquals(5, repaired.tools().get("plain").version());
    assertEquals(STORED.permissions(), repaired.permissions());
  }

  /** Some queries take any number but 0 for true, and others only 1. */
  @Test
  void repairsWhatIsNeitherTrueNorFalse() {
    Map<String, Snapshot.User> users = new TreeMap<>();
    STORED.users().forEach(
        (id, u) -> users.put(id, new Snapshot.User(u.id(), u.certIdentity(), u.displayName(), 2, u.roles())));
    Map<String, Snapshot.Role> roles = new TreeMap<>();
    STORED.roles().forEach((id, r) -> roles.put(id, new Snapshot.Role(id, r.description(), 3, 4)));
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(STORED.scopes());
    scopes.put("zone:a", new Snapshot.Scope("zone:a", "ZONE", null, "Zone A", 5, 6, 7));
    Snapshot damaged =
        new Snapshot(users, roles, scopes, STORED.tools(), STORED.latestVersions(), STORED.permissions());
    Snapshot repaired = damaged.replacedBy(ImportFile.parse(FILE));
    assertEquals(STORED, repaired);
    Map<String, String> found = changes(damaged, repaired);
    assertEquals("{\"enabled\":{\"before\":2,\"after\":true}}", found.get("USER bob@example.com"));
    assertEquals(
        "{\"admin\":{\"before\":4,\"after\":true},\"manageTerminals\":{\"before\":3,\"after\":false}}",
        found.get("ROLE admin"));
    assertEquals(
        "{\"ownReplay\":{\"before\":7,\"after\":true},\"recordingOptional\":{\"before\":6,\"after\":false},"
            + "\"retired\":{\"before\":5,\"after\":false}}",
        found.get("ZONE zone:a"));
  }

  /** Whether its scope is there or retired. */
  @Test
  void removesPermissionsThatSayNothing() {
    Map<String, Snapshot.Scope> scopes = new TreeMap<>(STORED.scopes());
    scopes.put("zone:old", new Snapshot.Scope("zone:old", "ZONE", null, "Old", 1, 0, 1));
    List<Snapshot.Permission> permissions = new java.util.ArrayList<>(STORED.permissions());
    for (String scope : List.of("zone:general", "zone:old")) {
      permissions.add(new Snapshot.Permission("admin", scope, null, null, null, null));
    }
    Snapshot stored =
        new Snapshot(
            STORED.users(), STORED.roles(), scopes, STORED.tools(), STORED.latestVersions(), permissions);
    Snapshot after = stored.replacedBy(ImportFile.parse(FILE));
    assertEquals(STORED.permissions(), after.permissions());
    String removed = "{\"empty\":{\"before\":true}}";
    assertEquals(
        Map.of("ROLE admin", "{\"access\":{\"zone:general\":" + removed + ",\"zone:old\":" + removed + "}}"),
        changes(stored, after));
  }
}
