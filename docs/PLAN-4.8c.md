# 4.8c plan: People explanations, Bob's acceptance cases, round trips and documents

**Status:** done on 2026-12-30. Approved with three corrections, made here; every step was reviewed, and 4.8 is marked done in the roadmap.

Part of [4.8, Permission model](ACCESS-ROADMAP.md#48--permission-model), after [4.8a](PLAN-4.8a.md), [4.8b](PLAN-4.8b.md) and the [4.8 simplification](PLAN-4.8-simplification.md). [Permission rules](PERMISSION-RULES.md) stays untouched, and so does its proposal status. The rules editor stays in 4.9: nothing here edits launch rules in the browser.

## Owner decisions

- **Alice:** a reviewer sees everyone's recordings of the commands she may launch. A negative case proves she can't see recordings of a command denied to her. No variant is made up for her.
- **Carol:** the replay-only distinction is gone. Her case proves instead that seeing a recording means both replaying and downloading it.
- **Erin:** she sees her own recordings only while she may launch the command. Losing launch takes away her earlier recordings too.
- **Dana and Sam:** their cases move to 4.10 (zones) and 4.11 (tools).
- **People explains four kinds of denial distinctly:** an explicit Deny, on the tool itself; an inherited Deny, from its system or zone; a Deny of the rule for all; and default deny, when no rule is for them.
- **Covered as well:**
  - a user's own rule overriding their roles' rules, either way;
  - several roles with conflicting decisions;
  - a variant's access explained on its own, apart from its base's;
  - sensitive values masked as before.
- **Both example files** go through a real export and re-import, on MariaDB and MySQL.
- **Existing coverage is identified first**, below, so that nothing is tested twice.

## What exists today

### People, in `EffectiveAccess` and `admin.js`

- For each tool listed, the API gives:
  - `allowed`;
  - `decidedBy`, the tier: USER, ROLE or ALL;
  - `sources`, every rule of that tier that decided, each with its role, decision, scope and whether it's `inherited`;
  - `problems`, why nobody may launch it;
  - `variant`, its base and limits, sensitive ones hidden.
- The page already says which tier decided, that an Allow of one role wins over a Deny of another, and each rule with its scope ("on the tool itself" or "on zone X, inherited").
- **Gap 1: tools denied by the rule for all, or by no rule, aren't listed.** `EffectiveAccess.launches` skips them, as "the same for everyone". People can't explain an All Deny or default deny.
- **Gap 2: the page doesn't name the kind of denial.** It gives the rule's scope, but no summary that tells an explicit Deny from an inherited one, an All Deny or default deny.
- **Gap 3: a variant isn't said to be independent of its base.** The page names the base and limits, but not that access to the base doesn't count.

### Coverage map

What each requirement already has, and what's missing. "IT" means `GatewayIT` (both engines); "Pages" means `PagesTest` (Firefox, simulated gateway).

| Requirement | Existing tests | Missing |
| --- | --- | --- |
| Tier, sources and scope in People | `EffectiveAccessTest.explainsEachLaunchWithTheRulesThatDecide`, `explainsOnlyTheirOwnDenials`; IT `explainsBobsAccess`; Pages `admin: says what each role gives` | All Deny and default deny (gap 1); the kind of denial (gap 2) |
| Own rule over roles' rules | `LaunchRulesTest.aUserDenyOnTheCommandIsFinal`, `aUserRuleFromTheZoneOutranksARoleRuleOnTheCommand`; Pages (a user Deny) | A user Allow over a role Deny, through People; a user Deny over a role Allow, through the API |
| Conflicting roles | `LaunchRulesTest.namesEveryMatchingRule`, `roleDenyAndAllAllow`; IT `explainsBobsAccess` (checkers' Allow over support's Deny); Pages | Each Allow listed when several roles allow, with a Deny of another role, through the API |
| Variant apart from its base | IT `aVariantIsLaunchableThoughItsBaseIsDenied`, `explainsBobsAccess`; `LaunchabilityTest.saysWhyAVariantCantBeUsed` | The reverse: base allowed, variant denied, in People; the page saying the base doesn't count (gap 3) |
| Masking | `EffectiveAccessTest.neverShowsLimitsOfSensitiveParameters`; `AdminControllersTest.neverSendsWhatsHidden`; IT `peopleNeverShowSensitiveValues` | The same for tools listed only once gap 1 is closed: a denied variant with a sensitive limit |
| Damaged variants | IT `aDamagedVariantIsRefusedEverywhere` (People included); `LaunchabilityTest` | Nothing |
| Bob, in A3 and B5 | IT `allowsWhatTheNearestSettingOfARoleSays`, `aBrokenRuleNeverGivesMore`, `rolesDecideAboutEachRecording`, `keepsPermissionsOfWhatIsRetired`, `hidesRecordingsOfWhatIsRetired`, `aFilterNeverDecidesAboutRights` | People explanations for his cases (step 2); confirm each case maps, in step 2's first task |
| Alice, a reviewer | `LaunchabilityTest.anAdminSeesOthersRecordingsOnlyOfWhatTheyMayLaunch`, `opposingDirectRulesDecideForEachReviewer`; IT `rolesDecideAboutEachRecording` (Bob as reviewer) | Through the API, as Alice: everyone's recordings of what she may launch, none of a command denied to her |
| Carol, replay and download | IT `downloadsWhatsSeen`, `ownRecordingsFollowLaunch` (`REPLAY DOWNLOAD`) | Others' recordings as a reviewer, both actions and both download formats; to be confirmed in step 2 |
| Erin, losing launch | IT `ownRecordingsFollowLaunch`; `LaunchabilityTest.nobodySeesRecordingsOfARetiredOrUnusableCommand` | Likely nothing; to be confirmed in step 2 |
| Format 3 round trip | `ExportTest.writesEverythingSoThatTheImportStoresItAsItIs` (empty replacements, variants), `writesWhatsRetired`; IT `exportsWhatAnImportTakesBackUnchanged`, `keepsTheRulesOfWhatIsListedAsRetired` | Users' rules in the round trip; both example files through export and import |
| Writer rules for imports | IT `aSaveInTheBrowserEndsUnversionedImports`, `aSaveInTheBrowserRacesAnUnversionedImport`, `aRoleSaveInTheBrowserEndsUnversionedImports`, `onlyOneOfTwoWritersOfARevisionWins`, `aRetriedWriterIsStillTooLate`, `anImportNeedsTheRevisionItWasMadeFor` | Nothing: these already import format 3 files since step 3 |

### Bob's, Alice's, Carol's and Erin's cases, confirmed in step 2

Each case, with the `GatewayIT` test whose assertions cover it. Bob, with the role support, stands in for Alice and Carol as a reviewer: they differ only in which commands their rules allow.

| Case | Covered by | Added in step 2 |
| --- | --- | --- |
| Bob: Verify backup in A3 only for reporting, the base denied | `allowsWhatTheNearestSettingOfARoleSays`, `aVariantIsLaunchableThoughItsBaseIsDenied` | Nothing |
| Bob: a broken limit or rule never gives more | `aBrokenRuleNeverGivesMore`, `aDamagedVariantIsRefusedEverywhere` | Nothing |
| Bob: ordinary tools in B5, colleagues' recordings but Restore backup's | `allowsWhatTheNearestSettingOfARoleSays`, `rolesDecideAboutEachRecording`, `hidesRecordingsOfWhatIsRetired` | Nothing |
| Bob: Restore backup moved within B stays hidden | `rolesDecideAboutEachRecording` (moved to B6, earlier recordings included) | Nothing |
| Bob: the replacing tool in A stays unavailable after another role allows all of A | `allowsWhatTheNearestSettingOfARoleSays` (operators) | Nothing |
| Bob: zone C invisible | `allowsWhatTheNearestSettingOfARoleSays` (not listed, not launchable) | Nothing |
| Bob, on People: each kind of denial | `explainsBobsAccess`: `EXPLICIT` (Restore backup), `ALL` (the replacing tool) | `INHERITED` for a-other (system A3) and b-direct (zone B), `DEFAULT` for c-tool, no denial on what he may launch, support's losing Deny in `overridden`; Pages `admin: explains Bob's access as the acceptance cases have it` |
| Alice: everyone's recordings of what she may launch, replayed and downloaded | `rolesDecideAboutEachRecording` (`actions` checks the list, the ID, replay and download) | Nothing |
| Alice: none of a denied command, her own included, by list and ID | `rolesDecideAboutEachRecording` (others', 404 by ID), `aFilterNeverDecidesAboutRights` (his own, after losing launch, whatever the filter) | Nothing |
| Alice: no deletion as a reviewer | `actions` asserts DELETE only for an admin; `onlyAdminsDeleteRecordings` | Nothing |
| Carol: seeing another's recording is replaying and downloading it | `rolesDecideAboutEachRecording`, `downloadsWhatsSeen` (his own, the admin's) | The reviewer's download of another's recording: same content as the replay, as a `.cast` |
| Carol: the page that plays by itself | Pages `list: downloads recordings, if permitted`, `replay: a downloaded page plays by itself`: the browser builds it from the same `/download` | Nothing |
| Erin: losing launch hides her earlier recordings, until it's back | `ownRecordingsFollowLaunch` (list and ID, through `actions`) | Nothing |

## Step 1: People explains every kind of decision

**API** (`api/openapi.yaml`, `EffectiveAccess`):

- **List every tool that can be launched now**, not only those allowed or denied by the person's own rule or their roles':
  - tools denied by the rule for all;
  - tools no rule is for.
- Retired tools and tools in a retired place stay out, as now: nobody may launch them, and that has nothing to do with rules.
- **A new field, `denial`**, present only when the rules deny the tool:

  | Value | When |
  | --- | --- |
  | `EXPLICIT` | A Deny of their own or of a role decides, and one of the deciding Denies is on the tool itself. Every deciding Deny keeps its own scope in `sources` |
  | `INHERITED` | A Deny of their own or of a role decides, and every deciding Deny is on its system or zone |
  | `ALL` | The rule for all denies it, from wherever it is; its source says where |
  | `DEFAULT` | No rule is for them, so it's denied |

- `problems` stays separate from `denial`: a damaged tool can be allowed by its rules and still not be launchable, and People says both.

**Page** (`admin.js`), on each person's Access:

- **Launchable tools first**, as now.
- **Then tools denied by their own rules or their roles'**, each with one sentence for its kind:
  - "Denied by a rule on the tool itself";
  - "Denied by a rule inherited from zone X" (or "from system Y");

  then the rules, as now.
- **Then a collapsed group "Not for them (N)"** for All Deny and default deny, each tool with:
  - "Denied by the rule for all, on …", as a rule of their own or of a role could still allow it;
  - or "No rule allows it: denied by default".

  This keeps a long list of tools nobody has rules for out of the way.
- **`sources` keeps its contract:** only the rules that decided. When roles allow, those are every role's Allow and no Deny.
- **A new field, `overridden`,** apart from `sources`: the rules for the person that reach the tool but didn't decide. `LaunchRules.Verdict` keeps them next to its matches.
  - When their own rule decides: their roles' rules and the rule for all.
  - When their roles allow: the roles' Denies that lose, and the rule for all.
  - When their roles deny: the rule for all.
  - Empty otherwise.
- **Own rule over roles:** the sentence says which way it overrides, for example "Their own rule allows it, though support denies it", or the reverse.
- **Conflicting roles:** every role's Allow that decided is named, from `sources`; the Denies they win over are named apart, from `overridden`. The same goes for an All Deny that a role or user Allow overrides.
- **Damaged tools stay listed with their problems.** A tool its rules allow, but that can't be used, is shown with `problems` and without a `denial`: no reason is made up. One its rules deny has both.
- **Variants:** "A variant of Verify, limited to …. Its own rules decide; whether they may launch Verify doesn't count." The same sentence appears whether the base is allowed or denied.
- **Masking:** limits of sensitive parameters stay "limited, not shown", also on tools that are now listed only as denied.

**Tests**:

- **`EffectiveAccessTest`**, new cases:
  - one per kind of denial;
  - a user Allow over a role Deny, and a user Deny over a role Allow, with `overridden`;
  - two roles allowing and one denying;
  - a variant allowed with its base denied, and the reverse;
  - a denied variant with a sensitive limit, masked.
  - The existing `explainsOnlyTheirOwnDenials` is changed: it asserts today that All Deny and default deny aren't listed.
- **`AdminControllersTest.neverSendsWhatsHidden`:** extended to a tool denied by default with a sensitive limit.
- **`PagesTest`:** one case per sentence above, the collapsed group included, and the variant sentence with its base allowed and denied.
- **Checkpoint:** unit suite and Firefox.

**Out of scope:** listing recordings per tool on People. The person's kind and the roles that give it already decide what they see: everyone's or their own recordings of the tools listed as launchable.

## Step 2: Bob's acceptance cases in the model

- **First task, before adding anything:** confirm, for each case below, the existing `GatewayIT` test that covers it, by reading its assertions, and record it in this plan's coverage map. Add a test only where the map says something is missing.
- **Rewrite the acceptance cases in [ACCESS-AND-ADMIN.md](ACCESS-AND-ADMIN.md#acceptance-cases)** as launch rules in format 3, as `GatewayIT`'s support fixture has them:
  - support allows zone A and system B5 and denies A3 and zone B;
  - a3 `Verify backup` denies support, and its variant `Verify backup (support)` allows only `database = reporting`;
  - b5 `Restore backup` denies support;
  - a tool in A replaces the rules it inherits and denies all;
  - support is a reviewer.
- **Bob:**
  - Verify backup in A3 only for reporting, through the variant.
  - A broken limit never gives more.
  - In B5 he runs ordinary tools and sees colleagues' recordings, except Restore backup's.
  - Moving Restore within B keeps them hidden.
  - The replacing tool in A stays unavailable even after another role allows all of A.
  - Zone C stays invisible.
  - **People** explains each of these, with the kinds of denial from step 1: Restore backup is `EXPLICIT`, A3's other tools `INHERITED`, the replacing tool `ALL`, C's tools `DEFAULT`. This extends `explainsBobsAccess`.
- **Alice:** a reviewer who may launch the ClickHouse commands but not MySQL's.
  - She sees everyone's recordings of the ClickHouse commands, replays and downloads them.
  - She sees no recording of a MySQL command, her own included, by list and by ID (404).
  - Being a reviewer gives her no delete, which needs admin.
  - New IT case, unless step 2's first task finds it covered.
- **Carol:** a reviewer, for one command.
  - Every recording of it that she sees offers both Replay and Download.
  - Both download formats work: the cast and the web page.
  - She can't delete it.
  - Likely an extension of `downloadsWhatsSeen`.
- **Erin:** launches a Production command and sees her recording. Her launch rule is taken away by import: from the next request she sees neither that recording nor her other earlier ones of it, by list or by ID. Given back, she sees them again. This is covered by `ownRecordingsFollowLaunch` if step 2's first task confirms it.
- **Dana and Sam:** moved to the roadmap's 4.10 and 4.11 rows, as acceptance checks there, with their wording brought to the model: Dana's grants become launch rules in her zone, and Sam's tool comes with its own rules.
- **Pages:** a person laid out like Bob, with every kind of denial, through the simulated gateway.
- **Checkpoint:** unit suite and Firefox; you run `GatewayIT` on MariaDB and MySQL.

## Step 3: Round trips

- **`ExportTest.writesEverythingSoThatTheImportStoresItAsItIs`** gets users' rules, both Allow and Deny, on a zone and on a tool, and a user rule whose user is disabled.
- **New `GatewayIT` case, `theExamplesGoThroughExportAndImport`,** for `examples/tools.yaml` and `examples/dev-tools.yaml`. `dev-tools.yaml` has `@ACCOUNT@` replaced, as `dev-setup.sh` does. For each file:
  1. Import it into a database of its own, made by the test as the other `terminalia_..._` databases are, and skipped like them if the account may not create one.
  2. Export it with the export command, as an operator would.
  3. Check that the export has `format: 3` and every variant, user, role, zone, system and tool of the file, with the same launch rules. This is compared as parsed files, not as text, since comments and order don't survive.
  4. Import the export again: **Already current**, at the same revision.
  5. Import the original file again: also **Already current**.
  6. Drop the database.
- **Checkpoint:** unit suite; you run `GatewayIT` on MariaDB and MySQL.

## Step 4: Documents

- **[ACCESS-AND-ADMIN.md](ACCESS-AND-ADMIN.md):** rewritten for the model:
  - how launch rules, variants and recording kinds work;
  - the launch safeguards;
  - the data rows;
  - the acceptance cases from step 2.

  The step 4 note "Partly superseded" goes. Recording deletion, administration, deployment and Deferred are kept, with Dana and Sam pointing to 4.10 and 4.11.
- **[ADMIN-UI.md](ADMIN-UI.md):** People and Roles described as built; the Roles grid and exception editor marked as replaced by 4.9's rules editor; the superseded note goes.
- **[DESIGN.md](DESIGN.md):** the People bullet gets the four kinds of denial, overridden rules and the "Not for them" group.
- **README:** the People sentence gets the same.
- **[Roadmap](ACCESS-ROADMAP.md):** 4.8 marked done once you accept it; 4.10 and 4.11 carry Dana's and Sam's cases.
- **This plan:** marked done.
- **PERMISSION-RULES.md:** untouched.
- **Checkpoint:** review.

## Constraints

- No containers, live database changes, staging, commits or pushes. The gateway on 8443 and its database aren't touched.
- Offline builds and unit tests only, with Firefox. You run `GatewayIT` and any benchmark.
- Every step stops for review.
- The rules editor stays in 4.9.

## Estimate

- Step 1: about 2.5 hours.
- Step 2: about 2 hours, plus your GatewayIT runs.
- Step 3: about 1 hour, plus your GatewayIT runs.
- Step 4: about 1.5 hours.
