# Permission rules for commands

> **AI editing requires permission.** Before making any edit to this document, an AI assistant must ask the project owner for permission and wait for explicit approval of that edit.

**Design proposal.** The same `launch` rules can apply at a zone, a system, a command (tool), or all three. Answer two questions in order.

1. **What rules reach the command?** Follow the path from zone to system to command. Skip the system for a command directly in a zone. The result is one set of effective rules for the command.
2. **May this person run it?** Evaluate that set in order of specificity, from Users to Roles to All. The first matching tier decides. If no tier matches, deny.

**During inheritance, omission means inherit. During evaluation, no match means deny.**

## The six rules

| Tier | Allow | Deny |
| --- | --- | --- |
| All | Allow everyone who reaches this tier | Deny everyone who reaches this tier |
| Roles | Allow a named role | Deny a named role |
| Users | Allow a named user | Deny a named user |

A launch grant cannot enable an account. Each rule has one target and one decision, Allow or Deny.

## Step 1. Resolve inheritance

A zone has no parent, so its own rules are the complete starting set. Both modes give the same result there. A system starts with its zone's effective rules. A command starts with its system's effective rules, or its zone's if it has no system. Omitting the entire `launch` block keeps the starting set unchanged.

Resolve the three tiers independently at each scope.

- **All** has a single value. Omit `all` to inherit it. A local `all: deny` cancels an inherited `all: allow`. It cannot deny access to anyone matched by a user or role rule, because they never reach All.
- **Roles** and **Users** each have their own optional `mode` alongside their `rules`. Omitting a whole section inherits that tier unchanged.

| Mode | How to build the effective rules for that tier |
| --- | --- |
| `merge` (default) | Start with the parent's entries. Add local entries, replacing any entry for the same role or user. |
| `replace` | Start empty. Use only local entries, ignoring current and future parent entries in that tier. |

For the same target at different scopes, the nearer rule wins, whether it says Allow or Deny. For example, a command can allow a role that its system denies. A replacement at a system also cuts off the zone's entries in that tier for commands below it. Those commands inherit the system's result.

All backends follow the same launch rules. To allow only grants made directly on a command, set `all: deny` and use `mode: replace` for both Roles and Users. Add the intended grants to those sections on the command.

### Removing an inherited entry

There is no neutral value for an individual target. Deleting a local rule in a merged tier reveals any inherited rule for that target. To remove one inherited entry while keeping the others, set the tier to `replace`, copy the inherited entries and edit the copy. The cost is that later additions and changes to that tier in the parent no longer reach this scope.

Deleting the last rule in a replacement leaves an **empty replacement**. For example, `roles: {mode: replace}` allows nothing through Roles and blocks all inherited role entries. Users and All still apply. Deleting the entire Roles section restores inheritance.

### Example with mixed modes

```yaml
launch:
  all: deny
  roles:
    mode: merge
    rules:
      Master: allow
      Apprentice: deny
  users:
    mode: replace
    rules:
      Jimmy: allow
      Billy: deny
```

Other inherited role entries still apply. Jimmy and Billy are the only direct user rules. A person in both Master and Apprentice is allowed unless a direct user rule denies them.

### Example with the default merge mode

A dash means the scope has no local rule for that target.

| Target | Zone | System | Command | Effective rule |
| --- | --- | --- | --- | --- |
| All | Allow | Deny | — | Deny from system |
| Role Support | Allow | — | Deny | Deny from command |
| Role DBA | Deny | Allow | — | Allow from system |
| User Jimmy | Allow | — | — | Allow from zone |

## Step 2. Evaluate the effective rules for a user

1. If there is a rule for this user, apply it.
2. Otherwise collect the rules for all roles the user belongs to. If any allows, allow. Otherwise, if any denies, deny.
3. Otherwise apply All if present.
4. Otherwise deny.

Within Users there is one effective entry per person, so no conflict arises. Between tiers, the higher tier decides whether its rule says Allow or Deny. Even a user rule inherited from the zone outranks a role rule on the command.

**Roles add up.** Joining a role never cancels a grant another role gives. A role Deny has two jobs. It cancels an inherited Allow for that same role, and it excludes the role's members from an All Allow when no user rule or other role grant decides for them.

In the default merge example, Jimmy may launch through his zone rule. Someone in both Support and DBA may also launch because DBA allows, even though the Support denial comes from a nearer scope. Someone in Support alone, with no user rule, is denied. Someone with no matching user or role rule reaches the system's All Deny.

### Final Deny

A user Deny on the command itself is final. There is no nearer scope or higher tier that can override it. A final Deny for a group or a whole zone is deferred until delegation is designed.

### Compact view of a command

Suppose the mixed-mode example inherits no additional roles. Once inheritance is resolved, the modes have done their job. The effective rules can be written compactly.

```yaml
# Derived rules for one command
launch:
  roles:
    Master: allow
    Apprentice: deny
  users:
    Jimmy: allow
    Billy: deny
```

| Person | Roles | Decision | Why |
| --- | --- | --- | --- |
| Jimmy | Apprentice | Allow | His direct Allow wins. |
| Billy | Master | Deny | His direct Deny wins. |
| Alice | Master | Allow | Master allows. |
| Bob | Master, Apprentice | Allow | Master allows, so Apprentice cannot cancel the grant. |
| Carol | None | Deny | No user or role rule matches. |

For evaluation, the compact form can omit `all: deny` because default denial gives Carol the same result. The rules view must still identify the explicit rule that decided in the original example.

During inheritance the distinction matters. If the zone sets `all: allow` and the system omits `all`, a command that omits `all` allows Carol. A command that sets `all: deny` denies her.

## Common configurations

### Allow everyone in a zone except Billy

```yaml
launch:
  all: allow
  users:
    rules:
      Billy: deny
```

### Allow only Support in a zone

```yaml
launch:
  roles:
    rules:
      Support: allow
```

At zone level everyone else reaches default deny. On a system or command the same block would merge with inherited grants.

### Give Jimmy an exception on one command

```yaml
launch:
  users:
    rules:
      Jimmy: allow
```

All other entries stay as inherited.

### Block all three paths to a command

```yaml
launch:
  all: deny
  roles:
    mode: replace
  users:
    mode: replace
```

The two empty replacements remove inherited role and user grants. The All Deny cancels any inherited All Allow. Together they leave nobody able to launch the command.

### Allow only Jimmy to run Restore

Production allows Support. Its Database system also allows Alice directly. Restore must exclude both grants, including any new grants added to Production later.

```yaml
launch:
  all: deny
  roles:
    mode: replace
  users:
    mode: replace
    rules:
      Jimmy: allow
```

Jimmy's direct Allow wins. Everyone else reaches the explicit Deny for All. Removing Jimmy's rule while keeping both replacements leaves nobody with access. Removing the whole Users section instead brings Alice's inherited grant back.

## Arguments belong to the command

There are no parameter limits on grants. To restrict arguments for some people, define a separate command that fixes or narrows those arguments and grant it instead.

| Command | Definition | Granted to |
| --- | --- | --- |
| Verify backup (reporting) | Fixes `database` to `reporting` | Support |
| Verify backup | Accepts any database | DBAs |

A Support member who also belongs to DBAs may run both commands. The restricted command only constrains launches of that command.

## Recordings follow launch

Recordings have no permission rules of their own. User, reviewer and admin are kinds of role. Seeing a recording includes replaying and downloading it.

Only assigned roles determine a person's kind. Admin ranks above reviewer, and reviewer above user. Someone without roles is a user. The highest kind applies to every command the person may run, however they gained launch access.

| Kind of person | On a command the person may run | On a command the person may not run |
| --- | --- | --- |
| User | Their own recordings of the command | Nothing |
| Reviewer | Everyone's recordings of the command, including earlier ones | Nothing |
| Admin | The same as a reviewer | Nothing |

Current launch access decides visibility, even for the owner. Losing access hides all recordings of that command, including one's own. Nobody can see recordings of a retired command. Granting launch to a reviewer or admin deliberately exposes all earlier recordings of that command. The impact shown before the change must count those recordings.

Deleting recordings remains an admin action, independent of these visibility rules.

## What the rules view must show

Show each command's resolved effective rules and, for each person evaluated, the deciding rule and its scope. Identify all matching Allows when several roles grant access. Explain when default denial decides.

For a user or role Allow added to a zone or system, show who gains access on **every command below it** where the tier still inherits through the full path. Account for nearer rules for the same target and for higher tiers. Count newly visible earlier recordings for reviewers and admins.

### Changes that can widen access

- Adding an Allow at a parent can grant access across many commands.
- Adding `all: allow` grants access to everyone who reaches All.
- Removing a user Deny or a role Deny can reveal an inherited Allow or let a lower tier decide.
- Removing `mode: replace` restores the default merge and keeps local entries. Deleting the whole section restores inheritance and drops local entries. Either can bring back parent grants. Deleting only the last rule leaves an empty replacement that grants nothing through that tier.
- Removing a role or a membership can remove a role Deny. This widens access only where All allows and the person now falls through to it.
- Moving a command to another system in the same zone can change its inherited launch grants. Newly eligible people also gain access to earlier recordings according to their role kind.
- Adding someone to a reviewer or admin role or changing a role's kind can expose everyone's earlier recordings on every command they may run. Count these gains even when launch access stays the same.
- Returning a retired command makes its earlier recordings visible again to people who may now run it, according to their role kind.

### Rules with no effect today

Mark rules whose removal would leave current decisions unchanged. They can matter when surrounding rules change. Examples include a role Deny with no inherited Allow to cancel and no All Allow to beat, an `all: deny` with no inherited All Allow, and a rule shadowed on every command below it.

## Migration from today's model

### Launch

The goal is exact preservation of which commands each person can run and with which arguments.

| Today | This model |
| --- | --- |
| A role's Allow | Allow that role. |
| Off | Deny that role. This is exact in the absence of All rules. Another role can still grant access. |
| Explicit launch | Set `all: deny`, replace Roles with the command's own entries, and replace Users with an empty set. |
| A grant with parameter limits | Create a separate command restricted to those limits and grant it to that role. |

When splitting a command, preserve the effect of the old limit on inherited grants. For example, if Support had a zone Allow and a reporting-only grant on Verify backup, give Support a Deny on the unrestricted command. Give the reporting variant only its intended grants, using empty or selective replacements to keep out unrelated inherited grants. A Support member who is also a DBA keeps unrestricted access through DBA.

Prove equivalence by evaluating every person against every command under both models. For a split command, compare the original set of permitted launches with the combined launches of the unrestricted command and all its restricted variants. The migration report must name each command created from a limited grant and identify its original command and role.

If an All Allow is later added above a migrated Off, the role Deny starts excluding members who would otherwise inherit that Allow. The preview must name those people. A direct user rule or another role's Allow can still decide first.

### Recordings

Recording access changes deliberately. The migration report must name everyone who gains or loses access, the commands affected and the direction of the change. Compare both replay and download rights, including these cases.

- Reviewers who could see recordings but cannot run the command lose those recordings.
- Where own replay was off, owners who may run the command gain access to their own recordings if they lacked it.
- Admins and reviewers who may run a command gain access to other people's recordings where they lacked it, including earlier recordings.
- Owners who cannot run a command lose any prior access to their own recordings. Retired commands lose all viewers.

When a command is split, earlier recordings stay with the command that ran. The migration report must identify losses caused by the split. For example, a Support member who can now run only Verify backup (reporting) loses access to their earlier Verify backup recordings, even those for the reporting database. A member who retains access to the original through DBA still sees their own earlier recordings.

## Open decisions

- Which stable user identifiers should direct user rules use?
- How should a final Deny for groups or zones work together with delegation?
- What happens to rules naming a deleted role?
- What does admin cover beyond reviewer?
