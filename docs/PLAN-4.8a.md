# 4.8a plan: resolver, persistence, launch migration and equivalence check

**Status:** plan revision 3, approved for implementation on 2026-12-27, with the four requirements under [Implementation requirements](#implementation-requirements). Accepted on 2026-12-29 after code review and independent testing. It merges the earlier revisions and the reviews into one current plan. Where they differ, this file supersedes them.

**Superseded in part by the [4.8 simplification](PLAN-4.8-simplification.md)** (approved 2026-12-29, done). Kept as the record of what 4.8a decided and built. What it says about migration no longer holds: format 2 and its backward compatibility with format 1, schema versions 9 and 10, the launch migration and its equivalence check, the upgrade with its procedure, stages and fences, and the variants' `variant_role`/`generatedFor`. There's now one file format, `format: 3`, one schema, version 11, and no upgrade. The decisions, the resolver, variants as tools of their own, and the writer protections still hold.

**Progress:** complete. Steps 1–6 reviewed, approved and committed (0c0c358). Step 7, the integration cases and operational docs, approved on 2026-12-29 after GatewayIT, UpgradeIT and UpgradeTest passed on MariaDB 11.4.5 and MySQL 8.4.13, with the Galera cases verified earlier.

Part of [4.8, Permission model](ACCESS-ROADMAP.md#48--permission-model). 4.8b covers recording visibility, role-kind migration, exposure counting and the migration report. 4.8c covers People explanations, Bob's acceptance cases and the remaining docs. [Permission rules](PERMISSION-RULES.md) stays untouched, and so does its proposal status.

## Decisions

### Owner decisions for 4.8

1. **Direct user rules** store `users.id` internally and use the certificate identity in YAML. Import rejects identities it can't resolve. Changing a certificate identity is a separate, future decision.
2. **Deleted roles:** their rules are deleted permanently. Empty `replace` sections are preserved. The removal preview shows gains as well as losses, because removing a Deny can widen access.
3. **Admin:** the same recording visibility as reviewer, plus configuration and recording deletion. Manage all terminals stays independent. The configured recovery admin keeps its admin capabilities, but doesn't get reviewer visibility from that setting alone. This is implemented in 4.8b.
4. **Role kinds** are derived automatically. The migration's widening report must be explicitly accepted before it is applied. This is implemented in 4.8b.

### Approved architecture

| Decision | Verdict |
|---|---|
| Explicit offline `upgrade` command with `--preview` | Approved |
| Variants derived from their base, not copied | Approved |
| Launch import and export move into 4.8a | Approved |
| Format 1 files accepted, through the migration | Approved |
| Recording settings copied to variants until 4.8b | Approved |
| -9 marker, `schema_upgrade` table, column renames | Approved, with the recovery corrections below |
| Flags on `scopes` and two rule tables with foreign keys | Approved |
| Immutable `generatedFor` metadata | Approved |
| Variants retire with their base | Approved |
| `upgrade --roll-back` before the data stage commits | Approved |

## Findings that shape the plan

- **The database has never been upgraded in place.** It's at schema version 8, the gateway refuses any other version, and DESIGN.md says "a new version needs an empty database". The gateway on 8443 has real data.
- **Today's limit check is one function.** `CommandResolver.fits` holds it, including the rule that a limited parameter can't be left out. The form already narrows parameters for limited roles, in `Controllers.parameter`. Variants reuse both.
- **Launch and recordings are independent today,** so 4.8a can change launch alone and leave every recording right as it is.
- **Gateway startup order.** A version 8 gateway checks the schema version when its `Database` bean is created. It takes the claim later, in an `ApplicationRunner`, after the context and web server have started. While it waits on a claim, any renewal makes it give up, but once the claim is released it takes it without checking again.

## File format, version 2

```yaml
format: 2
roles:
  support:
    access:                       # recording settings only, until 4.8b
      - { zone: general, ownRecordings: download }
users:
  - { certIdentity: bob@example.com, displayName: Bob, roles: [support] }
zones:
  general:
    name: General
    launch:
      all: allow
      users: { rules: { bob@example.com: deny } }
tools:
  - id: verify-backup
    zone: general
    system: b5
    launch:
      all: deny
      roles: { mode: replace, rules: { dbas: allow } }
      users: { mode: replace }    # empty replacement
  - id: verify-backup-support
    variantOf: verify-backup
    generatedFor: support
    name: Verify backup (support)
    zone: general
    system: b5
    limits: { database: [reporting] }
    launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
```

- **`launch` blocks** sit on zones, systems and tools, as in Permission rules.
  - `all` is `allow` or `deny`.
  - `roles` and `users` each take an optional `mode` (`merge` by default, or `replace`) and `rules`.
- **User rules** name a certificate identity, which must be among the file's users.
- **Merge mode isn't stored.** An explicit merge with no rules means the same as leaving the section out, so export omits it. Empty replacements are stored and exported.
- **Limits syntax** is today's: a list of values, `database: [reporting]`, or a range, `count: { min: 1, max: 5 }`.
- **A variant entry** holds `id`, `variantOf`, an optional `generatedFor`, and `name`, `description`, `zone`, `system`, `retired`, `limits` and `launch`. Other definition keys are rejected. A variant can't have a variant.
- **`explicitLaunch` is removed,** and so is Podman's forced version of it. Their protection becomes ordinary rules, so no backend is handled specially. Stored definitions that still contain the key keep loading, and comparing definitions ignores it.

### Backward compatibility

- **Format 1.** A file without `format: 2` is format 1, today's format. Import translates it with the same migration code the upgrade uses: same equivalence check, same report, and the preview lists every variant it would create or reuse. One exception to the check: a tool the file doesn't name is retired and keeps its stored rules unchanged (the migration writes none for it, also not the deny-all block of a tool that needs its own grants; the file can't have settings for a tool it leaves out), and with no version 8 settings left to compare them against, the check skips it (they were checked when written; a file that brings it back names it and is checked then). The import summary names the launch rules kept for what it retires and those dropped for what comes back, as it does for recording settings. Old and new keys mixed in one file are rejected.
- **Export** always writes format 2. Older JARs reject format 2 files, because unknown keys already fail.
- **Pre-upgrade exports** can always be imported into the new version, subject to the revision rules under [Writer protections](#writer-protections).
- **After 4.8b,** the recording entries of a 4.8a-era file get the same treatment: translated, with a report.

## Persistence model, schema version 9

- **On `scopes`:**
  - `launch_all`: NULL, `ALLOW` or `DENY`
  - `roles_replace`: boolean
  - `users_replace`: boolean

  An empty replacement is a replace flag with no rules.
- **`launch_role_rules (scope_id, role_id, decision)`:** primary key `(scope_id, role_id)`, foreign keys to `scopes` and `roles`. A role removal deletes its rows explicitly and keeps the replace flags.
- **`launch_user_rules (scope_id, user_id, decision)`:** primary key `(scope_id, user_id)`, foreign keys to `scopes` and `users`. Users are never deleted.
- **`tools.variant_of`:** foreign key to `tools.id`.
- **`tools.variant_role`:** the role a generated variant was made for. It has no foreign key: it's historical metadata, doesn't block a role removal and never brings rules back. There's a unique index on `(variant_of, variant_role)`.
- **Variant limits** live in the derived definition in `tool_versions`.
- **`role_permissions`** loses `launch` and `limits` and keeps the recording columns until 4.8b.
- **`gateway_claims`** is renamed to `gateway_leases`. See [the upgrade](#keeping-older-binaries-out).
- **`configuration_revisions.source`** gains `UPGRADE`.
- **`schema_upgrade`** records the target version, the stage, the revision the data stage created, and timestamps.
- **History** records rule changes per zone, system or tool.

## Resolver

`Access`'s launch part is replaced by a `LaunchRules` resolver, with the two steps of Permission rules:

1. **Resolve the effective rules for each scope.** Each tier is resolved independently, and for the same target the nearer entry wins.
2. **Evaluate the person.** Their user rule decides first. Otherwise their roles: any Allow wins, then any Deny. Otherwise All. Otherwise deny.

Each decision comes with its explanation: the deciding rule, its tier and scope, and every matching Allow.

Callers kept truthful in 4.8a:
- **Tool listing and launch:** `ToolStore` and `CommandResolver`.
- **The import report** of who may launch what: `ImportPlan`.
- **The People API,** `EffectiveAccess`: it reports the deciding rule. Its full presentation comes in 4.8c.
- **The Roles page:** it shows each role's rules and recording settings. The partial-loss logic for limits is removed.
- **Launch gains and losses** in saves; see [Membership changes](#gains-and-losses-from-membership-changes).

## Variants

### Parameters keep their type and omission rules

A variant's derived definition is the base definition plus a **`limit`** on each restricted parameter. The limit is today's `Limit` value, unchanged. Nothing else in the definition changes: type, default, suggestions, validation, arguments, environment, container, recording and showCommand all stay as the base has them.

- **Validation.** `CommandResolver` applies `limit.allows` and refuses omission for any parameter with a limit. That's the same rule `fits` applies to role limits today.
  - A boolean flag stays boolean, with a limit of `[true]` or `[false]`.
  - Integers and decimals keep their type and range checks.
- **Defaults** stay in the definition. A default outside the limit is refused when used, as it is today.
- **The form.** For a variant's parameters, the API builds `ToolParameter` through `Controllers.parameter`, with the variant's limits as the only permission. The browser sees exactly what a limited role sees today. That includes showing a string with a values limit as a choice list, which is presentation only: the stored type stays string.

### Identity

- **Where new IDs are allocated:** only in the upgrade and in format 1 translation. A format 2 file names its variants' IDs itself.
- **One variant per (base, role).**
  - **Reuse first:** an existing tool with that `variant_of` and `variant_role`, active or retired, keeps its ID.
  - **Otherwise a new ID:** `<base>-<role>`. When that exceeds 64 characters, both parts are cut and a 6-character hash of the full pair is added, so a 64-character role still gives a valid ID.
  - **Collisions:** `-2`, `-3` and so on are tried, skipping every ID in `tools` and `tool_versions`, active or retired, and in the file.
  - **Order:** pairs are processed sorted by (base, role), so the result is deterministic. Tool IDs are never deleted, so an ID once given is never given to another variant.
- **Names:** "Name (role)", cut to 255 characters.
- **A limited grant disappears** (format 1 re-import): the variant is retired and keeps its history and rules.
- **The grant returns:** the same variant is brought back, with a new version only if its limits changed.
- **The base is retired or left out:** its variants retire with it. A variant can't be active while its base isn't. A format 2 file whose `variantOf` names a tool it doesn't define is rejected.
- **The base changes incompatibly**, so a limit names a removed parameter, no longer suits its type, or the parameter became sensitive:
  - **Format 2:** the import is rejected and names the variant.
  - **Format 1:** such limits allow nothing today. The translation makes that a role Deny with no variant, retires any existing variant, and reports it.
- **Changes refused:** changing `variantOf` or `generatedFor`, and turning a variant into an ordinary tool or back.
- **A deleted role:** its rules go. Its variants stay, with empty replacements, so nobody launches them through that role. Adding the role again brings nothing back.

### Base changes can widen a variant

Keeping the limit object doesn't keep the restriction. For example, a limit with only a minimum widens when the base raises its maximum from 10 to 100.

On import, each variant's effective constraint per parameter, the base's checks combined with the limit, is compared before and after. That covers type, min and max, enum values, pattern and maximum length. Widening is reported in the preview and the result. Where it can't be decided, as with a changed pattern, it's reported as "may widen". A parameter the base adds is unrestricted on the variant, exactly as with today's limits, and is reported too.

## Migration

One pure function from the version 8 model to the new one, used by the upgrade and by format 1 import.

| Today | Becomes |
|---|---|
| Role ALLOW at a zone, system or tool | Role Allow at that scope |
| Role NONE | Role Deny at that scope |
| Explicit launch, including Podman | `all: deny`; Roles replaced by the tool's own entries; Users an empty replacement |
| Tool-level ALLOW with limits | A Deny for that role on the tool, plus one variant per (tool, role), restricted to those limits, allowing only that role through replacements |
| Limits that allow nothing today | A role Deny on the tool, reported |

Each role's recording settings on the base are copied to the variant. Otherwise recording visibility would change in between 4.8a and 4.8b, and 4.8b replaces those settings anyway.

### Equivalence check

For every user, enabled or not, plus a person with no roles, against every tool, retired ones counted as if active:

1. **Decisions.** Today's set of allowing limits equals the new set. The new set is unrestricted if the base is allowed, plus each allowed variant's limits.
2. **Definitions.** Each variant's execution definition equals the base's: backend, host, account, executable, args, env, container, recording, showCommand and every parameter field. Only ID, name, description and the `limit` fields may differ. The `limit` fields must equal the source grant's limits.
3. **Inheritance.** A variant's own rules let in exactly its role, with no inherited grants.

Any difference stops the upgrade in preflight, or in the data stage before anything irreversible. The report lists each difference.

## The upgrade

### Procedure

README documents this, and `upgrade --preview` prints it:

1. Stop every gateway and turn off automatic restarts, for example `systemctl disable --now`.
2. Stop any scheduled imports.
3. Take an export and a database backup.
4. Install the new JAR.
5. Run `upgrade --preview`, then `upgrade`, with an account that can create, alter and drop tables.
6. Start the new gateway and turn restarts back on.

The database barrier below is the backstop for anything the procedure misses.

### Keeping older binaries out

- **Gateways.** The claim table is renamed from `gateway_claims` to `gateway_leases`. A version 8 gateway's claim queries name the old table, so they fail. `claim.take()` throws, and the process exits before `manager.start()`, however long it took to get there.
  - Preflight refuses while `gateway_claims` holds a live claim.
  - The lockout stage renames the table, which is one atomic statement. It then writes the upgrade's own lease and renews it throughout.
  - If a live claim slipped into the old table between the check and the rename, the upgrade renames it back, resets the marker and refuses. A running gateway tolerates failed renewals for 60 seconds, so that brief gap doesn't hurt it.
- **New gateways** check `schema_version` again after taking the lease, and refuse anything but 9. They refuse -9 and name `upgrade` as the way to finish. Future upgrades can rely on that recheck.
- **Imports and exports.** Version 8 binaries require version 8, so they refuse -9. For one that passed its check just before -9 was written, renaming `role_permissions.launch` and `limits` to `_v8` makes its launch reads and writes fail with an SQL error, and it rolls back. A write that lands before the rename is captured by the data stage, which reads after it. New imports also check the version again after locking the configuration.
- **Competing upgrades** are excluded by the lease and by conditional stage changes under the configuration lock.

### Stages

| Stage | What it does | If interrupted |
|---|---|---|
| **P. Preflight** (writes nothing) | Version is 8, or -9 to resume. No live claim. Computes the migration and equivalence on a snapshot read in share mode, notes its revision, prints the report. `--preview` stops here. Any difference stops with no writes. | Nothing written. |
| **B. Set-up** | `CREATE TABLE IF NOT EXISTS schema_upgrade`. Version 8 binaries ignore the extra table. | The table exists and is empty, the version is still 8, everything works as before. A rerun continues, and `--roll-back` drops the table. |
| **M. Mark** (one transaction) | Locks the configuration row and the old claim row. Checks again: version 8, no live claim. Inserts the `schema_upgrade` row with the preflight revision, sets the version to -9. | Atomic: either 8 with no row, or -9 with the row. |
| **L. Lockout** (one DDL step at a time) | Renames the claim table and writes the lease. Renames `role_permissions.launch` and `limits` to `_v8`. | Each step is checked before it runs; see below. |
| **S. Schema** (one DDL step at a time) | Adds the `scopes` columns, the two rule tables with their foreign keys, and `tools.variant_of` and `variant_role` with their unique index. | Each step is checked before it runs. |
| **D. Data** (one transaction) | See the steps below. | Atomic. |
| **V. Validate** | Reads the new rules back and runs the equivalence check against the `_v8` columns, which are still there. On success it records `schema_upgrade.stage = VALIDATED` before any column is dropped. | Rerun, until VALIDATED is recorded. On failure the database stays at -9, refused by everything, with the old columns intact; the way back is the backup. |
| **C. Clean up** (one DDL step at a time) | Drops `launch_v8` and `limits_v8`, only once VALIDATED is recorded. | Resumes cleanup without rerunning validation against columns already dropped. Each step is checked before it runs. |
| **F. Finish** (one transaction) | Version -9 to 9, the `schema_upgrade` row marked finished, the lease given back. | Atomic. |

**Stage D in detail:**
1. Lock the configuration row.
2. If `schema_upgrade.revision` is already set, skip the stage.
3. Otherwise read the version 8 snapshot from the `_v8` columns. It is final: older imports have been locked out since stage L.
4. Compute the migration from scratch, never from preflight's result. If the revision differs from preflight's, say so and print the new report.
5. Run the equivalence check again. On any difference, roll back the transaction. The database stays at -9, nothing irreversible has happened, and `--roll-back` is offered.
6. Write the rules, replace flags, variants, and copied recording settings. Write the new revision (keeping `admin_edited`), its history, the audit entry, and `schema_upgrade.stage = DATA` with the revision, all in that one transaction.

Existing history rows are never touched.

**Checking each DDL step.** Before each step, `information_schema` (COLUMNS, STATISTICS, REFERENTIAL_CONSTRAINTS) is compared with both the expected before-state and after-state: name, type, character set and collation, nullability, indexes and foreign keys.
- **Matches the before-state:** run the step.
- **Matches the after-state:** skip it.
- **Matches neither:** stop and name the difference. It never guesses.

MySQL 8 runs each DDL statement atomically, and so does MariaDB from 10.6.1. So a crash leaves a step either before or after. The in-place upgrade therefore requires MySQL 8 or MariaDB 10.6.1 or later, and refuses older servers in preflight. Older MariaDB versions are supported only if recovery on them is shown independently. Which server versions the gateway itself supports at runtime is a separate decision.

**Roll-back.** Allowed while `schema_upgrade.revision` is empty. It undoes stages S, L, M and B in reverse order, each step checked the same way. It can itself be interrupted and resumed, and ends with a plain version 8 database. Without the data stage there's no downgrade: restore the backup, or import the pre-upgrade export into a fresh version 9 database.

**Upgrade against roll-back.** Each run, upgrade or roll-back, decides only once it owns the tables:
1. It renames `gateway_claims` to `gateway_leases` if that's still to do. No version 8 gateway starts and no upgrade marks the tables while it's renamed.
2. It takes the lease.
3. It reads the version and `schema_upgrade` again under lock.

What it found before it had the lease never counts. The upgrade's and roll-back's lease rows have a host beginning `[upgrade] `, which no gateway hostname or address can begin with. After its renaming, a run that finds a live claim without it takes it for a gateway that started during the rename and puts the table back. A claims table that's missing, where a run expected it, is a refusal only when the tables show that a roll-back finished: version 8, with `gateway_claims` back. Any other error stays an error. Roll-back unmarks and gives back the lease in one transaction, drops `schema_upgrade`, and renames the claims table back last.

**A lease left behind.** If an upgrade takes the lease that a finishing roll-back has just given back, the roll-back's last renaming moves that lease row into `gateway_claims`. The upgrade then finds version 8 and stops, and the lease is no longer renewed. The database is a valid version 8 one. A version 8 gateway started in the meantime waits for that row to expire, as for a gateway that stopped: up to 90 seconds with the default timings.

### Galera

The upgrade runs against one member. DDL is replicated to the whole cluster, and stages M, D and F are ordinary transactions under certification. README claims cluster-wide upgrade support only after a Galera run passes: the upgrade, interruption, and the existing concurrent-writer tests. Until then it says the upgrade is verified on standalone MariaDB and MySQL.

## Writer protections

The [writer-rule checks](ACCESS-ROADMAP.md#configuration-writers) move into 4.8a, for both formats:
- **Two unversioned imports, a preview, then an Admin save:** the browser edit has to survive.
- **Repeat** after a versioned import, a restart and a read-only switch.
- **The stale browser save** gets 409.

Revision rules:
- **Pre-upgrade export, upgraded installation.** The upgrade creates a revision, so the export no longer matches and is refused, unless nothing would change.
- **Pristine database.** The export applies, because the revision there is 0.
- **Unversioned files** follow today's rule for both formats: refused once anything has been saved in the browser.

Repeated imports:
- **Same configuration again.** A format 1 file for the configuration an upgrade produced reports **Already current**, with no new revision or tool versions. Variants are reused and the rules come out identical.
- **Format 2 re-import.** A re-import of a format 2 export is current as well.

## Gains and losses from membership changes

A People save that changes someone's roles shows launch gains as well as losses, comparing that person's decision for every tool before and after. Both directions can happen:
- **Losing a role** can drop a role Deny, so the person falls through to an All Allow and gains.
- **Gaining a role** with a Deny can keep them out of an All Allow, so they lose.

A role removal shows the same for each member. Recording exposure stays in 4.8b.

## Tests

**Resolver:**
- every example and common configuration in Permission rules, as written, and the compact view
- tiers with Allow winning among roles
- `merge` and `replace`, including empty replacements and copying entries to remove one
- a final user Deny on the command; default deny
- a user rule from the zone outranking a role rule on the command

**Variants, differential.** Old path (base tool plus that role's limits) against new path (the variant, unrestricted), through typed API inputs. Accepted or refused must match, and so must the built argv, environment and preview, for:
- boolean flags
- integer and decimal values and ranges
- strings with pattern and length checks
- an optional parameter left out explicitly and implicitly
- defaults inside and outside the limit
- limits on several parameters
- the `ToolParameter` the form receives

**Migration:**
- one test per table row
- Support with a zone Allow and a reporting-only grant, including a DBA member
- explicit launch and Podman; limits that allow nothing
- long IDs and collisions; grants that disappear and return
- bases that are retired, left out, or changed incompatibly
- a randomized comparison over generated configurations
- **wrong migrations the check must reject,** checked against hand-written expected results rather than the resolver or migration under test: a missing Deny on the base, a wrong limit, a dropped omission rule, an extra role reaching a variant, an explicit launch without replacements

**Base changes:** widening an enum or range, a minimum-only limit when the maximum grows, a parameter made optional, a limited parameter removed, a parameter added.

**Files:**
- format 2 round-trips, including empty replacements and variants
- format 1 import gives the same result as the upgrade
- unresolved identities, mixed formats, and changed `variantOf` or `generatedFor` are rejected

**Upgrade, on MariaDB and MySQL:**
- a populated version 8 database: several tool versions, recordings including ones launched before a tool moved, retired scopes, disabled users, Admin history and `admin_edited` set
- launch decisions through the API, recording access per user and recording, `admin_edited` and the history all identical afterwards
- a failure hook after every DDL statement in L, S and C, during roll-back, between stages, and after D commits; each resumes or rolls back and finishes identical to an uninterrupted run
- one `UPGRADE` revision when the migration changes the configuration, none when it changes nothing (a pristine database at revision 0, or a populated one without launch settings), keeping the revision and `admin_edited` as they were; exactly one `UPGRADE` audit entry either way
- competing upgrades; preflight seeing a different revision than stage D
- version 8 claim SQL, kept as test constants, succeeding against an ordinary version 8 schema and failing once the rename has happened, during the upgrade and after it
- the delayed startup: a version check against 8, then the upgrade completes, then a claim attempt that must fail
- a new-binary `GatewayClaim` that took its lease while the version changed refusing
- a version 8 import using the old column names after the rename
- as an extra manual check, Codex starts the JAR from before 4.8a against an upgraded database

**Writers and privileges:**
- the writer-rule checks above
- the documented restricted accounts: the gateway needs `DELETE` on `launch_role_rules` for role removal; export and preview need `SELECT` on the new tables; the upgrade needs a DDL-capable account
- the gateway account on `gateway_leases`, on a fresh installation and on an upgraded one: MySQL doesn't carry table privileges over a rename, so README tells admins to grant them on the new name, and the upgrade's preflight warns which grants need changing
- role removal deleting rules and keeping empty replacements
- gains and losses in People and role removal previews, through the API and the page

**Pages:** People and Roles show rules instead of launch settings and limits.

**Integration runs (Codex):**
- the complete GatewayIT suite on MariaDB and MySQL
- upgrade, interruption, recovery and roll-back
- restricted accounts
- before final sign-off, a Galera run including the concurrent-writer tests

## Implementation requirements

From the approval of revision 3:

1. **MariaDB compatibility.** The in-place upgrade relies on atomic DDL, which MariaDB has from 10.6.1. It requires MariaDB 10.6.1 or later, or MySQL 8, unless recovery on earlier MariaDB versions is shown independently. The runtime compatibility decision stays separate.
2. **Recovery once cleanup begins.** Successful validation is recorded before either `_v8` column is dropped. A restart during cleanup resumes cleanup without running equivalence again against columns already gone.
3. **Privileges on the renamed table.** MySQL doesn't carry table-specific privileges over a rename. The move of the gateway account's privileges to `gateway_leases` is documented and tested. The restricted-account test covers an upgraded installation as well as a fresh one.
4. **The claim regression test.** Version 8 claim SQL succeeds against an ordinary version 8 schema and fails after the rename. That establishes the compatibility boundary.

## Constraints

- No live database is upgraded during development or tests, the gateway on 8443 included.
- PERMISSION-RULES.md stays untouched.
- Claude starts no containers, and nothing is committed before review.

## Out of scope

- **4.8b:** recordings following launch, role kinds, accepting the widening report, exposure counting.
- **4.8c:** People-page explanations, Bob's cases, docs for the new model.
- **4.9:** a rules editor. Until then, rules change only through import.

## Order of work

1. The resolver and its tests.
2. Variants in the tool model, plus the differential tests.
3. The migration and the equivalence check.
4. Format 2 and format 1 translation in import and export.
5. The schema and the upgrade command.
6. The People and Roles callers.
7. GatewayIT cases and docs.
