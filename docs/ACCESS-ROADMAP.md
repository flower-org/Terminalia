# Terminalia access and administration roadmap

**Milestones 1–3 complete through `a6302c8` · Milestone 4 agreed · Steps 4.1–4.9 complete**

[Access control and administration](ACCESS-AND-ADMIN.md) defines the behavior. [Admin UI and configuration](ADMIN-UI.md) describes milestone 4. 4.8, the [permission model](PERMISSION-RULES.md), is done: 4.8a and 4.8b built it, the [4.8 simplification](PLAN-4.8-simplification.md) left one configuration format and one schema, without migration, and [4.8c](PLAN-4.8c.md) added its explanations, acceptance cases and documents. [4.9](PLAN-4.9.md), the rules editor, is done. The current task is **4.10**, zones, systems and recording policy. Steps 4.7–4.12 were renumbered once that model was proposed: its rules editor replaces the original permission grid and exception editor.

## Working agreements

- Grant auditors access per zone. When adding a zone, show which roles can review other people’s casts, including “No reviewers”. Defer an automatic “everywhere” grant until needed.
- Give development its own empty database, recordings directory and port. Leave the gateway on 8443 running from its own JAR with its existing data. Replacing it or discarding data requires a separate decision from the user.
- Keep tools and systems in their original zones. One launch parent ID plus historical display names preserves the path. Direct tools use the zone as their parent.
- Introduce admin identity before deletion in 3.1. The full Admin UI follows in milestone 4.

## Delivery order

Each numbered task should be independently reviewable. Include its YAML changes, OpenAPI contracts, examples, documentation and tests in the same change. Claude implements, Codex reviews and tests, and only the user commits. Use disposable databases for integration tests.

### 1. Protect gateway ownership and recording storage

**Completed work.** `85bf19d` added gateway ownership and rejected limits that no longer fit a tool. `398cef8` protected expiry against missing or incorrect recording storage.

**1.4 — Protect recording creation and cleanup.** Check the expected storage ID and create the encrypted file through the same open directory handle. Use the identity established at startup. A launch must never initialize a missing marker or switch the stored ID.

| Recording mode | Missing, damaged or mismatched storage |
| --- | --- |
| `required` | Refuse the launch before starting the process. Explain why and audit the refusal. |
| `best_effort` | Launch without recording and audit the recording failure. |
| `off` | Launch normally without touching recording storage. |

Report whether recording actually started in the launch response and terminal details. The terminal page shows **Not recorded** when it did not. Do not infer this from `recordingId`, which can also be absent because the user lacks replay rights.

Replace unchecked `discard` on failed launches with the same storage-checked deletion used by expiry. If deletion fails or storage cannot be verified, keep the recording row in a finished, non-replayable state eligible for expiry. A row left in `RECORDING` would never expire.

Test all three modes. Swap the directory during creation and again between file creation and a failed launch’s cleanup. Verify the replacement stays untouched, slots are released, recording resumes on remount without a restart and expiry can remove the retained file and row. Keep the recovery procedure for a permanently lost disk.

**Deferred follow-up — Asynchronous streaming for replays and downloads.** Opening a recording already runs on a dedicated pool, but a slow client can still occupy an HTTP worker while the response streams. Evaluate nonblocking response writes with bounded buffering. Keep blocking disk reads isolated and pause reads when the client falls behind. Test slow clients, stalled storage and disconnects under load. Verify that launches and supervision stay responsive and each stream releases its file and slot exactly once. This can wait until after milestone 2.

### 2. IDs, hierarchy, recording rights and YAML

**2.1 — Stable identities and launch history.** Introduce schema versioning, zones, systems and retirement. Move grouping out of tool JSON. Keep the existing launch permissions for this step. The start page still shows direct tools below systems and stays flat when appropriate.

- Always provide `general`. Renaming a display name preserves its ID. A tool can move within its zone and keeps its exceptions. Reject cross-zone moves. A transfer creates a new tool without copied grants and retires the old one.
- Add `recordingOptional` to zones, default false. Reject `best_effort` and `off` unless the zone permits them. Check the effective policy at launch too. Keep `manageTerminals` installation-wide.
- Test repeated import, renames, direct and nested launch paths and retirement. Initialize only an empty database. Reject a mismatched schema version or an existing database with tables but no version before writing anything. No migration code.

**2.2 — Launch rights.** Replace `tool_permissions` with role and scope grants. Implement the shared `Access` resolver. Use it for discovery, preview and launch. Apply inherited Allow to future tools. Require a direct grant for `explicitLaunch` tools and always for Podman.

Revoking launch rights affects new launches only. Test that an existing terminal continues until the user is disabled, then ends. Implement the [import and retirement rules](#import-and-retirement) for launch grants here and extend them to recording rights in 2.3.

Test Bob’s cases from the [acceptance table](ACCESS-AND-ADMIN.md#acceptance-cases) through the API and the page. One role must authorize the complete launch. A broken limit cancels only that role’s grant and never restores an inherited Allow. Test that a valid second role still works. Keep invalid tool definitions unusable for everyone.

**2.3 — Recording rights.** Replace the global view and download flags. Resolve own and others’ levels independently using the historical launch path. Combine `ownReplay` with role grants. Return capabilities per recording and update both menus. Apply the same checks to metadata, replay and both download formats.

Test Alice, Carol and Erin, revocation on the next request, expired or unavailable recordings, moves, repeated imports and retirement. Verify full pages, correct cursors, no hidden records in counts or responses and auditing of allowed and refused access.

**Performance check after 2.3.** Codex measures the 95th percentile for a tool list and a recording page with 1,000 tools, 50 roles and one million recordings. Suggested targets are 50 ms and 100 ms respectively. Report hardware, page size, concurrency, role assignments, visible fraction, query counts and timings. Include a user with sparse access. Treat these as benchmark goals pending measurement. Optimize only where results justify it.

### 3. Administrative deletion

**3.1 — Admin identity.** Support the first admin named in configuration and an admin flag on roles. Test recovery access and removal of a role. Admin status alone grants no replay or download rights.

**3.2 — Delete from the start page.** Confirm the cast, owner and time. Require a reason for mandatory recordings. Preserve whether recording was mandatory at launch so a later policy change need not erase that fact. Reject active recordings and allow unreadable ones. Atomically record the request and audit event, immediately block new reads and retry file removal through the gateway’s hourly cleanup. Retain deletion history until expiry and keep the audit log.

Test direct requests, duplicate deletion, restart, a wrong or missing disk and concurrent expiry. An admin without replay rights needs enough identifying metadata to select the correct cast.

### 4. Admin UI and configuration management

Agreed order, including the four decisions in [Admin UI and configuration](ADMIN-UI.md). Each step includes its own tests. Add API operations with the page that uses them. If split deployment is needed immediately, implement and test the [mode boundaries](ACCESS-AND-ADMIN.md#deployment) before 4.5.

| Step | Deliverable | Acceptance checks |
| --- | --- | --- |
| 4.1 ✓ | Store immutable tool versions on import. | Change a definition twice and retrieve the definition used by an earlier terminal. Rename a zone, move, retire and return a tool without incrementing its version. Roll back a failed import with no orphan version. |
| 4.2 ✓ | Serialize configuration writes. Store the full revision, permanent Admin edit flag and safe change history. | Increment once per changed transaction. Race writers at the same revision and reject the loser on retry. Launch, recording deletion and no-op retries leave revision and flag untouched. Repeat the race with writers on two Galera nodes. |
| 4.3 ✓ | Export a consistent YAML snapshot and support explicit retirement. | Round-trip disabled recovery accounts, nested and direct tools, retired exceptions and stricter policies. Compare all field types. Concurrent export sees one revision. Fail on damage. Never resolve secrets. |
| 4.4 ✓ | Preview and apply with the same validator and revision rules. | Test a fresh installation, repeated YAML-only edits, equal numbers from different databases and the [retirement cases](#import-and-retirement). Reject stale changes. Allow identical retries without writes. |
| 4.5 ✓ | Add Admin navigation, read-only People and effective access. | Deny non-admin requests directly. Show Bob's grants, limits and their sources. Mark the recovery admin. Revoke admin and verify the next request fails. |
| 4.6 ✓ | Edit people and memberships. Add shared save, conflict, audit and read-only checks. | Race the first Admin save against an unversioned import. Test recovery, disabling a live user and preserving input on conflict. Roll back on audit failure. Verify the [writer rules](#configuration-writers) for each later page. |
| 4.7 ✓ | Role lifecycle, installation-wide flags and the shared editor. Today's permission semantics throughout. | Add a role with a fixed ID, change its description, Admin and Manage all terminals, and remove it with its memberships and all its settings, also those retained for retired scopes. Work out affected people from their whole set of roles: who stays an admin, or keeps a command, through another role is not listed as losing it, and a command kept only within narrower limits is a partial loss. Show self-grants and the saving admin's own loss of admin. Confirm new admins and removal on the server; show Manage all terminals without confirmation. Keep sensitive limits hidden in summaries and removal previews. An unchanged save writes nothing. Roll back the role, memberships, settings and history together when the audit entry fails. Save with exactly the privileges README names. Verify the [writer rules](#configuration-writers) with a role save. All People page checks keep passing. |
| 4.8 ✓ | Permission model, as in [Permission rules](PERMISSION-RULES.md), with one configuration format and one schema. | See [acceptance criteria for 4.8](#48--permission-model). |
| 4.9 ✓ | Rules editor, replacing the original permission grid and exception editor. | Show each command's resolved rules with the deciding rule, tier and scope for each person, every matching Allow, and when default denial decides. Preview every [change that can widen access](PERMISSION-RULES.md#changes-that-can-widen-access) and switching a tier from `merge` to `replace`, on every command below the change. Mark rules with no effect today. Keep empty replacements through save, export and import. Count newly visible earlier recordings through 1,001. |
| 4.10 | Manage zones, systems and recording policy. | Verify new-zone reviewer coverage, safe defaults, stable IDs on rename, retirement with children and refusal of incompatible recording policies. Acceptance, Dana: she maintains ClickHouse Recovery, its systems, tools and launch rules, within the SSH pairs allowed to her. Changes to MySQL, launch rules for Podman, role memberships and secrets not allowed to her are refused. |
| 4.11 | Create and edit tools, arguments, placement and command variants. | Compare browser and YAML validation. Show inherited launch access, test copy, retirement and return. Create a restricted variant of a command with its own grants, its recordings kept apart from the original's. Saving never launches a process. Acceptance, Sam: he creates a tool with its own launch rules, alone. As an admin he deletes a finished mandatory recording with a reason, though he may not replay it. History records each action. |
| 4.12 | Add read-only History, version inspection and safe differences. | Trace a terminal to its version. Distinguish browser actors from CLI imports. Verify redaction, authorization and auditing of explicit definition views. |

#### 4.8 — Permission model

There are no production deployments, so there is no migration: earlier development files and databases aren't read, as in the [4.8 simplification](PLAN-4.8-simplification.md). It replaced the launch migration, its report, and the decision about files in the old format.

**Decided before starting** ([4.8 decisions](PLAN-4.8a.md)): which identifiers direct user rules use, what happens to rules naming a deleted role, what admin covers beyond reviewer, and how roles map onto the user, reviewer and admin kinds.

**Resolver.**

- Every example in Permission rules passes as written: the mixed and merge examples, the compact view and the common configurations.
- Test tiers, with Allow winning among roles; `merge` and `replace`, including an empty replacement and copying entries to remove one; a user Deny on the command being final; default deny; and a user rule inherited from the zone outranking a role rule on the command.
- All backends follow the same rules, Podman included. No backend gets special handling.

**Variants.**

- A variant runs exactly its base with narrower parameters, follows its own rules, and keeps its own recordings.
- It stays launchable when its base is denied to the person.
- One the database has otherwise than an import leaves it, damaged in its limits, its base or what it runs, can't be used anywhere: launch, preview, the list, recordings and People agree.

**Recordings.**

- A person's highest kind decides what they see on commands they may launch now: a user their own, a reviewer or admin everyone's, earlier ones included.
- Without launch, nobody sees a command's recordings, owners and admins included; the same for a retired or unusable command.
- A split command's earlier recordings stay with the original.

**Exposure.**

- Granting launch to a reviewer or admin, adding someone to such a role, changing a role's kind, moving a command and returning a retired command count the newly visible earlier recordings. So does switching a tier from `merge` to `replace` where it removes an inherited denial.
- Count through 1,001, so that exactly 1,000 shows differently from “more than 1,000”.

**Files.**

- One format, `format: 3`, for import and export. It round-trips, empty replacements included.
- Files of earlier formats, and obsolete keys, are refused with a clear message.
- The [writer rules](#configuration-writers) hold for imports.

**Schema.**

- One schema, version 11, created on an empty database.
- Any other version is refused with instructions to create a new database and import a file of format 3.
- There's no upgrade command.

**Explanations and documents (4.8c).**

- The People page lists every tool that can be launched now, and names the deciding rules, their tier and their scope, apart from the rules they override.
- It tells four kinds of denial apart: a Deny on the tool itself, an inherited one, the rule for all, and default deny; the last two folded under **Not for them**. A damaged tool its rules allow shows its problems, with no denial.
- A user's own rule over their roles', either way, and roles in conflict are explained; a variant by its own rules, apart from its base. Sensitive limits stay hidden.
- [Bob's cases](ACCESS-AND-ADMIN.md#acceptance-cases) are rewritten for the model and pass through the API and the page; Alice's, Carol's and Erin's are covered by the recording tests.
- Both example files go through export and re-import unchanged, on MariaDB and MySQL.
- Access and administration, Admin UI and Design describe the model. Permission rules changes status only with the owner's approval.

#### Configuration writers

- Start with two unversioned imports. Preview a third, then save through the Admin API. Applying the third must leave the browser edit intact. Repeat after a versioned import, restart and read-only switch. If the import committed first, the stale browser save gets 409 instead.
- Verify `terminalia.admin.read-only=true` rejects direct configuration writes even with a writable account. Inspection, CLI import and authorized recording deletion still work. Check operation with only the documented runtime and configuration read privileges.
- Refuse a browser change that removes the last enabled admin. Test a configured recovery identity both with and without its database row. Only an exact match provides recovery.

### 5. Setup command

Create the local CA, server certificate, first admin certificate and identity mapping. Verify initial sign-in and safe reruns without overwriting existing credentials.

### 6. Zone editors

First enforce admin-controlled allowlists for local accounts, SSH host/account pairs and secrets. Start empty. Then let trusted zone editors maintain local and SSH tools and grant existing roles launch rights, including their own. Design a final Deny for groups and zones first, as [Permission rules](PERMISSION-RULES.md#final-deny) defers it to delegation. Test cross-zone requests, shared accounts, recording restrictions, membership changes and Podman restrictions.

## Implementation contract for milestone 2

**Historical.** This is what milestone 2 built. Its roles' `access` entries, `role_permissions`, `ownReplay` and `explicitLaunch` were replaced in 4.8 by launch rules and variants, and files of this format are refused: see [DESIGN.md](DESIGN.md#access-control).

### YAML example

This excerpt shows the new fields. The tool’s executable, backend, parameter schema and user assignments are omitted.

```yaml
zones:
  clickhouse:
    name: ClickHouse
    ownReplay: true
    recordingOptional: false
    systems:
      recovery: { name: Recovery }

tools:
  - id: verify-backup
    name: Verify backup
    zone: clickhouse
    system: recovery
    explicitLaunch: false

roles:
  support:
    access:
      - { zone: clickhouse, launch: allow, othersRecordings: replay }
      - { zone: clickhouse, system: recovery, launch: none }
      - { tool: verify-backup, launch: allow, limits: { database: [reporting] } }
```

Omitting a setting means Inherit. Explicit `none` cancels inheritance for that role and setting. Use `allow` and `none` for launch, and `none`, `replay` or `download` for each recording level. Reject duplicate role/scope rows and limits anywhere except a tool-level Allow.

### Storage and resolution

| Table | Contract |
| --- | --- |
| `schema_version` | Single version row. Initialize an empty database and reject incompatible versions before runtime cleanup or import. |
| `scopes` | ID, kind, parent, display name, retired status and zone settings. Derive keys from stable YAML IDs, e.g. `zone:clickhouse`, `system:clickhouse/recovery`, `tool:verify-backup`. Reserve separators and size keys for the longest composite ID. |
| `role_permissions` | Primary key `(role_id, scope_id)`. Nullable launch, limits, own and others’ recording levels. SQL `NULL` for an inherited setting. |
| `tools` | Link each tool to its scope. Scope retirement replaces the enabled flag. Keep the tool ID and definition version. |
| `terminals` | Store the launch parent ID, tool ID and version, owner, historical display names and effective recording requirement. The parent is always a zone or system. |
| `recordings` | Copy tool and launch parent IDs from the terminal alongside the existing owner. Start with an index on `(tool_id, parent_id, started_at)`. |

Load the user’s grants per request. Keep `Access` independent of database code. For recording lists, resolve distinct tool and launch-parent pairs for each owner relationship and filter in SQL before paging. Never reconstruct an old path from a tool’s current parent. Add caching only if measurements warrant it.

### Import and retirement

Replace the blanket permission reset in `ToolStore.replaceAll` with these rules inside the import transaction.

| YAML change | Import behavior |
| --- | --- |
| Omit a scope with history | Retire it. Keep and report its exceptions for roles still present. Include them in later exports. |
| Omit a role | Delete the role, memberships and all its permissions, including retained exceptions. Adding that role ID again creates a new role with only the grants in the file. |
| Return a retired tool ID in its original zone | Reactivate the tool. Apply the file’s permissions. Name every retained exception dropped in the import summary, identifying the role, scope and setting. |
| Return a tool ID in another zone | Reject the import. A transfer requires a new ID. |
| Omit an exception on an active tool | Restore inheritance for that setting. |

**Milestone 4 extension.** Repeat the case below with Restore explicitly listed as `retired: true`. Keep the exception on export and reimport. Then remove only the exception. Preview must identify the role, scope, setting and newly visible old casts. Verify that apply restores inheritance while Restore stays retired and cannot launch.

**Regression case.** B5 grants Support replay of others’ casts. Restore backup overrides that with None. Omit the tool and its exception, import twice and verify an old cast remains hidden by ID. Return the tool to B5 with its exception and verify it stays hidden. Retire it again, then return it without the exception. Verify the summary names Support, Restore backup and `othersRecordings` and the old cast now inherits Replay. Separately, remove and recreate Support and verify no former grants return.
