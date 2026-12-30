# Access control and administration

**Agreed design.** Simple by default. Sophisticated if and when needed. See [DESIGN.md](DESIGN.md) for current behavior and the [implementation roadmap](ACCESS-ROADMAP.md) for delivery order and acceptance checks.

**Partly superseded in 4.8.** The [permission model](PERMISSION-RULES.md) replaced how launch and recording rights work: launch rules on zones, systems and tools instead of a role's settings and exceptions; variants instead of a role's parameter limits; and recordings that follow launch, with a role's `reviewer` flag, instead of own and others' levels, the zone's own-replay setting and explicit launch permission. Where this document says otherwise, about the Roles grid, `role_permissions`, limits on grants or own replay, DESIGN.md describes what is built. Configuration files have one format, `format: 3`, and the database one schema, version 11, with no upgrade. The rest, recording deletion, administration, deployment and the acceptance cases' intent, still holds.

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

Revoking launch rights stops new launches. Running terminals continue. Disabling a user still ends their terminals. `manageTerminals` remains installation-wide.

### Launch safeguards

- Zone and system Allow cover future tools. Before saving a new tool, show **Can be run by** with the effective roles. Show who gains access on moves and when removing restrictions.
- **Require explicit launch permission** ignores inherited launch grants. Only a role naming this tool with a valid launch grant can run it. Recording rights still inherit. Show who gains access before turning the checkbox off. For Podman it is always on.
- Only tools can have parameter limits. One role must allow the complete request. Never combine constraints from different roles. Validate schema, defaults, omitted parameters and limits on save, preview and launch.
- Reject edits that invalidate limits. If a stored limit is invalid, treat that role's grant as Off. Never fall back to a broader Allow. Other valid roles still work. Show any widening before **Reset to Inherit**. Warn when another role bypasses a limit, for example “Bob can also run this without limits through Operators.”

### Recording at launch

Creating a recording and removing it after a failed launch both require verified storage. If storage is unavailable, refuse a tool that requires recording. A best-effort tool may start without recording. Audit that failure. The launch response reports whether recording actually started, independently of the caller's replay rights. The terminal page shows **Not recorded** for an unrecorded session.

## Data and history

| Storage | What to keep |
| --- | --- |
| `scopes` | Stable ID, kind (zone, system or tool), parent, name and retired status. Use stable IDs in YAML too. |
| `launch_role_rules`, `launch_user_rules` | Since 4.8, instead of `role_permissions`: one row per scope and role, or user, with Allow or Deny. A scope's rule for all and its replace modes are columns of `scopes`. A variant's limits are in its definition, and `tools.variant_of` names its base. |
| `terminals` | Owner, tool ID and version, one launch parent ID (system or zone), display names and effective recording requirement at launch. |
| `tool_versions` | Every definition a tool has had, by tool ID and version. Rows are only added. A tool points to its current version and a terminal to the one it launched with. |
| `configuration` | One row: the current revision, and whether the browser has ever changed anything. Every configuration change locks and updates it. |
| `configuration_revisions`, `configuration_changes` | When and by whom each revision was made, and what it changed for each user, role, scope and tool. Values that may be secret are left out. |

Use one Java resolver across endpoints. For recordings, resolve current rights against distinct **launch paths**, then filter in SQL before paging. A replay grant covers past casts too. Show the affected count before saving. Renaming a scope preserves its identity.

Tools and systems never change zone. A tool can move within its zone and keeps its exceptions. Each cast keeps its launch parent. To transfer a tool across zones, an admin copies it with a new ID and no grants, checks destination restrictions and inherited access, then retires the original.

When YAML omits a zone, system or tool, retire it and preserve its exceptions for surviving roles. The [milestone 4 export rules](ADMIN-UI.md#what-an-export-contains) distinguish omission from explicitly listing a retired scope and editing its exceptions. Removing a role deletes its memberships and permissions, including retained exceptions. Reintroducing the role creates a new role with only the grants in the file.

A retired tool ID returning in its original zone identifies the same tool. Its active permissions come from the file again. The import summary names every retained exception dropped on return, since restoring inheritance can expose past casts. Reject the same tool ID in a different zone.

The database is authoritative. YAML export includes its revision. Import shows differences, refuses changes based on stale revisions and validates the whole result before applying it atomically. Unchanged imports create no new versions.

## Recording deletion

Only installation admins may delete recordings. Admin status alone grants neither replay nor download. Show the identifying metadata needed to confirm deletion, including path, owner and time. Require a reason where recording is mandatory. Refuse active recordings and allow finished ones, including unreadable casts.

Recheck authority and state. Save the deletion request and audit event atomically and immediately block new reads. The gateway attempts removal promptly and retries pending work during hourly cleanup, including after restart. Keep the row marked “Deleted by Sam” until normal expiry. Preserve terminal history and append-only audit events. Distinguish pending file removal from completion. Deletion cannot recall downloads, backups or replays already open.

**Verify storage before manual deletion or automatic expiry.** The recordings directory contains a marker file with an ID also stored in the database. The first start creates the marker and stores its ID in the database. Later starts never replace a stored ID. If the directory is lost for good, an admin deletes the stored ID, and the next start accepts the current directory. If the marker is absent or mismatched, stop both kinds of deletion. Preserve files, rows and pending work. A missing recording file alone proves nothing about whether the disk is mounted.

Return actions per recording. Check metadata, replay, both download formats and deletion independently. Audit allowed and refused operations. Keep inaccessible and nonexistent IDs indistinguishable.

## Administration

**Admin** manages the catalog, identities, roles, recording policy and execution restrictions. Admins may grant themselves access. Log every change. Name the first admin in configuration for recovery. Warn that reassigning a certificate identity transfers access to the user's history.

**Zone editor** is a trusted administrator of one zone. Dana can maintain its systems and local and SSH tools, and grant launch rights to existing roles, including her own. She cannot change memberships, recording rights, execution restrictions or other zones. Only admins edit Podman tools or grant their launch rights.

Each zone starts with empty lists of allowed local accounts, SSH host/account pairs and secret references. Only admins change them. Enforce them on save and launch. Recording is required unless an admin relaxes it for the zone. Warn when zones share accounts. An editor can run code under permitted accounts and could expose any permitted secret.

### Admin pages and configuration

Authorized changes take effect on save. Check the expected revision to prevent lost edits. [Admin UI and configuration](ADMIN-UI.md) describes People, Roles, Tools and History, including import, export and concurrent edits.

## Deployment

One JAR, one HTTPS port, one configuration file and one MySQL account. Keep client certificate authentication, CSRF protection and the content security policy. Treat terminal output as untrusted.

| Mode | Behavior |
| --- | --- |
| `both` (default) | Gateway and Admin share a listener and database account. That account can change configuration. |
| `gateway` | Operator features only. A separate account can read configuration and needs write access to `gateway_claims` alongside its runtime privileges. |
| `admin` | Admin UI and API only. Never claim the database or run terminal cleanup. Request deletion through the database without recording files or decryption keys. |

The [agreed scope of milestone 4](ADMIN-UI.md#scope) has a read-only setting for the combined application and defers separate modes. For isolation, run the same JAR twice with `TERMINALIA_MODE=gateway` and `TERMINALIA_MODE=admin` on different ports or hosts, using separate accounts against one database.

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

## Deferred

Separate role grants for deleting own and others' recordings can follow if needed, only where recording is optional. Also deferred are second-person approval, delegated Podman editing and an access simulator.
