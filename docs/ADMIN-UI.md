# Admin UI and configuration · Milestone 4

**Agreed design · Reviewed against `a6302c8`**

**Partly superseded in 4.8.** The [permission model](PERMISSION-RULES.md) replaced roles' access entries, exceptions, limits and recording levels with launch rules on zones, systems and tools, variants, and a role's `reviewer` flag; [DESIGN.md](DESIGN.md) describes what is built. Files have one format, `format: 3`, for import and export, and the database one schema, version 11, with no upgrade. The Roles grid below is not built: launch rules change by import until the rules editor of 4.9.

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

1. Validate the complete result, including defaults, omissions, retained permissions and recovery admin handling. If it matches the stored configuration, report **Already current** and write nothing, even for an old or unversioned file. This makes a retry after a lost connection safe.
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

Use one installation-wide configuration row starting at revision 0. Store the revision and the permanent flag for Admin edits together. Increment once per committed change to people, memberships, roles, permissions, scopes, policy or tool definitions, whether one field or an entire import. Launches, recording deletion, expiry, previews, audit writes and unchanged saves leave it alone. Schema version and tool version are independent.

The editor loads its data and revision together. Every Admin API configuration save must supply that full revision, even before the first edit. Only the CLI can use the unversioned import rule. Before saving, the server checks admin status, validates the result and shows the impact against that revision. Repeat authorization and validation on save. Browser edits change only the selected object and its specified relationships. File omission rules apply only to imports.

Every writer locks that row before reading the configuration it will change. Recheck the original revision and the unversioned-file rule there, even after a successful preview. Commit configuration, versions, revision, flag, history and audit together or roll back together. On Galera every writer must update the same row. On a transaction retry, reread the state and repeat all checks with the original input. Never substitute the latest revision for the caller's. Release locks before waiting for user input.

Save safe before/after details with the revision from the first write, so History can explain earlier edits. They need a table of their own, with a row for each person, role, scope or tool that changed. The audit log can't serve for that: an import is a single text there, cut off after 60,000 characters.

**Someone must stay able to administer.** Refuse a browser save that would leave no enabled admin, unless the configured recovery identity has an exact matching user row. A startup warning about a missing row means that person cannot sign in yet. Warn admins who are about to remove their own rights.

If Sam and Jo edit revision 13, Sam's save creates 14. Jo's save gets HTTP 409 with the current revision. Keep Jo's edits in the form and load what Jo was editing again. If that is unchanged and the edit is still valid, say **“Something else changed. Review the impact and save again.”** If it changed, show the current values beside Jo’s and identify the intervening edit. Either way another deliberate save against 14 is needed, after the consequences have been worked out again. No automatic merge.

**Decision 3 — History and retention.** Keep immutable tool definitions indefinitely, including retired tools. Only installation admins may inspect old definitions, through an explicit **View definition** action. Audit that access. Keep the default History view and audit summaries free of argument values, environment values and secret contents. Hidden arguments are visible to an admin inspecting the definition. Never fetch resolved secrets or launch inputs. The price: a password written into a definition by mistake stays in the old version after it is corrected. It has to be changed, as it would after any leak. The Tools page says so and points to secret references.

Version 1 is the first definition. Append a version when the stored definition changes, including a tool rename. A move, group rename, retirement, permission edit or unchanged return alone creates no version. A terminal's tool ID and version identify the definition used at launch, and a foreign key makes sure it exists. Its launch path remains historical. History records moves separately.

## Four pages for installation admins

Show **Admin** beside the signed-in name only for admins. Leave the operator page and recording deletion where they are. Check every Admin request on the server. Reuse certificate sign-in, CSRF protection and the content policy. Give each page its API as it ships. Use the existing [rights rules](ACCESS-AND-ADMIN.md#how-permissions-work) for all explanations and warnings.

Six everyday jobs are adding a colleague, disabling access, explaining a permission, changing a role, publishing a command and investigating a change. Open directly on People. Use ordinary forms with **Save** and **Cancel**, and show consequences beside Save. If every save asked again, nobody would read it. So ask for explicit confirmation only when someone becomes an admin, others' past recordings become visible, a role is removed, a person is disabled, or something is retired.

### People

```text
People    [Find name or identity]    [+ Person]
Bob       Enabled     Support
          Certificate identity    Roles    Effective access
```

Edit the display name, enabled state and memberships. Show each grant and its source, including zone replay defaults and alternative unlimited grants. Show new admin rights and access to past recordings before adding a role. Mark the configured admin and explain why they cannot be disabled here. Warn that disabling ends running terminals, while removing launch access leaves them running. Enter the certificate identity on creation and keep it fixed. Treat a new identity as a new person for now. Transferring a person's history needs a separate decision.

### Roles

```text
Support     [ ] Admin    [ ] Manage all terminals
Zone        Launch       Own casts     Others' casts
A           Allow        Download      None          [+ Exception]
```

**Since 4.8:** the role's Admin, Reviewer and Manage all terminals flags and the kind they make, user, reviewer or admin, with the exposure confirmation when someone may newly see others' recordings; removal deletes its memberships and launch rules, and lists for each member their kind before and after and the tools they lose or gain. The rest of this paragraph describes 4.7. **Built in 4.7:** the list of roles with their members and their own settings, sensitive limits hidden. A setting for a retired scope is marked: its launch setting does nothing, while its settings for recordings still count for those launched before; adding a role with a fixed ID, changing its description, Admin and Manage all terminals; and removal. Removing a role works as an import that leaves it out: its memberships and all its settings go, also retained exceptions for retired scopes. The confirmation names each membership and setting that goes, and for each member what they lose compared with their other roles, including a command kept only within narrower limits and lower recording levels. Recording levels are compared by each recording's tool and launch path, as the gateway checks them, so recordings of a tool launched before it moved count where they were launched. Who gains or loses Manage all terminals is shown, not confirmed. Editing what a role allows waits for the [permission model](PERMISSION-RULES.md) and its rules editor, which replace the grid below.

Expand only the systems and tools with exceptions. Show inheritance and parameter limits. Before reset, removal or save, show affected people, newly granted admin rights and ineffective limits. Show one count of distinct past casts of others newly covered by replay or download grants, using launch paths and excluding deleted and expired casts. Count through 1,001 to distinguish exactly 1,000 from “more than 1,000”. Label this potential exposure since some members may already have access. Explain that removing a role also drops retired exceptions.

### Tools

```text
ClickHouse  /  Recovery  /  Verify backup       [Show retired]
[+ Zone]   [+ System]   [+ Tool]                [Copy] [Retire]
Command    Arguments    Recording               Can be run by
```

Allow tools directly in zones. Keep the current argument model. Show the backend, account and host, executable, arguments and environment in order. Warn that editing a command can run code as its account. Show effective launch roles before creation, moving or removing explicit launch protection. Show reviewers or **No reviewers** for a new zone. Warn about changes to own replay and recording policy. Show affected children on retirement and retained exceptions on return. Block invalid limits and cross-zone moves. Offer a copy with a new ID and no copied grants. Show inherited grants at the destination. Saving never runs a tool.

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
