# 4.9 plan: the rules editor

**Status:** approved on 2026-12-30, with five clarifications and further acceptance checks, made here. All four steps are approved, and 4.9 is complete.

Part of [milestone 4](ACCESS-ROADMAP.md#4-admin-ui-and-configuration-management), after [4.8](PLAN-4.8c.md). It replaces the original permission grid and exception editor with an editor of launch rules as [Permission rules](PERMISSION-RULES.md) has them. PERMISSION-RULES.md is read, not changed, and its proposal status changes only with your approval.

## What the roadmap asks

From the 4.9 row:

1. Show each command's resolved rules, with the deciding rule, tier and scope for each person, every matching Allow, and when default denial decides.
2. Preview every [change that can widen access](PERMISSION-RULES.md#changes-that-can-widen-access), and switching a tier from `merge` to `replace`, on every command below the change.
3. Mark rules with no effect today.
4. Keep empty replacements through save, export and import.
5. Count newly visible earlier recordings through 1,001.

## What exists, and is reused

- **`LaunchRules`** resolves the rules along a path, `effective(scopes)` for a zone, system or tool, and decides a person's verdict with its tier, its deciding matches (every role's Allow when roles allow) and, since 4.8c, the rules it overrode.
- **`Snapshot.launch`** holds each scope's own rules: the rule for all, roles' and users' rules, and both replace flags. An empty replacement is a replace flag without rules, and is kept by import and export (`ExportTest`, `keepsTheRulesOfWhatIsListedAsRetired`).
- **`AdminWriter`** saves one `Edit` against a revision: it locks the configuration row, checks the caller is an admin who may sign in, validates the result as the import would, writes, records history and audits `CONFIGURE`, all together. Its `Impact` already has, for any change:
  - who becomes or stops being an admin;
  - the newly visible recordings of others, counted through 1,001 by `Exposure`, with the people;
  - **`launches`**: for each person, every tool they may launch now and couldn't, or the other way round, with why, from `EffectiveAccess.changes`. It compares every person on every tool, so "every command below the change" is covered without walking the tree separately.
- **History** already records a scope's launch rules among its values (`Snapshot.items`), so a browser change to them shows up as a change of that scope.
- **The shared editor in `admin.js`** (`impactLines`, confirmations, 409 handling, read-only) already shows launch gains and losses, and confirms newly visible recordings. People and Roles use it.
- **Step 1 of 4.8c's sentences** for tiers, denials, sources and overridden rules (`tierText`, `denialText`, `sourceText`) are reused for each person's verdict.

**Missing:** a view per zone, system or tool; an `Edit` for launch rules; a way to find rules with no effect; and the page.

## Decisions, approved

1. **A Rules tab beside People and Roles.** It shows the zones with their systems and tools as a tree, as the start page groups them, retired ones only when asked for. Picking a zone, system or tool opens its rules. The Roles page's line "What it may launch changes only by import, for now" becomes a link there, and each tool on People's Access links to its rules.
2. **API paths by kind**, as scope IDs have `:` and `/` in them:
   - `GET /admin/rules`: the tree and the revision;
   - `GET`, `PUT /admin/rules/zones/{zone}`, `…/zones/{zone}/systems/{system}`, `…/tools/{tool}`;
   - `POST …/preview` for each, writing nothing.

   A `PUT` sends the scope's whole block, against the revision: since every change makes a new revision, a block changed meanwhile is a 409, not lost.
3. **Only the changed scope's rows are written,** not all rules as an import rewrites them. Browser saves then need, beyond what README names today:
   - `INSERT` on `launch_role_rules` (it has `DELETE` already);
   - `INSERT` and `DELETE` on `launch_user_rules`;
   - `UPDATE` on `scopes` for the columns `launch_all`, `roles_replace` and `users_replace` only.
4. **Retired zones, systems and tools are shown, not edited.** Their kept rules are listed, as the import keeps them. Changing them stays with the import, or waits until the scope is back. This keeps the import's rule that a named retired scope supplies its complete rules apart from browser edits.
5. **Who counts as a person here:** everyone who may sign in, as `Exposure` and People have it, the admin the settings name included even if disabled. A disabled user's rule is shown marked "for someone disabled", not as having no effect.
6. **Launch gains are shown, not confirmed,** as on People and Roles. Newly visible recordings of others are confirmed, with their count and people, as now. A preview with no change says so, and saving writes nothing.

## Clarifications, from the review

1. **Inherited rules apart.** A scope's view has three sets, at one revision: its own rules, the rules it inherits (its parent's effective rules; none for a zone), and its effective rules. The editor then knows what removing a local entry reveals. Tested with a local Deny hiding an inherited Allow.
2. **"No effect" is about launches.** A rule has no effect today if removing it changes no one's launch outcome on any tool below: whether they may launch it, the tool being usable included. A different explanation with the same outcome, as when one of two Allows goes, isn't an effect. Such rules are marked as currently ineffective, never removed.
3. **Copying inheritance keeps local entries.** "Replace, keeping what's inherited" copies the effective tier, with the scope's own entries taking precedence over inherited ones for the same target. Tested with a matching and a conflicting entry.
4. **Damaged stored rules** are shown as damaged, with what's wrong and how the gateway reads them: a decision it can't read denies, a replace flag other than 0 or 1 replaces, a target that isn't stored matches nobody. A save never normalizes, drops or broadens a damaged rule it wasn't asked to change. A save to a scope with one is refused until the damaged rule is removed or replaced by this save, so that the admin decides.
5. **No silent overwrite after a 409.** A save carries the revision its form started from. After a 409 the page keeps the draft, shows what changed in the scope's block since, and needs a new preview against the current block before saving. Tested through the API and in Firefox.

**Further acceptance checks:**

- An empty replacement says that the other tiers can still allow.
- The notice for an added `all: allow` tells who it newly allows, who already may, and who stays denied by a rule of theirs or their roles'.
- Validation tests have duplicate targets, unknown targets, invalid modes and malformed decisions.
- Concurrent imports never mix revisions in the Rules view.
- No sensitive value in responses, previews, history or audit summaries.

## What the editor shows

For the zone, system or tool picked:

- **Its own rules,** in three tiers:
  - **The rule for all:** Inherit, Allow or Deny.
  - **Roles:** Merge or Replace, and one row per role with Allow or Deny. Only existing roles can be added.
  - **Users:** the same, per person, by name and identity. Only existing people can be added.
- **What it inherits,** its parent's effective rules, with where each is from.
- **What reaches it,** the compact view: the effective rule for all, and each role's and user's effective rule, with the zone, system or tool it's from.
- **Damaged rules,** marked with what's wrong and how the gateway reads them.
- **For a tool, each person and their verdict,** with step 1's sentences: may launch it or not, the tier that decided, every matching Allow, the overridden rules, the kind of denial and default deny. Grouped as People groups them: may launch, denied by their rules or their roles', and folded **Not for them**. For a variant, that its own rules decide, and its limits, sensitive ones hidden.
- **For a zone or system, the tools below it,** each with how many may launch it, linking to the tool.
- **Rules with no effect today** are marked: removing the rule changes no one's launch outcome below it (clarification 2). Examples from Permission rules:
  - a role Deny with no inherited Allow to cancel and no Allow for all to beat;
  - an `all: deny` with no inherited Allow for all;
  - a rule shadowed on every tool below it.

  This is worked out by removing each rule, or replace flag, one at a time, and comparing every person's verdict on every tool below. Installations have tens of people and hundreds of tools, so this is done on the server for each view, not stored.

## Editing

- **Removing a rule in a merged tier** shows the inherited rule it reveals before saving, for the same role or user.
- **Removing one inherited entry:** "Replace, keeping what's inherited" switches the tier to Replace and copies the effective entries as its own, the scope's own taking precedence, ready to edit, as Permission rules describes. The page says that later changes further out then no longer reach this scope.
- **Three different removals,** told apart in the form, as Permission rules has them:
  - switching Replace back to Merge keeps the local rules;
  - **Inherit this tier** drops the tier's rules and its mode;
  - deleting the last rule of a replacement leaves an empty replacement, which allows nothing through that tier. The page says so.
- **Validation** is the import's, through the snapshot: a role or person that isn't there, or a block on a retired scope, is refused with what's wrong. A block that inherits everything removes the scope's rules.
- **The preview,** through `AdminWriter`, before saving:
  - each person who may launch a tool now and couldn't, or the other way round, on every tool below, with the rules that decide now;
  - newly visible recordings of others, counted through 1,001, to be confirmed;
  - for an added `all: allow`, those it doesn't reach because a rule of theirs or their roles' decides first, by name, so that a role Deny now keeping someone out shows.
- **Saving** follows the [writer rules](ACCESS-ROADMAP.md#configuration-writers): the revision, a 409 that keeps what was typed and asks for a new preview, confirmations checked again after the lock, and read-only refusing with 403. The audit summary names the scope and what changed, such as "Changed launch rules of system a/a3 in the browser: roles: support allow → deny".

**Not in 4.9:** zones, systems and tools themselves, their placement and recording policy (4.10 and 4.11); rules on retired scopes (decision 4); a final Deny for groups or zones, deferred until delegation; and a simulator.

## Steps

### Step 1: what reaches each scope, read-only

- **`RuleView`** (`db`): for a zone, system or tool of one snapshot, its own block with damaged entries marked, the rules it inherits, the effective rules there, and:
  - for a tool, every person's verdict, built with `EffectiveAccess`'s existing launch explanation;
  - for a zone or system, the tools below with their counts;
  - the rules with no effect today, with why.
- **API:** `GET /admin/rules` and the three `GET`s, in `openapi.yaml`, admin only, at one revision. Users are named by ID, display name and identity; never a definition, and never a sensitive limit.
- **Tests:**
  - **`RuleViewTest`:**
    - Permission rules' compact example, with Jimmy, Billy, Alice, Bob and Carol, as its table has them;
    - every matching Allow named; default denial;
    - the no-effect examples above, and a rule that matters on one tool below of many;
    - a variant explained by its own rules;
    - a disabled user's rule shown as for someone who can't sign in, never as having no effect, and the disabled admin the settings name counted;
    - a local Deny hiding an inherited Allow, in the inherited set;
    - a redundant Allow marked as having no effect, though removing it changes the explanation;
    - a rule on a tool that can't be used marked as having no effect;
    - damaged entries: an unreadable decision, a replace flag of 2, a target that isn't stored;
    - damaged rules stay marked in the inherited and effective sets of the scopes below, two levels down, and a damaged mode above names its scope in `damagedAbove`.
  - **`AdminControllersTest`:** sensitive limits and damaged rules' stored values never sent; inherited damage marked; `editable` false whenever the installation is read-only, in both configurations.
  - **`GatewayIT`**, compiled for you to run:
    - `onlyAdminsSeeTheRulesOfAScope`: non-admins 403 on every path, 404 for scopes of another kind or zone, scope IDs by path, and a3's inherited Allow apart from its own Deny, against a real database;
    - `theRulesViewIsOfOneRevision`: two imports alternate, differing in staff's rule on cat and in whether Alice is in staff. The importer records each revision with its configuration; every response must be that configuration as a whole, and both must be seen.
- **Checkpoint:** unit suite.

### Step 2: saving a scope's rules

- **`RuleEdit`**, an `AdminWriter.Edit`:
  - `apply` replaces the scope's block in the snapshot and validates;
  - `write` updates the scope's three columns and replaces its rows in both tables;
  - `summary` names what changed, without anything secret.
- **The added `all: allow` notice** in the preview, from the verdicts' overridden rules.
- **Damaged rules (clarification 4):** a `PUT` replaces the whole block, so each of the scope's damaged rules is replaced or removed by it. The preview lists each, with what's wrong and what it becomes, and saving needs a new confirmation, `DAMAGED`. Nothing else writes another scope's rules, so a damaged rule elsewhere stays as stored.
- **API:** the three `PUT`s and their previews, with `confirmed`, as People and Roles have them. Decisions and modes are strings in the request, checked by `RuleEdit`, so that every malformed value is refused with what's wrong rather than as unreadable JSON. Nothing left out is read as none: a tier's `rules` has to be given, as an empty list for none, and a list that's left out or null, or an entry that's null, is refused (`rules` is nullable in the schema only so that a missing list isn't defaulted to an empty one). A tier that's left out is refused by validation.
- **History:** a damaged decision or mode is written to `configuration_changes` only as having changed (`hidden`), never as stored; a change between two damaged values is still recorded.
- **Tests:**
  - **`RuleEditTest`:**
    - validation: unknown role or person, retired scope, unknown scope (404), an unchanged block writing nothing, a block that inherits removing the rules;
    - an empty replacement kept;
    - each change in "Changes that can widen access" that the editor makes:
      - an Allow at a parent, on every tool below, but not on a tool that replaces;
      - `all: allow`;
      - removing a user or role Deny;
      - Replace to Merge against Inherit;
      - the last rule of a replacement deleted;
      - Merge to Replace, which can narrow, and also widen where it removes an inherited Deny.
    - Exposure for a reviewer who gains a tool, through 1,001.
  - **`AdminControllersTest`:** the request mapping, and the preview's damaged rules and `all: allow` notice. Read-only 403 and the 409 are tested through HTTP in `GatewayIT`, as this test checks mappings only.
  - **`GatewayIT`**, for you to run:
    - `aRulesSaveNeedsThePrivilegesReadmeNames`: refused without the new privileges, writing nothing; saved and removed with them;
    - `aRulesSaveDecidesTheNextRequest`: Bob refused and logged; validation; the preview; the next request's launch, list and recordings; a 409 for a draft from before, the current revision named, nothing written, and the draft previewed again against what changed; a damaged rule replaced only once confirmed;
    - `aRulesSaveEndsUnversionedImportsAndExportsAsSaved`: the writer rules, and an export keeping an empty replacement and a user's rule that imports as Already current;
    - `aRulesSaveThatCantBeAuditedWritesNothing`;
    - `aReadOnlyGatewaySavesNothing`, extended: rules saves and previews refused with 403, and `editable` false.
- **README:** the new privileges.
- **Checkpoint:** unit suite; you run `GatewayIT` on MariaDB and MySQL.

### Step 3: the page

- **The Rules tab:**
  - the tree, with retired scopes behind **Show retired**;
  - each scope's rules, effective rules, people and marks;
  - the form, with the three removals and "Replace, keeping what's inherited";
  - the shared editor's preview, confirmations, conflicts and read-only.
- **Links** from People's Access and the Roles page.
- **`PagesTest`:**
  - each tier's states;
  - the compact view and the people grouped;
  - a rule with no effect marked;
  - copying inherited entries;
  - an empty replacement said so;
  - the preview with gains, losses and a confirmation;
  - a 409 keeping what was typed;
  - read-only with nothing to change.
- **Checkpoint:** unit suite and Firefox.

### Step 4: documents

- **[DESIGN.md](DESIGN.md):** the editor, its API and what a save writes; "launch rules change only by import" goes.
- **[ADMIN-UI.md](ADMIN-UI.md):** Rules described as built; Roles' "Replaced by 4.9" points to it.
- **[ACCESS-AND-ADMIN.md](ACCESS-AND-ADMIN.md):** the safeguards say which previews the editor shows.
- **README:** the Admin pages sentence.
- **[Roadmap](ACCESS-ROADMAP.md):** 4.9 marked done once you accept it, and 4.10 next.
- **This plan:** marked done.
- **Checkpoint:** review.

## Constraints

- No containers, live database changes, staging, commits or pushes. The gateway on 8443 and its database aren't touched.
- Offline builds and unit tests only, with Firefox. You run `GatewayIT` and any benchmark.
- Every step stops for review.
- PERMISSION-RULES.md stays untouched.

## Estimate

- Step 1: about 2.5 hours.
- Step 2: about 3 hours, plus your GatewayIT runs.
- Step 3: about 3.5 hours.
- Step 4: about 1 hour.
