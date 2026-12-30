package com.terminalia.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.db.AdminWriter.Confirmation;
import com.terminalia.db.AdminWriter.Confirmed;
import com.terminalia.db.AdminWriter.Impact;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** What a change of a person in the browser may do, and what it has to have confirmed. Without a database. */
class AdminWriterTest {
  private static final String FILE =
      """
      format: 3
      roles:
        admins: { admin: true }
        support: {}
      users:
        - { certIdentity: alice@example.com, displayName: Alice, roles: [admins] }
        - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
        - { certIdentity: root@example.com, displayName: Root, enabled: false }
      zones:
        b: { name: Production, launch: { roles: { rules: { support: allow } } } }
      """;

  private static final Snapshot BEFORE = EffectiveAccessTest.stored(FILE);

  private static String id(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity).id();
  }

  private static Snapshot.User user(Snapshot snapshot, String identity) {
    return snapshot.users().get(identity);
  }

  @Test
  void changesOnlyWhatsGiven() {
    Snapshot after = PersonEdit.change(id(BEFORE, "bob@example.com"), "Robert", null, null).apply(BEFORE);
    Snapshot.User bob = user(after, "bob@example.com");
    assertEquals("Robert", bob.displayName());
    assertEquals(1, bob.enabled());
    assertEquals(Set.of("support"), bob.roles());
    // Nothing else
    assertEquals(BEFORE.users().get("alice@example.com"), after.users().get("alice@example.com"));
    List<Configuration.Change> changes = Configuration.changes(BEFORE.items(), after.items());
    assertEquals(1, changes.size(), changes.toString());
    assertEquals(new Configuration.Item("USER", bob.id()), changes.get(0).item());
  }

  @Test
  void anEmptyListTakesAwayEveryRole() {
    Snapshot after = PersonEdit.change(id(BEFORE, "bob@example.com"), null, null, List.of()).apply(BEFORE);
    assertEquals(Set.of(), user(after, "bob@example.com").roles());
  }

  /** The recovery admin may sign in either way: renaming them mustn't enable them, nor anything else disable them. */
  @Test
  void leavesTheStoredFlagOfTheRecoveryAdminAlone() {
    String root = id(BEFORE, "root@example.com");
    Snapshot renamed = PersonEdit.change(root, "Recovery", null, List.of("support")).apply(BEFORE);
    assertEquals(0, user(renamed, "root@example.com").enabled());
    assertEquals(List.of(), AdminWriter.problems(BEFORE, renamed, "root@example.com"));
    // And once enabled, they can't be disabled here
    Snapshot enabled = PersonEdit.change(root, null, true, null).apply(BEFORE);
    Snapshot disabled = PersonEdit.change(root, null, false, null).apply(enabled);
    assertTrue(
        AdminWriter.problems(enabled, disabled, "root@example.com").get(0).contains("terminalia.identity.admin"));
  }

  @Test
  void keepsSomeoneWhoAdministersTerminalia() {
    Snapshot after = PersonEdit.change(id(BEFORE, "alice@example.com"), null, null, List.of()).apply(BEFORE);
    assertTrue(AdminWriter.problems(BEFORE, after, null).get(0).contains("nobody could administer"));
    // Disabled is the same
    Snapshot disabled = PersonEdit.change(id(BEFORE, "alice@example.com"), null, false, null).apply(BEFORE);
    assertFalse(AdminWriter.problems(BEFORE, disabled, null).isEmpty());
    // The admin the settings name only counts with a user of exactly that identity
    assertEquals(List.of(), AdminWriter.problems(BEFORE, after, "root@example.com"));
    assertFalse(AdminWriter.problems(BEFORE, after, "nobody@example.com").isEmpty());
    assertFalse(AdminWriter.problems(BEFORE, after, "Root@example.com").isEmpty());
  }

  @Test
  void addsSomeoneWithTheDefaults() {
    Snapshot after = PersonEdit.add("dave@example.com", null, null, null).apply(BEFORE);
    Snapshot.User dave = user(after, "dave@example.com");
    assertEquals("dave@example.com", dave.displayName());
    assertEquals(1, dave.enabled());
    assertEquals(Set.of(), dave.roles());
    assertEquals(BEFORE.users().size() + 1, after.users().size());
  }

  @Test
  void refusesWhatTheImportWould() {
    var invalid =
        assertThrows(
            AdminWriter.Invalid.class,
            () -> PersonEdit.add(" dave@example.com", " ", null, List.of("nobody")).apply(BEFORE));
    assertEquals(
        List.of(
            "the certificate identity begins or ends with a space", "the display name is empty",
            "there's no role nobody"),
        invalid.problems());
    assertThrows(AdminWriter.Invalid.class, () -> PersonEdit.add("", null, null, null).apply(BEFORE));
    assertThrows(
        AdminWriter.Invalid.class,
        () -> PersonEdit.change(id(BEFORE, "bob@example.com"), "x".repeat(256), null, null).apply(BEFORE));
    assertThrows(AdminWriter.NotFound.class, () -> PersonEdit.change("nobody", "X", null, null).apply(BEFORE));
    // As a request may say it: an error to correct, not a failure
    var empty =
        assertThrows(
            AdminWriter.Invalid.class,
            () -> PersonEdit.change(id(BEFORE, "bob@example.com"), null, null, Arrays.asList("support", null))
                .apply(BEFORE));
    assertEquals(List.of("a role can't be empty"), empty.problems());
  }

  /** Also when they're disabled: the database tells them apart only by exact identity, and so does this. */
  @Test
  void refusesAnIdentityThatsTaken() {
    assertThrows(AdminWriter.TakenIdentity.class, () -> PersonEdit.add("root@example.com", null, null, null).apply(BEFORE));
    PersonEdit.add("ROOT@example.com", null, null, null).apply(BEFORE);
  }

  @Test
  void asksForWhatMatters() {
    Impact impact = new Impact(List.of("bob@example.com"), List.of(), false, List.of("carol@example.com"), 2, 7);
    assertEquals(List.of(Confirmation.ADMIN, Confirmation.DISABLE, Confirmation.RECORDINGS), impact.needs());
    assertFalse(impact.isConfirmed(Confirmed.NOTHING));
    assertFalse(impact.isConfirmed(new Confirmed(true, true, 6)), "more recordings than were confirmed");
    assertTrue(impact.isConfirmed(new Confirmed(true, true, 7)));
    assertFalse(impact.isConfirmed(new Confirmed(false, true, 7)));
    assertFalse(impact.isConfirmed(new Confirmed(true, false, 7)));
    // Losing rights isn't asked about, only warned of
    Impact losing = new Impact(List.of(), List.of("alice@example.com"), true, List.of(), 0, 0);
    assertEquals(List.of(), losing.needs());
    assertTrue(losing.isConfirmed(Confirmed.NOTHING));
    assertTrue(new Impact(List.of(), List.of(), false, List.of(), 0, TerminalStore.COUNTED).exposureCapped());
  }

  @Test
  void summarizesWithoutValues() {
    PersonEdit edit = PersonEdit.change(id(BEFORE, "bob@example.com"), "Robert", false, List.of("admins"));
    Snapshot after = edit.apply(BEFORE);
    assertEquals(
        "Changed user bob@example.com in the browser: displayName, disabled, roles +admins -support",
        edit.summary(BEFORE, after));
    assertEquals(id(BEFORE, "bob@example.com"), edit.subject(after));
  }
}
