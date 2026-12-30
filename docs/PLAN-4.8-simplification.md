# 4.8 simplification plan

**Status:** approved on 2026-12-29 with five changes, made here. Steps 1–3 are done and approved; step 4, the documents, is in review. It replaces step 5 onwards of [the 4.8b plan](PLAN-4.8b.md).

**Goal:** one configuration format, one database schema, and no legacy migration machinery. There are no production deployments and no compatibility to keep.

## Recommendations

### Configuration format: keep a required `format: 3`

- **Every file must have `format: 3` as a top-level field,** anywhere among the keys: no order is imposed. Export keeps writing it first. A missing field or any other number is refused: "format is missing: it must be 3. Only files of format 3 can be imported, and an export of an earlier build can't be imported as it is. See README". With another number, "format is 2: …".
- **Why keep the line at all:**
  - It turns an old file into one clear error, instead of a scatter of unknown-key errors.
  - It costs one line.
  - It leaves room for a later format change without guessing.
- **Why 3 and not 1:**
  - Format 1 meant "no `format` line", and format 2 files exist in dev environments and in git history.
  - Reusing a number would make an old file look current.
  - Numbers are never reused.
- **Obsolete syntax is refused, each key with a hint that names its replacement:**
  - a role's `access`, with its `launch`, `limits`, `ownRecordings` and `othersRecordings`
  - a zone's `ownReplay`
  - a tool's `explicitLaunch`
  - Example: "role support: access is gone. Launch rules are on zones, systems and tools; reviewer says whether the role sees others' recordings".
  - A tool's `generatedFor` is refused the same way.
- **Export and import use exactly the same format.**

### Schema: version 11, with no upgrade path

- **Version 11 is the only schema.** Removing the variants' `variant_role` changes the tables, so the number changes too, which tells them from every existing development database. Binaries of versions 8, 9 and 10 refuse it, as they check for exactly their own.
- **Every other version gets one message:** "The database NAME has version N of the tables, but this build needs version 11, and can't change them. Use a new, empty database and import a configuration file of format 3. See README". The -10 marker and the special messages for 8 and 9 go.
- **Kept unchanged:** gateway leases, the version check at start-up, the empty-database check before creating tables, and `create-schema`.

## What will be removed

### Production code

| What | Lines now | Notes |
|---|---:|---|
| `db/Upgrade.java` | 1,002 | All stages, checkpoints, roll-back and validation |
| `UpgradeCommand.java`, and the `upgrade` command in `TerminaliaApplication` | 52 | |
| `db/SchemaFacts.java` | 264 | Used only by the upgrade |
| `db/LaunchMigration.java` | 484 | Format 1 launch settings into rules and variants |
| `db/RecordingMigration.java` | 660 | Step 4: report, digest, validation |
| `tool/Access.java` | 344 | Version 8's launch and recording model |
| `tool/ImportFile.java`: formats 1 and 2 | ≈ 400 of 1,273 | `Permission`, `RawAccess`, `explicitLaunch`, `ownReplay`, `RULES_FORMAT`, format branches, deriving reviewers |
| `db/Snapshot.java`: version 8 state | ≈ 250 of 830 | `Permission`, `permissions`, `withAccess`, `access()`, `Layout`, the version 8 reads, `withoutRecordingSettings`, `keptBy`, `Scope.ownReplay` |
| `db/ImportPlan.java`: format 1 migration and permission counts | ≈ 120 of 815 | |
| `db/Export.java`: `canonical` and the stored-row encoding | ≈ 150 of 782 | Used only by the digest |
| `db/SnapshotWrite.java`: `Permissions` mode | ≈ 40 | |
| `db/ToolStore.java`: `level`, `launch` | ≈ 40 | The limits parser stays, as variants use it |
| `db/TerminalStore.java`: `historical`, `Counted` | ≈ 50 | Used only by the report |
| `db/GatewayClaim.java`: the upgrade's lease (`UPGRADE` prefix, `checksVersion`) | ≈ 40 | The ordinary lease stays |
| `db/Database.java`: `UPGRADING`, `UPGRADED_FROM`, version 9 text | ≈ 20 | |
| `Configuration.Source.UPGRADE`, `Audit.Type.UPGRADE` | small | A fresh database never has them |
| `RecordingAccess.reviewers` | ≈ 15 | Only format 1 and 2 used it |
| A variant's role: `generatedFor` in `ImportFile`, `Snapshot.Variant.role`, `Export`, `SnapshotWrite`, `ImportPlan` | ≈ 60 | Only the migration used it, to find its variant again. `variant_of`, the variants' limits and their rules stay |
| `Tool.explicitLaunch` and its Podman helper | ≈ 15 | Explicit launch is ordinary rules now |
| `Snapshot.isSame`'s exceptions for definitions of format 1 | ≈ 20 | |
| `ToolStore.limits` | ≈ 20 | Its callers are the version 8 permissions. The variants' limits are validated and enforced elsewhere, which stays |
| `build.gradle`: the exclusion of `UpgradeIT` | 7 | |
| **Total** | **≈ 3,900 of 18,157 (≈ 21%)** | |

### Database objects

- **`tools.variant_role` and `uk_variant (variant_of, variant_role)`** go, with schema version 11.
- The fresh schema has no `role_permissions`, `scopes.own_replay` or `schema_upgrade` already. The comments about the upgrade and `gateway_claims` go.

### Tests

| What | Lines | Notes |
|---|---:|---|
| `UpgradeIT`, `UpgradeTest`, `V8Database` | 1,808 | |
| `LaunchMigrationTest` | 448 | |
| `RecordingMigrationTest` | 807 | Moved first: the visibility scenarios it has that the runtime tests don't (see below) |
| `AccessTest` | 371 | Version 8's model |
| `LaunchFormatTest` | 429 | Format 1 against 2. Its parsing cases for launch rules and variants move to `ImportFileTest` |
| Format-specific cases in `ImportFileTest`, `ImportPlanTest`, `ExportTest`, `ConfigurationTest`, `EffectiveAccessTest`, `RoleEditTest`, `VariantsTest`, `ToolsTest` and `ArgumentsTest` | ≈ 500 | Converted where they test behaviour, deleted where they test translation |
| `GatewayIT`: `anUpgradedDatabaseOffersEveryoneWhatTheyCouldLaunch`, the format 1 and 2 translation cases, and the PERMISSION-RULES regression case about per-scope recording exceptions | ≈ 400 | The rest is converted. `keepsTheRulesOfWhatIsListedAsRetired` stays, as do the writer concurrency, Galera and restricted-account cases |
| Benchmarks | | Only those of the migration go. The million-recording runtime benchmark stays planned |
| **Total** | **≈ 4,700 of 16,620 (≈ 28%)** | Converting the remaining fixtures to format 3 is roughly neutral in size |

## What will remain

**The runtime is unchanged:**
- launch rules with tiers, `merge` and `replace`, inheritance and direct user rules
- variants
- recordings following launch, with the user, reviewer and admin kinds
- People and Roles administration, with their previews
- exposure counting, affected identities and confirmations
- import previews, revisions, stale-write protection and the writer rules
- read-only mode and the restricted accounts

**Configuration and storage:**
- `ImportFile` reads format 3 only. Export writes it.
- History of tool versions, recordings' historical paths, configuration history and audit are kept.

**Commands:** `import FILE [--preview]` and `export FILE`, as today. No acceptance, digest or report options are added. They were never wired in.

### Visibility coverage moved from `RecordingMigrationTest` before it goes

Each as a runtime case in `LaunchabilityTest` or `RecordingAccessTest`, unless one already covers it:
- A split command's earlier recordings stay with the original. A Support member left with only the variant no longer sees them; one who is also a DBA does.
- Two reviewers with the same roles and opposing direct user rules: only the one allowed sees others' recordings.
- A retired command: nobody sees its recordings. An unusable or damaged one: likewise.
- A command moved to another system: visibility follows its current place.
- An admin sees everyone's recordings only on commands they may launch.

## Dependencies and possible regressions

- **`Snapshot`'s constructor loses `permissions`.**
  - `PersonEdit`, `RoleEdit`, `RoleRemoval`, `ImportPlan`, `Export`, `SnapshotWrite` and the tests change mechanically.
  - Snapshot's 6-argument constructor goes too.
- **Limits.** `ToolStore.limits` is still needed for variants. Only the version 8 `launch` and `level` readers go.
- **`Export`'s round-trip check** (`replacedBy(file).withoutRecordingSettings()`) becomes `replacedBy(file)`. The check itself stays.
- **History.** Configuration items for role permissions go. A fresh database never has them.
- **`GatewayIT` fixtures.**
  - The biggest risk of losing coverage silently. Most fixtures are format 1, such as `REVIEWERS` and `peopleYaml`, where a role's `access` gives launch.
  - Each is rewritten as launch rules on zones, systems and tools, plus `reviewer: true` where `othersRecordings` made one.
  - Tests keep their assertions. Where an assertion depended on translation, as the `b-restore` exception does, the test goes and the plan says so.
- **`scripts/dev-setup.sh` and `examples/*.yaml`.** Both are format 1, and `ToolsTest.readsTheExamples` parses the examples, so they're converted in step 2 with the parser, as is every fixture a unit or Firefox test needs.
- **README's grants.** The upgrade account goes. The runtime and import grants are checked against the schema.
- **The gateway lease.** Only the upgrade's own holder is removed. Renewal, takeover and the version check at start-up stay, with their tests.

## Order of work and review checkpoints

Each step ends with an offline build and the full unit suite, Firefox included, and stops for review. Codex runs `GatewayIT` on MariaDB and MySQL where marked.

1. **Remove the upgrade.**
   - `Upgrade`, `UpgradeCommand`, `SchemaFacts`, the version 8 reads in `Snapshot`, the upgrade's lease, `Database`'s upgrade messages and the new refusal, the `UPGRADE` sources, the schema comments, and the exclusion in `build.gradle`.
   - Tests: `UpgradeIT`, `UpgradeTest`, `V8Database`, and the upgraded-database case in `GatewayIT`.
   - *Checkpoint: unit suite; Codex runs GatewayIT.*
2. **One format, schema 11.**
   - `ImportFile` reads format 3 only, with the refusals above.
   - `variant_role` and `generatedFor` go, with version 11. So do `Tool.explicitLaunch`, the definition exceptions and `ToolStore.limits`.
   - The examples, `dev-setup.sh`'s input, and every fixture a unit or Firefox test needs are converted here.
   - Removes `LaunchMigration`, `RecordingMigration`, `Access`, `Snapshot`'s permissions and `ownReplay`, `SnapshotWrite`'s mode, `ImportPlan`'s format 1 branch, `Export.canonical`, `TerminalStore.historical`, `ToolStore`'s version 8 readers and `RecordingAccess.reviewers`.
   - Unit tests are converted or removed, with the visibility cases moved first.
   - *Checkpoint: unit suite.*
3. **Integration fixtures.**
   - `GatewayIT`'s fixtures in format 3, keeping its behavioural cases.
   - *Checkpoint: unit suite; Codex runs GatewayIT on both engines.*
4. **Documents.**
   - README: remove Upgrading and the format 1 and 2 paragraphs, and update the grants.
   - DESIGN, ACCESS-AND-ADMIN and ADMIN-UI for one format and one schema.
   - The roadmap's 4.8 section rewritten, as below.
   - PLAN-4.8a and PLAN-4.8b marked as superseded where they describe migration, with a pointer here.
   - TODO.
   - PERMISSION-RULES.md stays untouched.
   - *Checkpoint: review.*

**Estimate:** steps 1–2 about 4–5 hours, step 3 about 3 hours, step 4 about 1.5 hours.

## What remains of 4.8b and 4.8c

- **4.8b after this:**
  - Its model, resolver use, exposure, recording visibility, role kinds and the Roles page's flags are done (steps 1–3, approved).
  - Its migration, report and acceptance (steps 4–6) are dropped.
  - Left: this simplification, and a check that the Roles page shows both flags and the resulting kind with the exposure confirmation, and that the People page shows the kind and what gives it. I'll verify these in step 4 and list anything missing.
- **4.8c is unchanged in scope, minus migration:**
  - The People page names the deciding rule, its tier and its scope.
  - Bob's acceptance cases are rewritten for the model and pass through the API and the page.
  - Format 3 round-trips, empty replacements included.
  - The writer rules hold for imports.
  - The documents describe the model.

## Roadmap 4.8, rewritten

**Acceptance criteria**, replacing "Launch migration", the report items under "Recordings", and "a decided way to handle files in the old one":

- **Resolver:** as today. Every Permission rules example passes, with the tiers, `merge` and `replace`, user Deny final, and default deny, on all backends.
- **Variants:** a variant runs exactly its base with narrower parameters, follows its own rules, and keeps its own recordings.
- **Recordings:**
  - A person's highest kind decides what they see on commands they may launch now: a user their own, a reviewer or admin everyone's, earlier ones included.
  - Without launch, nobody sees a command's recordings; the same for a retired or unusable command.
  - A split command's earlier recordings stay with the original.
- **Exposure:** as in the 4.8b plan, unchanged.
- **Files:**
  - One format, `format: 3`, for import and export. It round-trips, empty replacements included.
  - Files of earlier formats, and obsolete keys, are refused with a clear message.
  - The writer rules hold for imports.
- **Schema:**
  - One schema, version 11, created on an empty database.
  - Any other version is refused with instructions to create a new database and import a file of format 3.
  - There's no upgrade command.
- **Explanations and documents:** as 4.8c above.

## Development databases (deferred)

Not part of this plan, and not a prerequisite. Nothing here reads, exports or changes a database, and nothing is assumed about the gateway on 8443. If a development configuration turns out to be worth keeping, preserving it is a separate task for separate approval: export it with the build that runs it, convert the file to format 3, and import it into a new database. Only format 3 files can be imported; an old export can't be, as it is.

## Constraints

No containers, live database changes, staging or commits. Offline builds and unit tests only. Codex runs integration tests and benchmarks. PERMISSION-RULES.md is untouched.
