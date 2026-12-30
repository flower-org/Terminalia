# 4.8b plan: recording visibility, role kinds, exposure and the migration report

**Status:** plan revision 2, approved on 2026-12-29 with two corrections, made here: stable identities in the digest, and today's rules for which recordings are counted. Steps 1–3 may start; steps 4–6 follow these corrections.

**Superseded from step 4 on by the [4.8 simplification](PLAN-4.8-simplification.md)** (approved 2026-12-29, done). Steps 1–3, the model, the resolver's use, recording visibility, role kinds, exposure and the Roles page's flags, were built and approved. Steps 4–6, the migration of recording settings, the migration report and its acceptance, were dropped, with schema version 10 and the upgrade: there's one file format, `format: 3`, one schema, version 11, and no migration.

Part of [4.8, Permission model](ACCESS-ROADMAP.md#48--permission-model), after [4.8a](PLAN-4.8a.md). 4.8c covers People explanations, Bob's acceptance cases, the remaining import and export work, and the docs for the new model. [Permission rules](PERMISSION-RULES.md) stays untouched, and so does its proposal status.

## Decisions

| Decision | Verdict |
|---|---|
| Schema version | **Version 10**, with a direct 8 → 10 upgrade and one acceptance. -10 while upgrading. Version 9 is refused with an explanation. |
| Stored `reviewer` flag | Approved: derived by the migration, then editable by admins. |
| Download follows visibility | Approved: every newly acquired download right is reported explicitly. |
| Accept the whole report | Approved: losses as well as gains. |

### Owner decisions this plan implements

From [the 4.8a plan](PLAN-4.8a.md#owner-decisions-for-48):

- **Admin** sees what a reviewer sees, plus configuration and recording deletion. Manage all terminals stays independent. The configured recovery admin keeps its admin capabilities, but gets no reviewer visibility from that setting alone.
- **Role kinds** are derived automatically. The migration's widening report must be explicitly accepted before it's applied.
- After 4.8b, a 4.8a-era file's recording entries are translated, with a report, like format 1 files.

## Versions

- **Version 10** is the complete 4.8 schema: 4.8a's launch rules and variants, and 4.8b's recording model.
- **The 4.8a binary** checks for exactly 9, so it refuses 10 and -10.
- **Version 9** existed only in disposable environments. The new binary, `upgrade` included, refuses it: "Version 9 was a development schema of 4.8 and can't be upgraded. Restore the version 8 backup and upgrade that, or import an export into a new database."
- **The upgrade** goes from 8 straight to 10. `Upgrade.FROM` becomes 8 explicitly, instead of `SCHEMA_VERSION - 1`, and the marker is -10. 4.8a's stages, checks and recovery stay as they are. The new steps are added to stages L, S, D, V and C, and acceptance to P, M and D.

## The model

As in [Permission rules](PERMISSION-RULES.md#recordings-follow-launch):

- **A person's kind** is the highest kind among their assigned roles: admin, then reviewer, then user. Someone without roles is a user. The configured recovery admin counts only by their roles.
- **A role's kind** is admin if `admin` is set, otherwise reviewer if `reviewer` is set, otherwise user. The two flags are independent: removing `admin` from a role with `reviewer` set leaves a reviewer, and from one without it leaves a user. The Roles page shows both flags and says which kind results.
- **On a command the person may launch now:**
  - a user sees their own recordings of it
  - a reviewer or admin sees everyone's, earlier ones included
- **On any other command,** nobody sees its recordings, owners and admins included.
- **"May launch now"** is exactly what the gateway uses to list and launch tools: the launch rules allow it, and the tool is usable (`ToolStore.usable`: active, its definition valid, a variant's base active and its limits valid). A damaged or unusable command gives no recording visibility, whatever its rules say. Nobody sees a retired command's recordings.
- **Seeing** includes the metadata, replay and both download formats.
- **Which command:** the recording's `tool_id`, with its current launch rules and current place. The historical launch path no longer decides visibility; it stays for display and for the report.
  - Earlier recordings of a split command stay with the original.
  - A variant's recordings follow the variant's rules.
- **Unchanged:**
  - Deleting recordings stays an admin capability, with the metadata it needs. It gives neither replay nor download.
  - Recording rights never give access to a live terminal.
  - Manage all terminals is unchanged.

## Persistence, version 10

- **`roles.reviewer`:** a boolean, false by default.
- **`role_permissions`** (after 4.8a, only the recording columns) and **`scopes.own_replay`:** kept until validation, then dropped in stage C.
- **`schema_upgrade`** gains the accepted report: its digest, and the report itself, so that validation, clean-up and resumed runs never need to rebuild it from columns already dropped.
- **History** records changes of a role's kind. Existing history rows are never touched.

## Resolver

One `Launchability` function, shared with the gateway, says which tools a person may launch now: launch rules plus `ToolStore.usable`. `ToolStore`'s listing and launch, and everything below, use it, so they can't disagree.

A `RecordingAccess` resolver replaces the recording part of `Access`. It works from launchability and the person's kind:

- **For one recording:** may they see it, and why. The why is the deciding launch rule (from `LaunchRules`), and their kind with the role that gives it.
- **For lists:** SQL conditions. `tool_id IN (the tools they may launch now)`, and for a user also `user_id = them`. The conditions are applied before paging, as now.
- **One snapshot per request.** Launch rules, roles, kinds and tool definitions are read in one transaction, so a read never combines permissions from different configuration snapshots, even while an import commits.

`Access` keeps only what the migration needs to read version 8 settings, and moves next to `LaunchMigration`.

Callers switched over:
- **Recordings:** list, metadata, replay and both downloads, the per-recording capabilities, and the audit of allowed and refused reads. Inaccessible and nonexistent IDs stay indistinguishable.
- **Terminals:** the responses that expose a recording ID (launch, terminal details and the terminal list) show it only to someone who may see that recording.
- **`TerminalStore`'s recording queries:** the admin listing for deletion keeps showing admins every recording's metadata, with no replay or download.
- **`EffectiveAccess`, `RoleView` and `AdminControllers`:** the per-scope recording settings go. The People API reports the person's kind and what gives it, and per command whether they see their own or everyone's recordings. Its full presentation is 4.8c.
- **The Roles page:** shows and edits both flags, with the resulting kind and the exposure confirmation below.

## Migration of recording settings

One pure function from version 8 recording settings to kinds, used by the upgrade and by every format 1 and format 2 import:

| Today | Becomes |
|---|---|
| A role with `admin` | `admin` kept; `reviewer` set if its others' recordings setting is Replay or Download at any scope, otherwise not |
| A role without `admin` whose others' recordings setting is Replay or Download at any scope, active or retired | `reviewer` set |
| Any other role | Neither: user kind |
| Own recordings settings, and zones' `ownReplay` | Nothing: on a command they may run, everyone sees their own |
| The copies 4.8a made on variants | Dropped with the rest |

So an admin role keeps the reviewer standing its settings gave it if `admin` is later removed, and nothing more. A narrow grant, such as Replay of others' recordings on one tool, makes the whole role a reviewer on every command its members may run. The report shows that.

## The migration report

**Everyone is resolved individually.** Direct user rules make launch access personal: two people with the same roles can differ, as with two reviewers where one has a direct Allow and the other a direct Deny. People are grouped only where their effective access is identical: the same kind, and the same set of launchable tools before and after, and the same version 8 recording levels on every launch path. This applies to the report and to exposure counting alike.

Per person (every user, enabled or not, the configured recovery admin, and a person with no roles), and per command and launch path where their rights change. The paths are every historical path that has recordings, and each command's current path, whether or not it has any recordings yet:

- **Before:** their own and others' rights, each replay and download, from today's model and that path.
- **After:** their own and others' rights, each replay and download, from the new model. Seeing includes both, so a replay-only right that becomes visible is a download gain, reported as such.
- **Count:** the recordings that change for them, through 1,001. Informational.
- **Why,** one or more of:
  - their kind is now reviewer or admin
  - they may not launch the command, or it isn't usable
  - the command is retired
  - own replay was off
  - the command was split, naming the variant they may launch instead
  - downloads now come with seeing
- **Per role:** its derived flags and kind, and the settings that made it a reviewer.

A moved command has rows per historical path: recordings launched under different parents had different rights before, and the same rights after.

### What acceptance binds

The digest is SHA-256 over a canonical, sorted encoding of:

1. **The source:** the configuration revision, number and ID, and the migration's format (the upgrade, format 1 or format 2), and the file's own hash for an import.
2. **Every report row:** the person, the command by tool ID, the historical path by parent ID, and the exact before and after rights: own replay, own download, others' replay, others' download. A person who already exists is their stored user ID and certificate identity. A person the import would create is their certificate identity alone, marked as new: their user ID is only generated when the import is applied, so it can't be part of what's accepted.
3. **Every role:** its ID, `admin`, `reviewer` and resulting kind.
4. **Every split:** the variant, its original command and role, and the reason.
5. **The translated configuration being accepted:** the hash of its canonical format 3 encoding. That's the export's content without the revision number and ID, which the import generates, and with new users by certificate identity, as above. Unlike `Export.yaml`, the encoding works at revision 0 too, so a file restored into a pristine database has a digest.

Counts are left out, as recordings keep arriving while a gateway runs. That can't let an unaccepted change in. Rows are per person, command and path, and cover each command's current path even without recordings. A new recording is launched on its command's current path, so if its visibility changes for anyone, their row is already there and accepted. A path with no row is one where nobody's rights change. The gateway is stopped during the upgrade anyway; for imports, the digest is recomputed under the configuration lock, so a launch that moved nothing can't change it.

## Migration safeguards

- **No acceptance, no change.** If the report has any rows, `upgrade` refuses until it's run with `--accept <digest>` for exactly that report. `upgrade --preview` prints the report and its digest, and `--report FILE` also writes it to a file. A database where nothing changes needs no acceptance.
- **Checked under the configuration lock.** Stage M locks the configuration row, recomputes the report, compares the digest, and stores the digest and the report in `schema_upgrade` in the same transaction as the -10 mark. Stage D, under the same lock, recomputes from the final snapshot and compares again. Imports do the same in their write transaction.
- **A stale acceptance, before D commits.** If D finds a different report, it rolls back and stops, printing the new report and its digest. The procedure is then:
  1. `upgrade --roll-back`, which needs no acceptance and ends with a plain version 8 database
  2. `upgrade --preview`, to review the new report
  3. `upgrade --accept <new digest>`

  A resumed run before D needs the same digest it was marked with, and refuses any other.
- **After D commits,** the accepted report in `schema_upgrade` is the reference. Validation, clean-up and resumed runs read it from there, never from the dropped columns, and need no acceptance again.
- **Validation.** Stage V checks launch equivalence as in 4.8a. It also checks the recordings, while the old settings are still there: for every person and every recording, the new model's answer must equal the accepted report's "after", and every difference from "before" must be one of its rows. Any mismatch stops before anything is dropped.
- **Clean-up.** `role_permissions` and `scopes.own_replay` are dropped in stage C, only once VALIDATED is recorded, one statement at a time, each checked against its before-state and after-state as in 4.8a.
- **Imports.** Every format 1 and format 2 file goes through the migration and the comparison: `ownReplay` defaults to true when left out, and an admin role is a reviewer under the new model with no recording entry at all. Acceptance is skipped only when the report has no rows. Otherwise the file is applied only with `import FILE --accept <digest>`, as the preview printed it. A format 3 file needs no acceptance; its exposure is counted and shown, as today.
- **Nothing in between.** Either version 8 with its settings, or the complete version 10. The export of either can be imported back, through the translation where needed.
- **Already current.** Importing a file that changes nothing reports **Already current**, as today: no acceptance, no revision, no writes.
- **Upgrade instructions.** `Database`'s refusal names the upgrade for version 8 explicitly (today it tests `SCHEMA_VERSION - 1`), and the version 9 explanation for 9.

## Exposure

`Exposure` is rewritten for the new model. It compares two snapshots, resolving people individually as above, and finds the earlier recordings of others that someone may see after but not before. Being generic, it covers every change that can expose:

- launch granted to a reviewer or admin, at any scope (import, until the rules editor in 4.9)
- a direct user rule added or removed
- someone added to a reviewer or admin role (People save)
- a role's kind changed, by either flag (Roles save)
- a command moved to another system, or a retired command returned (import)
- a tier switched from `merge` to `replace` where that removes an inherited denial, a Deny removed, or a role or membership removed so that someone falls through to an All Allow (import, People save, Roles save and removal)
- a user enabled again

Counting keeps today's rules:

- **Distinct recordings.** One recording newly visible to ten reviewers counts once in the confirmation. The report and the preview still name all ten people.
- **Which recordings** are counted is as `TerminalStore.count` does today: every one that isn't failed, deleted or expired. Recordings still in progress, and ones marked unreadable, count: one in progress can be replayed as soon as the change applies, with no further confirmation.
- **Through 1,001,** so that exactly 1,000 shows differently from more than 1,000.
- **Who counts:** people who can sign in: enabled users, and the configured recovery admin if their user exists, disabled or not, as today. Someone disabled sees nothing; enabling them again exposes what their rights allow.
- **Own recordings** gained are listed but not counted: the count is of other people's recordings.
- **Browser saves** recount the exposure inside the save transaction, and refuse a confirmation lower than the recount (`Confirmed.recordings() >= exposure`).

## File format, version 3

- **Roles** gain `reviewer: true`, next to `admin: true`, and lose `access`. Both flags are exported and imported as they are.
- **Zones** lose `ownReplay`.
- **Everything else** is as in format 2.
- **Export** writes format 3.
- **Older formats:** every format 1 and format 2 file is translated, with the report and acceptance above. Mixed keys are rejected.
- **The roadmap's regression case** (Support, B5, Restore backup) is about per-scope recording exceptions, which no longer exist. It becomes a migration case: its report must name the people and recordings it changes.

## Acceptance tests

**Resolver** (unit):
- kinds: admin over reviewer over user; no roles means user; the configured recovery admin with no roles is a user for recordings and keeps admin capabilities
- an admin role demoted with `reviewer` set stays a reviewer; without it, becomes a user
- own recordings on launchable commands only; everyone's for reviewers and admins, earlier ones included
- losing launch hides one's own recordings; nobody sees a retired command's recordings
- a damaged definition, an invalid variant or an unusable command allowed by its rules gives no visibility
- a split command's earlier recordings stay with the original; a variant's follow its rules
- seeing includes both downloads; Manage all terminals is independent; deletion gives no replay or download

**Migration and report:**
- one test per row of the migration table, admin roles with and without others' recording settings among them
- each case in [Permission rules](PERMISSION-RULES.md#recordings):
  - reviewers who can't run the command lose its recordings
  - owners gain their own where own replay was off
  - reviewers and admins who may run a command gain others' recordings, earlier ones included
  - owners who can't run a command lose their own
  - retired commands lose all viewers
- the split example: a Support member left with only Verify backup (reporting) loses their earlier Verify backup recordings; one who is also a DBA keeps them
- two reviewers with the same roles and opposing direct user rules: only the one allowed gains
- a moved command with recordings under several historical paths: one row per path, each with its own before
- replay and download reported separately; every new download right listed
- the digest:
  - stable between preview and apply
  - two independent previews of a legacy file, then the accepted import, into a pristine database: one digest throughout
  - an import adding a new user to an existing database: stable, with existing users bound to their stored IDs
  - different after any configuration change, including one that keeps the same affected people but changes the rights accepted (replay to download, or own to others')
  - the same when only counts change
- wrong reports the check must reject, against hand-written expected results: a missing loss, a gain reported as a loss, a replay gain reported as a download gain, a dropped "why", a wrong kind

**Upgrade,** on MariaDB and MySQL:
- refuses version 9 with its explanation
- refuses without `--accept`, with a wrong digest, and with a stale one after the configuration changed
- a stale acceptance found by D, then roll-back, a fresh preview and a successful upgrade with the new digest
- a database with no changes needs no acceptance
- interruption after each new DDL statement in L, S and C, the drop of `role_permissions` and of `scopes.own_replay` included, and between stages; each resumes with the accepted report, or rolls back before D, and finishes identical to an uninterrupted run
- validation stops on a mismatch with the old settings intact
- competing upgrades with different accepted digests
- recordings per person and recording through the API identical to the report's "after"
- the 4.8a binary refuses the finished version 10 database (as an extra manual check, Codex starts that JAR against it)

**Exposure:**
- one test per change in the exposure list above, through the import preview and the browser saves
- one recording newly visible to ten reviewers counts once, and all ten are named
- recordings in progress and unreadable ones counted; failed, expired and deleted ones not; disabled and re-enabled users; the configured recovery admin with and without their user row; direct user rules
- 1,000 and 1,001 shown differently
- an unconfirmed or under-confirmed browser save refused, after a recount in the save

**Files:**
- format 3 round-trips, including both flags on admin and non-admin roles
- a format 2 file with neither `access` nor `ownReplay`, with an admin role: translated, with a report, needing acceptance
- an identical re-import is Already current, with no acceptance and no revision
- format 1 and format 2 imports give the same result as the upgrade, need acceptance when the report has rows, and refuse a stale digest, checked under the configuration lock
- mixed keys rejected

**API and pages:**
- list, metadata, replay, both downloads and the terminal responses with a recording ID agree for each person and recording; full pages, correct cursors, no hidden records in counts
- direct lookups by ID indistinguishable from nonexistent ones; allowed and refused reads audited
- concurrent imports and recording reads never combine permissions from different snapshots
- the Roles page shows and edits both flags and the resulting kind, with the exposure confirmation; the People page shows the kind and what gives it

**Writers and privileges:** README's grants updated: no `role_permissions`, and `UPDATE` on `roles` covers both flags. The [writer rules](ACCESS-ROADMAP.md#configuration-writers) hold for a kind change.

**Performance (Codex):** the planned benchmark with 1,000 tools, 50 roles and one million recordings: the recording page, including a user with sparse access, and the migration report's generation time for the upgrade and for an import preview.

**Integration runs (Codex):** the complete GatewayIT and UpgradeIT suites on MariaDB and MySQL, the upgrade with acceptance, interruption and roll-back, restricted accounts, and a Galera run before sign-off.

## Constraints

- No live database is upgraded during development or tests, the gateway on 8443 included.
- PERMISSION-RULES.md stays untouched.
- Claude starts no containers, and nothing is committed before review.

## Out of scope

- **4.8c:** People-page explanations, Bob's cases rewritten for the model, and Access and administration, Admin UI and Design describing it.
- **4.9:** the rules editor.

## Order of work

1. `Launchability`, `RecordingAccess` and kinds, with the resolver tests.
2. The recording and terminal endpoints and queries switched over; the recording part of `Access` retired.
3. `Exposure` rewritten; the browser saves' recount and confirmation; the Roles page's flags.
4. The recording migration, the report and its digest.
5. Format 3, and format 1 and format 2 translation with acceptance.
6. Version 10 and the upgrade: refusing 9, acceptance, validation and clean-up.
7. Pages, README, GatewayIT and UpgradeIT cases.
