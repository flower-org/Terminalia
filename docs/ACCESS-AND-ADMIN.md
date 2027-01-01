# Access control and administration

**Agreed design.** Simple by default. Sophisticated if and when needed. See [DESIGN.md](DESIGN.md) for current behavior and the [implementation roadmap](ACCESS-ROADMAP.md) for delivery order and acceptance checks. Since 4.8, launch and recording rights follow the [permission model](PERMISSION-RULES.md): launch rules on zones, systems and tools, variants for narrower rights, and recordings that follow launch. Configuration files have one format, `format: 3`, and the database one schema, version 11, with no upgrade.

Start with one rule, on the zone:

```yaml
zones:
  a:
    name: A
    launch: { roles: { rules: { support: allow } } }
```

Bob belongs to support. He can run the commands in A, including ones added later, unless a rule nearer to a command says otherwise. Add a rule to a system or a tool only when it needs different rights.

## What Bob sees

A **zone** is a team's area. A **system** groups tools inside a zone. A **tool** defines one command and can also sit directly in a zone. Tools without a named zone belong to the built-in General zone. A system named General is ordinary.

- Keep the existing tabs, folding systems and command forms. Show only runnable tools and their ancestors. With no access to C, Bob sees no trace of C in tabs, API results, filters or counts.
- A reviewer sees recordings only of tools they may launch now. A recording shows the path it was launched at, with the names of that time, which can differ from where its tool is now; the arrow to the tool goes to its current place. An editor can see an empty zone in Admin.
- Check every request on the server, including direct lookups by ID. Filter before pagination. Recording rights never grant access to a live terminal.

## How permissions work

A launch is denied unless a launch rule allows it. Rules are on zones, systems and tools, under `launch`: a rule for all, one per role and one per user, by their certificate identity, each `allow` or `deny`.

- **The nearest rule counts, for each role and user on their own**: the tool's, or else its system's, or else its zone's. So does the rule for all. A rule of a zone or system also applies to tools added later.
- **`mode: replace`** makes the roles', or users', rules start empty at that zone, system or tool, instead of with those inherited. The default, `merge`, keeps what's inherited and adds its own.
- **Whether a person may launch a tool**, from those rules, in this order: their own rule; else their roles' rules, where one Allow is enough; else the rule for all; else it's denied. A Deny of a role is no ban: another role of theirs can allow the tool, and their own rule decides before both.
- **A variant is a narrower right**: a tool of its own, with `variantOf` and `limits`, that runs exactly what its base runs with those parameters narrowed. It has its own launch rules and its own recordings, and needs no right to its base. Rights to the base don't count for it either.
- **A role says what its users are**: `admin`, `reviewer` or `manageTerminals`. It allows no launch by itself.

What someone may see of recordings goes by what they may launch now, and by their kind, the highest of their roles':

| Kind | Sees |
| --- | --- |
| User | Their own recordings of the tools they may launch now |
| Reviewer, from a role with `reviewer: true` | Everyone's recordings of those tools |
| Admin | The same as a reviewer, and every recording in the list, to delete it |

Seeing a recording means replaying it and downloading it, as a cast or as a page that plays by itself. Rights are for past recordings too, from the next request: losing the right to launch a tool hides its earlier recordings, also one's own. A recording goes by its tool, wherever the tool was then.

Revoking launch rights stops new launches. Running terminals continue. Disabling a user still ends their terminals. `manageTerminals` remains installation-wide.

**People explains each decision.** For each tool someone could launch now, it says whether they may, and why: which tier decided, their own rule, their roles' or the rule for all, the rules that did, and the rules that reach them but were overridden. A denial is one of four kinds: by a rule on the tool itself, by a rule inherited from its system or zone, by the rule for all, or by default, as no rule is for them. A variant is explained by its own rules, whatever its base's say. A tool that can't be used shows why, without a denial made up for it. Limits of sensitive parameters are never shown.

### Launch safeguards

- Zone and system rules cover future tools. Before saving a new tool, show **Can be run by** with the effective roles. Show who gains access on moves and when removing rules.
- A tool that only its own rules may open uses `all: deny` with roles' and users' rules replaced, as in Explicit only below. What its zone or system allows then doesn't reach it. No backend, Podman included, is handled differently.
- Only a variant narrows parameters, and only its own rules allow it: constraints are never combined from different roles. Validate schema, defaults, omitted parameters and limits on import, save, preview and launch.
- Refuse limits that don't suit their base or narrow nothing. A variant the database has otherwise than an import would leave it can't be used, whatever its rules say. Never fall back to its base or a broader Allow. A broken rule allows nothing. The import's report names each rule removed, with what's inherited instead, and variants that may allow more as their base changed.
- The rules editor previews each save, as a zone's, system's or tool's whole block, before it's written: who may launch a tool below and couldn't, or the other way round, with the rules that decide; newly visible recordings of others, counted through 1,001 and confirmed; each damaged rule of the scope the save replaces or removes, confirmed; and, for an added Allow for all, whom it lets in, who already could, and who a Deny of theirs or their roles' still keeps out. It marks rules with no effect today, shows what a removed rule reveals of what's inherited, and says that an empty replacement allows nothing through its tier while the others still can. A save against an older revision is refused; the draft stays, and needs a new preview.

### Recording at launch

Creating a recording and removing it after a failed launch both require verified storage. If storage is unavailable, refuse a tool that requires recording. A best-effort tool may start without recording. Audit that failure. The launch response reports whether recording actually started, independently of the caller's replay rights. The terminal page shows **Not recorded** for an unrecorded session.

## Data and history

| Storage | What to keep |
| --- | --- |
| `scopes` | Stable ID, kind (zone, system or tool), parent, name and retired status. Also the rule for all and whether roles' and users' rules replace those inherited. Use stable IDs in YAML too. |
| `launch_role_rules`, `launch_user_rules` | One row per scope and role, or user, with Allow or Deny. |
| `tools` | The current version, and `variant_of`, a variant's base, which never changes. A variant's limits are in its definition. |
| `terminals` | Owner, tool ID and version, one launch parent ID (system or zone), display names and effective recording requirement at launch. |
| `tool_versions` | Every definition a tool has had, by tool ID and version. Rows are only added. A tool points to its current version and a terminal to the one it launched with. |
| `configuration` | One row: the current revision, and whether the browser has ever changed anything. Every configuration change locks and updates it. |
| `configuration_revisions`, `configuration_changes` | When and by whom each revision was made, and what it changed for each user, role, scope and tool. Values that may be secret are left out. |

The gateway, the recordings, People and the import decide with the same code: `LaunchRules` for the rules and `Launchability` for whether a tool can be used at all. For recordings, resolve the IDs of the tools the user may launch now, then filter by those in SQL before paging: a recording goes by its tool ID, not by the path it was launched at. Show the affected count before saving. Renaming a scope preserves its identity.

Tools and systems never change zone. A tool can move within its zone and keeps its own rules. Each cast keeps its launch parent. To transfer a tool across zones, an admin copies it with a new ID and no rules, checks destination restrictions and inherited access, then retires the original.

When YAML omits a zone, system or tool, retire it and keep its launch rules. The [milestone 4 export rules](ADMIN-UI.md#what-an-export-contains) distinguish omission from explicitly listing a retired scope with its rules. Removing a role deletes its memberships and launch rules, including those kept for retired scopes. Reintroducing the role creates a new role with only the rules in the file.

A retired tool ID returning in its original zone identifies the same tool. Its rules come from the file again. The import summary names every kept rule dropped on return, since what's inherited instead can expose past casts. Reject the same tool ID in a different zone.

The database is authoritative. YAML export includes its revision, and importing an export changes nothing. Import shows differences, refuses changes based on stale revisions and validates the whole result before applying it atomically. Unchanged imports create no new versions.

## Recording deletion

Only installation admins may delete recordings. Admin status grants replay and download only of recordings of tools the admin may launch, as for a reviewer. Show the identifying metadata needed to confirm deletion, including path, owner and time. Require a reason where recording is mandatory. Refuse active recordings and allow finished ones, including unreadable casts.

Recheck authority and state. Save the deletion request and audit event atomically and immediately block new reads. The gateway attempts removal promptly and retries pending work during hourly cleanup, including after restart. Keep the row marked “Deleted by Sam” until normal expiry. Preserve terminal history and append-only audit events. Distinguish pending file removal from completion. Deletion cannot recall downloads, backups or replays already open.

**Verify storage before manual deletion or automatic expiry.** The recordings directory contains a marker file with an ID also stored in the database. The first start creates the marker and stores its ID in the database. Later starts never replace a stored ID. If the directory is lost for good, an admin deletes the stored ID, and the next start accepts the current directory. If the marker is absent or mismatched, stop both kinds of deletion. Preserve files, rows and pending work. A missing recording file alone proves nothing about whether the disk is mounted.

Return actions per recording. Check metadata, replay, both download formats and deletion independently. Audit allowed and refused operations. Keep inaccessible and nonexistent IDs indistinguishable.

## Administration

**Admin** manages the catalog, identities, roles, recording policy and execution restrictions. Admins may grant themselves access. Log every change. Name the first admin in configuration for recovery. Warn that reassigning a certificate identity transfers access to the user's history.

**Zone editor** is a trusted administrator of one zone. Dana can maintain its systems and local and SSH tools, and add launch rules for existing roles, including her own. She cannot change memberships, the reviewer flag, execution restrictions or other zones. Only admins edit Podman tools or their launch rules.

Each zone starts with empty lists of allowed local accounts, SSH host/account pairs and secret references. Only admins change them. Enforce them on save and launch. Recording is required unless an admin relaxes it for the zone. Warn when zones share accounts. An editor can run code under permitted accounts and could expose any permitted secret.

### Admin pages and configuration

Authorized changes take effect on save. Check the expected revision to prevent lost edits. [Admin UI and configuration](ADMIN-UI.md) describes People, Roles, Rules, Tools and History, including import, export and concurrent edits.

## Deployment

One JAR, one HTTPS port, one configuration file and one MySQL account. Keep client certificate authentication, CSRF protection and the content security policy. Treat terminal output as untrusted.

| Mode | Behavior |
| --- | --- |
| `both` (default) | Gateway and Admin share a listener and database account. That account can change configuration. |
| `gateway` | Operator features only. A separate account can read configuration and needs write access to `gateway_claims` alongside its runtime privileges. |
| `admin` | Admin UI and API only. Never claim the database or run terminal cleanup. Request deletion through the database without recording files or decryption keys. |

The [agreed scope of milestone 4](ADMIN-UI.md#scope) has a read-only setting for the combined application and defers separate modes. For isolation, run the same JAR twice with `TERMINALIA_MODE=gateway` and `TERMINALIA_MODE=admin` on different ports or hosts, using separate accounts against one database.

## Acceptance cases

Test these through the UI and the API. Bob's role, support, has these launch rules, in `format: 3`. Places and tools that aren't shown, and other keys of a tool, are left out.

```yaml
roles:
  support: { reviewer: true }
zones:
  a:
    name: A
    launch: { roles: { rules: { support: allow } } }
    systems:
      a3: { name: A3, launch: { roles: { rules: { support: deny } } } }
  b:
    name: B
    launch: { roles: { rules: { support: deny } } }
    systems:
      b5: { name: B5, launch: { roles: { rules: { support: allow } } } }
  c: { name: C }
tools:
  - id: verify-backup
    name: Verify backup
    zone: a
    system: a3
    params: { database: { type: enum, values: [reporting, production] } }
    launch: { roles: { rules: { support: deny } } }
  # Support's limited grant: a variant with its own rules
  - id: verify-backup-support
    name: Verify backup (support)
    zone: a
    system: a3
    variantOf: verify-backup
    limits: { database: [reporting] }
    launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
  - id: restore-backup
    name: Restore backup
    zone: b
    system: b5
    launch: { roles: { rules: { support: deny } } }
  # Only its own rules count: none of what it would inherit
  - id: explicit-only
    name: Explicit only
    zone: a
    launch: { all: deny, roles: { mode: replace }, users: { mode: replace } }
```

- **Bob** runs Verify backup in A3 only for reporting, through support's variant; the base stays denied to him. A broken limit or rule never gives more. In B5 he runs the ordinary tools and, as a reviewer, sees colleagues' recordings of them, but none of Restore backup. Moving Restore backup within B keeps them hidden. Explicit only stays unavailable even after another role allows all of A. Zone C stays invisible.
- **People** explains each of Bob's tools by the kind of decision. Restore backup and Verify backup are denied by a rule on the tool itself; A3's other tools and B's by an inherited rule; Explicit only by the rule for all; C's tools by default, as no rule is for him. Those last two are folded under **Not for them**. His variant is explained by its own rules, whether he may launch its base or not.
- **Alice** is a reviewer whose rules allow the ClickHouse commands and deny MySQL's. She sees everyone's recordings of the ClickHouse commands, and replays and downloads them. She sees no recording of a MySQL command, her own included, in the list or by its ID. Being a reviewer gives her no deletion, which needs an admin.
- **Carol** is a reviewer for one command. Every recording of it that she sees, hers or another's, she may both replay and download, as a cast or as a page that plays by itself. She can't delete it.
- **Erin** launches a Production command and sees her recording. Once an import takes her launch rule away, from the next request she sees none of her recordings of it, earlier ones included, until it's given back.
- **Dana** and **Sam** belong with zone and tool editing: their cases are acceptance checks of [4.10 and 4.11](ACCESS-ROADMAP.md).

## Deferred

Separate role grants for deleting own and others' recordings can follow if needed, only where recording is optional. Also deferred are second-person approval, delegated Podman editing and an access simulator.
