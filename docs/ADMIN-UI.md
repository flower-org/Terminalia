# Admin UI and configuration · Milestone 4

**Agreed design · Reviewed against `a6302c8`**

**Since 4.8**, launch and recording rights follow the [permission model](PERMISSION-RULES.md): launch rules on zones, systems and tools, variants for narrower rights, and a role's `reviewer` flag. [DESIGN.md](DESIGN.md) describes what is built. Files have one format, `format: 3`, for import and export, and the database one schema, version 11, with no upgrade. Since 4.9, launch rules also change in the browser, on [Rules](#rules).

**The database is the master copy.** A browser save and a YAML import change the same configuration. Export gives you an editable snapshot. Terminalia never watches a file, writes to Git or reapplies YAML on startup.

For example, someone exports revision 12. Sam adds Bob to Support in the browser, producing revision 13. Importing the old file would remove Bob again. Terminalia shows that difference and refuses the change. Export revision 13, carry the intended edits onto it, review and apply.

A small team can put the file away after setup. If a team keeps YAML in Git, the same rule applies. Export after a successful change to capture the new revision.

## From file to running configuration

Use the same JAR and database settings as today. These are suggested commands, with the common `java -jar Terminalia.jar` prefix omitted.

| Command | Result |
| --- | --- |
| `export tools.yaml` | Write one consistent snapshot, including its revision. Fail before overwriting an existing file. |
| `import tools.yaml --preview` | Validate and show what would change against the current database, even for a stale file. No writes, including schema creation. |
| `import tools.yaml` | Validate again, check the revision, apply atomically and print the changes and resulting revision. No interactive prompt. |

**Decision 1 — When does a file need a revision?** Keep accepting hand-written files without a revision while YAML is the only writer. This preserves comments and existing scripts. The first committed configuration change through the Admin API permanently ends this exception, including for direct API calls. Viewing pages, cancelling, failed saves and unchanged saves do nothing. Later imports, restarts and switching to read-only mode never reset it.

Apply these checks in order, against the current configuration under the writer lock.

1. Validate the complete result, including defaults, omissions, launch rules kept for retired scopes and recovery admin handling. If it matches the stored configuration, report **Already current** and write nothing, even for an old or unversioned file. This makes a retry after a lost connection safe.
2. A pristine installation at revision 0 may take a snapshot from elsewhere, even one carrying a revision. Start its own numbering at 1. An installation with all tools retired or all users disabled is still an existing installation.
3. Otherwise, a supplied revision must match exactly. A missing revision is allowed only under the YAML-only rule above. Reject everything else and explain how to export and reconcile. No force switch.

Keep a readable sequence number in History. In YAML and API requests, use one `revision` string with the number and a fresh UUID generated on each committed change. Two installations, or two histories after a database restore, can both reach 13 with different contents. Compare the whole value. Reject null, empty or malformed revisions during validation.

Print the resulting revision after apply. A team keeping comments can update that one line in the file it just applied. Never copy a newer revision onto an older file to clear a conflict. Terminalia cannot detect a manually relabelled file.

Preview is optional and holds no lock across commands. Use the same comparison for preview and apply. Show additions, edits, moves, retirements, returns, disabled people, deleted roles, lost admin access and newly visible casts. Name dropped launch rules and the effect of inheritance, including in the apply report when preview was skipped.

### What an export contains

Export users including disabled accounts, memberships, roles, zones, systems, current tool definitions and their launch rules. Include retired objects in their usual places. For example, this excerpt keeps a rule of a retired tool that denies Support what it inherits from Production.

```yaml
format: 3
revision: "13-87ec6580-4a48-4430-a8dc-7b697df2f592"
zones:
  b:
    name: Production
    launch: { roles: { rules: { support: allow } } }
    systems:
      b5: { name: Recovery }
tools:
  - id: restore
    zone: b
    system: b5
    retired: true
    runAs: ops
    executable: /opt/restore
    launch: { roles: { rules: { support: deny } } }
roles:
  support: { reviewer: true }
```

- Allow `retired: true` on zones, systems and tools. An active child needs an active parent. Retired entries are absent from launch lists. Preserve stable IDs, last placement, zone policy and inactive definitions. Don't check a retired tool against its zone's recording policy, which may have become stricter since. Check it on return.
- **Named and omitted scopes differ.** For a named scope, even one marked retired, the file supplies its complete launch rules. Removing the tool's `launch` above drops its Deny, so Support inherits the zone's Allow, and with it, once the tool is back, its old casts. Omitting the entire tool instead preserves its rules. Removing Support itself deletes its rules. Reject references to scopes absent from the file, apart from built-in General.
- An omitted scope retires with its launch rules. Returning it by ID makes the file authoritative again. Built-in General counts as present even when implicit. Show each rule dropped on return, and what's inherited instead.
- Omitted users are disabled and lose memberships. Apply the configured recovery admin rule before comparing. Export stored facts, never the installation setting. Accept an explicitly disabled recovery row only if that exact identity is already stored disabled. The gateway override still applies. An omitted configured admin is supplied as today, enabled without roles.
- **Export everything or fail.** A tool or launch rule that is damaged in the database can't be written, and leaving it out would retire it on the next import. Name it and write no file. Before writing, read the result with the import's own parser and compare it with the database. Create the file with owner-only permissions.
- Sort by stable IDs for readable differences, preserving meaningful order such as arguments. Preserve types, exact text and secret references. A fresh export imported unchanged into the same installation produces no changes. Comments and formatting need not survive.

**Decision 2 — Where can someone export YAML?** Restrict bulk export to the local command with database credentials. Include hidden arguments for a faithful round trip. Never resolve secrets. Literal credentials in definitions would also be exported, so protect the file and inspect it before putting it in Git. Exclude certificates, keys, server settings, terminal data, recordings, audit events and prior versions. Use a database backup for disaster recovery.

## Saving safely

Use one installation-wide configuration row starting at revision 0. Store the revision and the permanent flag for Admin edits together. Increment once per committed change to people, memberships, roles, launch rules, scopes, policy or tool definitions, whether one field or an entire import. Launches, recording deletion, expiry, previews, audit writes and unchanged saves leave it alone. Schema version and tool version are independent.

The editor loads its data and revision together. Every Admin API configuration save must supply that full revision, even before the first edit. Only the CLI can use the unversioned import rule. Before saving, the server checks admin status, validates the result and shows the impact against that revision. Repeat authorization and validation on save. Browser edits change only the selected object and its specified relationships. File omission rules apply only to imports.

Every writer locks that row before reading the configuration it will change. Recheck the original revision and the unversioned-file rule there, even after a successful preview. Commit configuration, versions, revision, flag, history and audit together or roll back together. On Galera every writer must update the same row. On a transaction retry, reread the state and repeat all checks with the original input. Never substitute the latest revision for the caller's. Release locks before waiting for user input.

Save safe before/after details with the revision from the first write, so History can explain earlier edits. They need a table of their own, with a row for each person, role, scope or tool that changed. The audit log can't serve for that: an import is a single text there, cut off after 60,000 characters.

**Someone must stay able to administer.** Refuse a browser save that would leave no enabled admin, unless the configured recovery identity has an exact matching user row. A startup warning about a missing row means that person cannot sign in yet. Warn admins who are about to remove their own rights.

If Sam and Jo edit revision 13, Sam's save creates 14. Jo's save gets HTTP 409 with the current revision. Keep Jo's edits in the form and load what Jo was editing again. If that is unchanged and the edit is still valid, say **“Something else changed. Review the impact and save again.”** If it changed, show the current values beside Jo’s and identify the intervening edit. Either way another deliberate save against 14 is needed, after the consequences have been worked out again. No automatic merge.

**Decision 3 — History and retention.** Keep immutable tool definitions indefinitely, including retired tools. Only installation admins may inspect old definitions, through an explicit **View definition** action. Audit that access. Keep the default History view and audit summaries free of argument values, environment values and secret contents. Hidden arguments are visible to an admin inspecting the definition. Never fetch resolved secrets or launch inputs. The price: a password written into a definition by mistake stays in the old version after it is corrected. It has to be changed, as it would after any leak. The Tools page says so and points to secret references.

Version 1 is the first definition. Append a version when the stored definition changes, including a tool rename. A move, group rename, retirement, launch rule edit or unchanged return alone creates no version. A terminal's tool ID and version identify the definition used at launch, and a foreign key makes sure it exists. Its launch path remains historical. History records moves separately.

## Five pages for installation admins

Show **Admin** beside the signed-in name only for admins. Leave the operator page and recording deletion where they are. Check every Admin request on the server. Reuse certificate sign-in, CSRF protection and the content policy. Give each page its API as it ships. Use the existing [rights rules](ACCESS-AND-ADMIN.md#how-permissions-work) for all explanations and warnings.

Six everyday jobs are adding a colleague, disabling access, explaining a permission, changing a role, publishing a command and investigating a change. Open directly on People. Use ordinary forms with **Save** and **Cancel**, and show consequences beside Save. If every save asked again, nobody would read it. So ask for explicit confirmation only when someone becomes an admin, others' past recordings become visible, a role is removed, a person is disabled, a save replaces damaged rules, or something is retired.

### People

```text
People    Find [Name or identity]                       [+ Person]
Bob       Bob@Example.com    support · Reviewer        [Access] [Edit]
```

**Built.** Find someone by name or identity. Add a person with a certificate identity that then stays, and edit the display name, enabled state and memberships. Before saving, show new admin rights, who can no longer sign in with how many running terminals, and how many of others' past recordings become visible; confirm those. Mark the configured admin and explain why they can't be disabled here. Warn that disabling ends running terminals, while removing launch access leaves them running. Treat a new identity as a new person for now. Transferring a person's history needs a separate decision.

**Access** explains, for every tool that can be launched now, whether they may launch it and why, from the same rules as the gateway:

- the tier that decided, their own rule, their roles' or the rule for all, with each deciding rule and where it is;
- the rules that reach them but were overridden, such as a role's Deny that another role's Allow wins over, or their roles' rules when their own decides;
- the kind of denial: by a rule on the tool itself, by a rule inherited from its system or zone, by the rule for all, or by default, as no rule is for them;
- for a variant, its base and limits, and that its own rules decide, whether they may launch the base or not;
- why nobody may launch a tool that can't be used, without a denial made up for it.

Tools they may launch come first, then those their own rules or their roles' deny. Those only the rule for all or no rule keeps from them are folded under **Not for them**. Their kind, user, reviewer or admin, with the role that makes it, says which recordings of those tools they see. Limits of sensitive parameters are never shown.

### Roles

```text
Roles                                                   [+ Role]
support   Reviewer          Bob, Alice                [Edit] [Remove]
          Zone A: launch: allow
          System A3: launch: deny
```

**Built.** The list of roles with their members and their own launch rules, read-only here, as they change on [Rules](#rules): a rule for a retired scope is marked as kept but doing nothing now, and a damaged one says what's wrong. Add a role with a fixed ID, and change its description and its Admin, Reviewer and Manage all terminals flags. The page shows the kind they make, user, reviewer or admin. Newly visible recordings of others have to be confirmed. For each person, the count takes the tools whose others' recordings they may see after the change and couldn't before, leaving out what they see already, and counts distinct recordings of those tools, without deleted, failed or expired ones, through 1,001 to tell exactly 1,000 from more. The confirmation names the people: “12 of others' recordings become visible, to Bob, also those made earlier.” Who gains or loses Manage all terminals is shown, not confirmed.

Removing a role works as an import that leaves it out: its memberships and launch rules go, also those kept for retired scopes. The confirmation names each membership and rule that goes, and for each member what changes, measured against their other roles and their own rules: admin, Manage all terminals, their kind before and after, and each tool they lose or may launch now as a Deny of the role goes.

**Replaced by [Rules](#rules).** The grid of launch and recording levels per zone, with **+ Exception** for systems and tools, isn't built: the [permission model](PERMISSION-RULES.md) has no recording levels, and Rules edits launch rules instead.

### Rules

```text
Zones, systems and tools    [Show retired]
ClickHouse   zone · own rules       Tool Check                                   [Edit]
  Recovery   system · damaged       Its own rules
    Check    tool · own rules         For all: inherited
                                      Roles: merged with what's inherited
                                        support: Deny
                                    What it inherits
                                      support: Allow, from zone ClickHouse
                                    Who may launch it (3 of 7 who may sign in)
```

**Built.** A tree of zones, with their systems and tools, retired ones behind **Show retired**. For the one picked, at one revision:

- its own rules: the rule for all, and for roles and users the mode, merged with or replacing what's inherited, and each rule;
- what it inherits, and what reaches it, each rule with where it's from;
- for a tool, each person who may sign in with their verdict and why, grouped as on People, **Not for them** folded; for a zone or system, the tools below, with how many may launch each;
- rules with no effect today, marked and kept: without them, nobody's launches change on any tool below. A rule for someone disabled is marked as counting once they can sign in;
- damaged rules, with what's wrong and how the gateway reads them, also those further out that shape what it inherits.

**Edit** opens a draft of the whole block. Rules are added for existing roles and people only. Removing a rule of a merged tier shows what's inherited instead. The page tells the three removals apart: Replace back to Merge keeps the rules; **Inherit this tier** drops them and the mode; deleting the last rule of a replacement leaves an empty replacement, which allows nothing through that tier, while the other tiers still can. **Replace, keeping what's inherited** copies what reaches the tier as its own, its own rules first, and says that later changes further out no longer reach it.

The preview shows each person's gains and losses on every tool below, and confirms newly visible recordings of others, as on People and Roles. Saving writes the whole block, so it lists each damaged rule of the scope with what it becomes, or that it goes, to be confirmed; damaged rules elsewhere stay. An added Allow for all says, per tool, whom it newly lets launch it, who already could, and who stays kept out by a Deny of theirs or their roles'. After another change the draft stays, the page says what changed in the block and asks for a new preview. Retired scopes, and a read-only installation, show their rules without Edit. Each tool on People's Access links to its rules.

### Tools

```text
ClickHouse  /  Recovery  /  Verify backup       [Show retired]
[+ Zone]   [+ System]   [+ Tool]                [Copy] [Retire]
Command    Arguments    Recording               Can be run by
```

Allow tools directly in zones. Keep the current argument model. Show the backend, account and host, executable, arguments and environment in order. Warn that editing a command can run code as its account. Show effective launch roles before creation, moving, or changing the tool's own launch rules. Show reviewers or **No reviewers** for a new zone. Warn about changes to recording policy. Show affected children on retirement and kept launch rules on return. Block invalid variant limits and cross-zone moves. Offer a copy with a new ID and no copied launch rules. Show the inherited rules at the destination. Saving never runs a tool.

### History

```text
[Person] [Tool] [Date]       Revision    Change             By
                            14          Verify backup v3   Sam
                            13          Support members    CLI import
```

Show time, actor or import source, outcome and safe before/after details. Link to the affected tool version. Label a CLI import honestly when its human author is unknown. This page is read-only.

## Scope

**Decision 4 — Deployment.** Ship one combined application. By default `terminalia.admin.read-only=false` and its database account needs configuration write privileges. Defer [split modes](ACCESS-AND-ADMIN.md#deployment) until a team needs browser edits with a separate database account.

With `terminalia.admin.read-only=true`, admins may inspect configuration and History. Show **Read-only · Change configuration by import** and hide editing controls. Reject every Admin configuration write on the server with HTTP 403, even with a writable account. The local import keeps its own credentials and remains available. The setting leaves terminal operations, admin recording deletion and audit writes unchanged. The gateway account still needs those runtime privileges.

Leave browser YAML upload/download, Git integration, per-object revisions, automatic rollback, identity transfers, approvals and a permission simulator out for now. Certificate setup and delegated zone editing keep their later milestones. See the [reviewable steps and tests](ACCESS-ROADMAP.md#4-admin-ui-and-configuration-management).
