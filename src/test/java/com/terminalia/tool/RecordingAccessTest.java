package com.terminalia.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.terminalia.tool.RecordingAccess.Kind;
import com.terminalia.tool.RecordingAccess.Role;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RecordingAccessTest {
  private static final Role USERS = new Role("users", false, false);
  private static final Role REVIEWERS = new Role("reviewers", false, true);
  private static final Role ADMINS = new Role("admins", true, false);
  private static final Role BOTH = new Role("both", true, true);

  @Test
  void aRolesKindIsAdminOverReviewerOverUser() {
    assertEquals(Kind.USER, USERS.kind());
    assertEquals(Kind.REVIEWER, REVIEWERS.kind());
    assertEquals(Kind.ADMIN, ADMINS.kind());
    assertEquals(Kind.ADMIN, BOTH.kind());
  }

  /** Taking admin away leaves what the reviewer flag says: both outcomes are legitimate, and differ. */
  @Test
  void anAdminRoleDemotedIsAReviewerOnlyIfItsFlagSaysSo() {
    assertEquals(Kind.REVIEWER, new Role("both", false, BOTH.reviewer()).kind());
    assertEquals(Kind.USER, new Role("admins", false, ADMINS.reviewer()).kind());
  }

  @Test
  void aPersonIsOfTheirHighestKind() {
    assertEquals(Kind.USER, RecordingAccess.of("u", List.of(), Set.of()).kind());
    assertEquals(Kind.USER, RecordingAccess.of("u", List.of(USERS), Set.of()).kind());
    assertEquals(Kind.REVIEWER, RecordingAccess.of("u", List.of(USERS, REVIEWERS), Set.of()).kind());
    assertEquals(Kind.ADMIN, RecordingAccess.of("u", List.of(REVIEWERS, ADMINS, USERS), Set.of()).kind());
  }

  @Test
  void theRoleThatGivesTheKindIsNamedTheSameWayEveryTime() {
    assertNull(RecordingAccess.of("u", List.of(USERS), Set.of()).kindRole());
    assertEquals("reviewers", RecordingAccess.of("u", List.of(USERS, REVIEWERS), Set.of()).kindRole());
    Role other = new Role("auditors", false, true);
    assertEquals("auditors", RecordingAccess.of("u", List.of(REVIEWERS, other), Set.of()).kindRole());
    assertEquals("auditors", RecordingAccess.of("u", List.of(other, REVIEWERS), Set.of()).kindRole());
  }

  @Test
  void aUserSeesOnlyTheirOwnRecordingsOfWhatTheyMayLaunch() {
    RecordingAccess bob = RecordingAccess.of("bob", List.of(USERS), Set.of("t"));
    assertTrue(bob.sees("bob", "t"));
    assertFalse(bob.sees("eve", "t"));
    // Not even their own of a tool they may not launch now
    assertFalse(bob.sees("bob", "other"));
  }

  @Test
  void reviewersAndAdminsSeeEveryonesRecordingsOfWhatTheyMayLaunch() {
    for (Role role : List.of(REVIEWERS, ADMINS)) {
      RecordingAccess ann = RecordingAccess.of("ann", List.of(role), Set.of("t"));
      assertTrue(ann.sees("ann", "t"));
      assertTrue(ann.sees("eve", "t"));
      assertFalse(ann.sees("ann", "other"), role.id());
      assertFalse(ann.sees("eve", "other"), role.id());
    }
  }

  /** Being the admin the settings name isn't a role: that person sees as their roles say. */
  @Test
  void onlyAssignedRolesGiveAKind() {
    RecordingAccess recovery = RecordingAccess.of("root", List.of(), Set.of("t"));
    assertEquals(Kind.USER, recovery.kind());
    assertFalse(recovery.sees("eve", "t"));
    assertTrue(recovery.sees("root", "t"));
  }
}
