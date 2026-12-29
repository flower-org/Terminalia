package com.terminalia.db;

import com.terminalia.tool.ImportFile;
import com.terminalia.tool.LaunchRules;
import com.terminalia.tool.ToolPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One configuration of launch rules for the tests of everything that decides with them: the gateway, what a person may
 * launch, and the previews. They have to agree on each person and tool.
 */
final class LaunchFixture {
  private LaunchFixture() {}

  /**
   * Zone a denies all, but lets support in, and ops on its system s; zone b allows all but denies viewers. Tool t
   * replaces the roles' rules it inherits, and lets sam in directly; its variant lets only support in. Eve has no role,
   * and only her own rule; val has two roles, one of which denies on b.
   */
  static final String RULES =
      """
      format: 2
      roles:
        support: { access: [{ zone: a, ownRecordings: download }] }
        ops: {}
        viewers: { access: [{ zone: b, othersRecordings: replay }] }
      users:
        - { certIdentity: CN=bob, roles: [support] }
        - { certIdentity: CN=sam, roles: [ops] }
        - { certIdentity: CN=val, roles: [viewers, support] }
        - { certIdentity: CN=eve }
        - { certIdentity: CN=off, roles: [support], enabled: false }
      zones:
        a:
          name: A
          launch: { all: deny, roles: { rules: { support: allow } } }
          systems:
            s: { name: S, launch: { roles: { rules: { ops: allow } } } }
        b:
          name: B
          launch: { all: allow, roles: { rules: { viewers: deny } }, users: { rules: { CN=eve: deny } } }
      tools:
        - id: t
          zone: a
          system: s
          runAs: me
          executable: /bin/echo
          args: ["{service}"]
          params: { service: { type: enum, values: [billing, orders], required: true } }
          launch: { roles: { mode: replace }, users: { rules: { CN=sam: allow, CN=eve: allow } } }
        - id: t-billing
          name: T for billing
          zone: a
          system: s
          variantOf: t
          limits: { service: [billing] }
          launch: { roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
        - { id: purge, zone: a, runAs: me, executable: /bin/true }
        - { id: sweep, zone: a, system: s, runAs: me, executable: /bin/true }
        - { id: open, zone: b, runAs: me, executable: /bin/true }
        - { id: mine, zone: b, runAs: me, executable: /bin/true, launch: { users: { rules: { CN=eve: allow } } } }
      """;

  static Snapshot snapshot() {
    return Snapshot.EMPTY.imported(ImportFile.parse(RULES));
  }

  /** What {@code ToolStore}'s statement reads for the user: every scope's rule for all, their roles', and theirs. */
  static List<ToolStore.RuleRow> ruleRows(Snapshot snapshot, Snapshot.User user) {
    List<ToolStore.RuleRow> rows = new ArrayList<>();
    snapshot.launch().forEach((scope, launch) -> {
      if (launch.all() != null || launch.rolesReplace() != 0 || launch.usersReplace() != 0) {
        rows.add(new ToolStore.RuleRow("SCOPE", scope, null, launch.all(), launch.rolesReplace(), launch.usersReplace()));
      }
      launch.roles().forEach((role, decision) -> {
        if (user.roles().contains(role)) {
          rows.add(new ToolStore.RuleRow("ROLE", scope, role, decision, null, null));
        }
      });
      String own = launch.users().get(user.id());
      if (own != null) {
        rows.add(new ToolStore.RuleRow("USER", scope, user.id(), own, null, null));
      }
    });
    return rows;
  }

  /** Each tool the snapshot has a place for, by id: not those retired, which the gateway leaves out. */
  static Map<String, ToolPath> paths(Snapshot snapshot) {
    Map<String, ToolPath> paths = new TreeMap<>();
    snapshot.tools().keySet().forEach(id -> {
      ToolPath path = snapshot.path(id);
      if (path != null) {
        paths.put(id, path);
      }
    });
    return paths;
  }

  /** As the snapshot's own rules decide: what the others are held to. */
  static boolean allowed(Snapshot snapshot, Snapshot.User user, String tool) {
    return snapshot.rules()
        .decide(tool, Objects.requireNonNull(snapshot.path(tool)), user.id(), user.roles())
        .allowed();
  }

  static LaunchRules.Verdict verdict(Snapshot snapshot, Snapshot.User user, String tool) {
    return snapshot.rules().decide(tool, Objects.requireNonNull(snapshot.path(tool)), user.id(), user.roles());
  }
}
