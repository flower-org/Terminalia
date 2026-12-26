# Terminalia access and administration roadmap

**Agreed roadmap · Baseline `398cef8`**

[Access control and administration](ACCESS-AND-ADMIN.md) defines the behavior. The next task is **1.4, protect recording creation and cleanup**.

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

| Task | Acceptance check |
| --- | --- |
| 4.1 · Immutable tool versions, revisions and YAML round trips | Export includes retired scopes and retained exceptions. Import shows the diff. Reject stale edits and preserve versions on unchanged imports. |
| 4.2 · Admin API, audit and deployment modes | One JAR, port, configuration file and database account in default `both` mode. A separate `admin` instance leaves live terminals alone and never claims the database. A `gateway` account can write `gateway_claims`. |
| 4.3 · Tools | Manage zones, systems and commands. Show who can run a new tool and who gains access when restrictions change. Show reviewer coverage for a new zone. |
| 4.4 · People and Roles | Explain effective access by role. Add exceptions, show inheritance, warn about ineffective limits and count existing casts affected by new access. |
| 4.5 · History | Show actors, versions, safe differences and outcomes. Exclude secret values and sensitive arguments. |

YAML remains the only configuration writer through milestone 3. Retain atomic, validated, idempotent import throughout. Add revision conflict checks before enabling a second writer.

### 5. Setup command

Create the local CA, server certificate, first admin certificate and identity mapping. Verify initial sign-in and safe reruns without overwriting existing credentials.

### 6. Zone editors

First enforce admin-controlled allowlists for local accounts, SSH host/account pairs and secrets. Start empty. Then let trusted zone editors maintain local and SSH tools and grant existing roles launch rights, including their own. Test cross-zone requests, shared accounts, recording restrictions, membership changes and Podman restrictions.

## Implementation contract for milestone 2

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

**Regression case.** B5 grants Support replay of others’ casts. Restore backup overrides that with None. Omit the tool and its exception, import twice and verify an old cast remains hidden by ID. Return the tool to B5 with its exception and verify it stays hidden. Retire it again, then return it without the exception. Verify the summary names Support, Restore backup and `othersRecordings` and the old cast now inherits Replay. Separately, remove and recreate Support and verify no former grants return.
