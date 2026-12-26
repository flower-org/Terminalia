# Access control and administration

**Agreed design.** Simple by default. Sophisticated if and when needed. See [DESIGN.md](DESIGN.md) for current behavior.

Start with one row on the Roles screen.

| Role | Zone | Launch |
| --- | --- | --- |
| Support | A | Allow |

Bob belongs to Support. He can run commands in A, including new ones, unless an exception applies or a tool requires an explicit grant. Use **Add exception** only when a system or command needs different rights.

## What Bob sees

A **zone** is a team's area. A **system** groups tools inside a zone. A **tool** defines one command and can also sit directly in a zone. Tools without a named zone belong to the built-in General zone. A system named General is ordinary.

- Keep the existing tabs, folding systems and command forms. Show only runnable tools and their ancestors. With no access to C, Bob sees no trace of C in tabs, API results, filters or counts.
- A reviewer can see an authorized recording's path without a runnable tool or tab. An editor can see an empty zone in Admin. Link to the current tool only when the user may run it.
- Check every request on the server, including direct lookups by ID. Filter before pagination. Recording rights never grant access to a live terminal.

## How permissions work

Resolve each setting independently within each role. Start at the tool, then its system if any, then its zone. Use the first explicit value. **Inherit** follows the parent. **Not from this role** sets launch to Off. For recordings, **None** has the same effect. Both cancel only what this role would inherit.

| Setting | Explicit choices |
| --- | --- |
| Launch | Not from this role, Allow, or Allow with parameter limits on a tool |
| Own recordings | None, Replay, Download |
| Other people's recordings | None, Replay, Download |

Combine roles by accepting any complete launch grant and taking the highest recording level for each owner relationship. Download includes replay. Without a grant, access is denied.

**Users may replay their own recordings** is on by default in each zone. It grants Replay to everyone for their own casts in that zone, just like an additional role. Adding a role with None cannot take that away. Turn the setting off in Production to require explicit grants for own replay.

### Launch safeguards

- Zone and system Allow cover future tools. Before saving a new tool, show **Can be run by** with the effective roles. Show who gains access on moves and when removing restrictions.
- **Require explicit launch permission** ignores inherited launch grants. Only a role naming this tool with a valid launch grant can run it. Recording rights still inherit. Show who gains access before turning the checkbox off. For Podman it is always on.
- Only tools can have parameter limits. One role must allow the complete request. Never combine constraints from different roles. Validate schema, defaults, omitted parameters and limits on save, preview and launch.
- Reject edits that invalidate limits. If a stored limit is invalid, treat that role's grant as Off. Never fall back to a broader Allow. Other valid roles still work. Show any widening before **Reset to Inherit**. Warn when another role bypasses a limit, for example “Bob can also run this without limits through Operators.”

## Data and history

| Storage | What to keep |
| --- | --- |
| `scopes` | Stable ID, kind (zone, system or tool), parent, name and retired status. Use stable IDs in YAML too. |
| `role_permissions` | One row per role and scope. One nullable column per setting. SQL `NULL` means Inherit. Limits belong only to tool grants. |
| `terminals` | Owner, tool ID and version, zone ID, optional system ID and all display names at launch. |
| `tool_versions` | Immutable definitions for History, introduced in milestone 4. |

Use one Java resolver across endpoints. For recordings, resolve current rights against distinct **launch paths**, then filter in SQL before paging. A replay grant covers past casts too. Show the affected count before saving. Renaming a scope preserves its identity.

Moving a tool within its zone keeps its exceptions. Each cast stays under its original system even if the tool moves. A tool never changes zone. To transfer it, an admin copies it with a new ID and no grants, checks destination restrictions and inherited access, then retires the original. Retire zones, systems and tools with history. Keep their exceptions so removing a command cannot expose old recordings.

The database is authoritative. YAML export includes its revision. Import shows differences, refuses stale revisions and validates the whole result before applying it atomically. Unchanged imports create no new versions.

## Recording deletion

Only installation admins may delete recordings. Admin status alone grants neither replay nor download. Show the identifying metadata needed to confirm deletion, including path, owner and time. Require a reason where recording is mandatory. Refuse active recordings and allow finished ones, including unreadable casts.

Recheck authority and state. Save the deletion request and audit event atomically and immediately block new reads. The gateway attempts removal promptly and retries pending work during hourly cleanup, including after restart. Keep the row marked “Deleted by Sam” until normal expiry. Preserve terminal history and append-only audit events. Distinguish pending file removal from completion. Deletion cannot recall downloads, backups or replays already open.

**Verify storage before manual deletion or automatic expiry.** The recordings directory contains a marker file with an ID also stored in the database. The first start creates the marker and stores its ID in the database. Later starts never replace a stored ID. If the directory is lost for good, an admin deletes the stored ID, and the next start accepts the current directory. If the marker is absent or mismatched, stop both kinds of deletion. Preserve files, rows and pending work. A missing recording file alone proves nothing about whether the disk is mounted.

Return actions per recording. Check metadata, replay, both download formats and deletion independently. Audit allowed and refused operations. Keep inaccessible and nonexistent IDs indistinguishable.

## Administration

**Admin** manages the catalog, identities, roles, recording policy and execution restrictions. Admins may grant themselves access. Log every change. Name the first admin in configuration for recovery. Warn that reassigning a certificate identity transfers access to the user's history.

**Zone editor** is a trusted administrator of one zone. Dana can maintain its systems and local and SSH tools, and grant launch rights to existing roles, including her own. She cannot change memberships, recording rights, execution restrictions or other zones. Only admins edit Podman tools or grant their launch rights.

Each zone starts with empty lists of allowed local accounts, SSH host/account pairs and secret references. Only admins change them. Enforce them on save and launch. Recording is required unless an admin relaxes it for the zone. Warn when zones share accounts. An editor can run code under permitted accounts and could expose any permitted secret.

### Four Admin screens

| Screen | Main tasks |
| --- | --- |
| Tools | Maintain zones, systems, tools and arguments. Review recording policy and affected access before saving. |
| People | Manage identities and memberships. Explain each right and its source on the person's page. |
| Roles | Start with zone defaults. Add system or tool exceptions, see inherited values and reset them. |
| History | Inspect versions, safe before/after summaries, actors and outcomes. Exclude secrets and sensitive values. |

Authorized changes take effect on save. Check the expected revision to prevent lost edits.

## Deployment

One JAR, one HTTPS port, one configuration file and one MySQL account. Keep client certificate authentication, CSRF protection and the content security policy. Treat terminal output as untrusted.

| Mode | Behavior |
| --- | --- |
| `both` (default) | Gateway and Admin share a listener and database account. That account can change configuration. |
| `gateway` | Operator features only. A separate account can read configuration and needs write access to `gateway_claims` alongside its runtime privileges. |
| `admin` | Admin UI and API only. Never claim the database or run terminal cleanup. Request deletion through the database without recording files or decryption keys. |

For isolation, run the same JAR twice with `TERMINALIA_MODE=gateway` and `TERMINALIA_MODE=admin` on different ports or hosts, using separate accounts against one database.

## Acceptance cases

Test these examples through the UI and API. Bob's Support role has the following settings. A dash means Inherit.

| Location | Launch | Own casts | Others' casts |
| --- | --- | --- | --- |
| Zone A | Allow | Download | None |
| A → A3 | Not from this role | Replay | — |
| A → A3 → Verify backup | Only database = reporting | — | — |
| Zone B | Not from this role | Replay | None |
| B → B5 | Allow | — | Replay |
| B → B5 → Restore backup | Not from this role | — | None |

- **Bob** can run Verify backup for reporting only in A3. A broken limit never grants broader access. In B5 he can run ordinary tools and replay colleagues' casts except Restore backup. Moving Restore within B keeps old casts hidden. A new explicit-only tool in A stays unavailable even after another role grants all of A. C stays invisible.
- **Alice** reviews others' ClickHouse casts without launch, download, deletion or MySQL access. Only the zone setting lets her replay her own past casts. Adding a role with own None preserves that access.
- **Carol** downloads her own ClickHouse casts and only replays others'. She cannot delete either.
- **Dana** maintains ClickHouse Recovery within allowed SSH pairs. Refuse MySQL changes, Podman grants, membership edits and unauthorized secrets.
- **Erin** launches a Production command. With own replay disabled and no recording grant, she sees no casts.
- **Sam** creates a tool and grants access alone. He deletes a finished mandatory recording with a reason and without replay access. History records the actions.

## Delivery milestones

Include API contracts, examples, documentation and tests for allowed and refused actions. Use disposable databases for integration tests. Only the user commits.

1. **Safety fixes — done in `85bf19d`.** Gateway ownership, shutdown on loss of renewal and rejection of incompatible limits.
2. **IDs, hierarchy, recording rights and YAML.** Add schema versioning, stable scopes and role resolution. Test independent roles, exceptions, explicit-only tools, historical paths, filtered pagination and YAML renames.
3. **Admin deletion.** Implement confirmation, auditing and storage checks. Test missing and wrong disks, restart, duplicate requests, unreadable files and concurrent expiry.
4. **Admin UI, immutable tool versions, modes and History.** Build the four screens. Verify stale edits, export/import round trips, single-account startup and split Admin alongside a live terminal.
5. **Setup command.** Create a local CA, server and first admin certificates and the initial admin mapping. Test first sign-in and safe reruns without overwriting certificates.
6. **Zone editors.** Enforce delegated editing boundaries. Test empty lists, shared accounts, broad grants and cross-zone and Podman restrictions.

## Deferred

Separate role grants for deleting own and others' recordings can follow if needed, only where recording is optional. Also deferred are second-person approval, delegated Podman editing and an access simulator.
