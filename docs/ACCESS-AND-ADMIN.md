# Access control and administration

**Design for discussion.** Simple by default. Sophisticated if and when needed. See [DESIGN.md](DESIGN.md) for current behavior.

A small team should be able to start one JAR, name an administrator, create a tool and let Bob run it. A larger team should be able to delegate ClickHouse to Dana and answer “Why can Bob do this?” without reading SQL.

## What Bob sees

The start page keeps today's tabs, folding systems and command forms. A **zone** is a team's area. A **system** groups tools inside a zone. A **tool** defines one command and can also sit directly in a zone.

- Show only runnable tools, systems containing them and zones containing either. If Bob can run commands in A and B, he sees those tabs. With no rights in C, he sees no trace of C, even in API results, filters or counts.
- Recordings and Admin have their own permissions. A reviewer can see an authorized recording's path without a runnable tool or tab. An editor can see an empty zone in Admin. Only show a link to a current tool when the user may run it.
- Apply these checks on the server, including direct requests by ID. Filter before pagination. Keep existing live terminal rules separate. Recording rights never grant attachment to a terminal.

## Permissions from broad to specific

**Proposal for review.** Give a role defaults for a zone and show exceptions only when needed. Resolve each setting independently, starting at the tool, then its system if any, then its zone. The first explicit value wins **within that role**. Direct tools skip the system.

| Setting | Choices |
| --- | --- |
| Launch | Off, Allow, or Allow with parameter limits on a particular tool |
| Own recordings | None, Replay, Download |
| Other people's recordings | None, Replay, Download |
| Delete own recordings | Off or On |
| Delete other people's recordings | Off or On |

Every setting can be left unset. **Inherit** follows the parent. **None** or **Off** explicitly replaces this role's inherited value. Changing one setting leaves the others alone. Download includes replay. Deletion is independent.

### Example — Bob's Support role

The table shows only what an administrator enters. A dash means inherit. Both deletion settings stay off.

| Location | Launch | Own casts | Others' casts |
| --- | --- | --- | --- |
| Zone A | Allow | Download | None |
| A → A3 | Off | Replay | — |
| A → A3 → Verify backup | Only database = reporting | — | — |
| Zone B | Off | Replay | None |
| B → B5 | Allow | — | Replay |
| B → B5 → Restore backup | Off | — | None |

Bob can run Verify backup for reporting in A3, but no other A3 command. In B he can run B5 commands except Restore backup. He can replay colleagues' B5 casts except Restore backup. Nothing here gives Bob access to C.

### Combining roles and defaults

1. Resolve each role separately. Combine the results by taking the highest recording level and accepting any role that allows the action. If another role grants Restore backup, Bob can run it. Show which role grants it on Bob's page. There is no global deny.
2. For launches, one effective grant must permit the entire request. Never mix parameter limits across roles. A tool-specific constraint replaces the broad launch grant in that role. Check the schema, defaults, omitted parameters and all limit names on save, preview and launch.
3. With no applicable grant, deny access. Each zone has **Users may replay their own recordings**, on by default. Proposed interpretation with overrides — use this fallback only if no role specifies an own-recording level along the path. An explicit None can therefore override the fallback. Turn it off in Production for a default of None / None. A former operator may still see their own casts under this rule.
4. An installation admin can delete any recording by default. Admin status alone grants neither replay nor download. Everyone else, including zone editors, needs an explicit deletion grant.

**Decision needed before implementation.** Should an explicit zone or system Allow automatically cover future commands? The example assumes yes. Default launch stays off. Warn before granting broad access and show who would gain access when adding or moving a tool. The more conservative option keeps launch grants per tool and allows inherited recording settings only.

If systems carry rights, give them stable IDs within the zone. Names can change. A system named General is ordinary. A tool without a zone belongs to the built-in General zone. Show the effect on permissions before moves. Only an admin can move a tool across zones. Check destination restrictions and explicitly review any tool-specific grants before carrying them over.

## Recordings and deletion

Store the owner, tool version, stable zone, optional system and tool IDs, and display names at launch. Evaluate today's rights against that historical path. A rename or move cannot transfer past casts to a different team. Keep referenced identities and scopes available for history. Recording is required unless an admin relaxes the zone policy.

Return per-recording actions from the gateway. Enforce the same rules for listing, metadata, replay, both download formats and deletion. Audit allowed and refused operations. Keep inaccessible and nonexistent IDs indistinguishable. A viewer already receives the data. Export controls and deletion cannot recall copies.

**Proposed Delete workflow.** Offer Delete for a finished recording. Show tool path, owner and time in the confirmation. A person with deletion alone gets only the identifying metadata needed to act. Never delete an active recording. Keep automatic expiry independent.

On confirmation, recheck authority and state. Save the deletion request and audit event atomically, immediately block new reads, then let the gateway remove the file. Retry failed removal after restart. Distinguish pending cleanup from completed deletion in History. Preserve terminal history and the append-only audit log. Test cancellation, duplicate requests, simultaneous expiry and a disk error.

## Who administers what

**Admin** manages all zones, systems, tools, people, roles, recording policy and execution restrictions. An admin can grant themselves access. Log every such change. Name the first admin in configuration so that person retains recovery access. Warn that reassigning a user's certificate identity transfers access to that user's history.

**Zone editor** is a trusted administrator of one zone. Dana can maintain its systems and local and SSH tools, and grant existing roles launch rights there, including roles she holds. She cannot change memberships, recording rights, execution restrictions or other zones. Reserve Podman tools and their launch grants for admins, including when applying broad grants. Explain this exception in the UI.

Only admins set allowed local accounts, SSH host/account pairs and secret references. All three lists start empty. Validate them on save and launch. A zone editor can cause code to run under those accounts and could expose any permitted secret. Warn when zones share accounts. Masking is no defense against an editor who can choose the command.

## Four Admin screens

| Screen | What to do there |
| --- | --- |
| Tools | Create zones, systems and direct or nested tools. Edit arguments and recording policy. Review changes and affected access before saving. |
| People | Manage identities and roles. Inspect effective rights and their sources, including exceptions. |
| Roles | Set zone defaults, expand a system or tool to set exceptions, see inherited values and reset to Inherit. |
| History | Inspect versions, safe before/after summaries, actors and outcomes. Keep secrets and sensitive values out. |

Authorized changes take effect on save. Check the expected revision to prevent lost edits. The database is authoritative. YAML export includes its revision. Import shows differences, rejects stale revisions and validates the complete result before applying it atomically. Unchanged imports create no tool versions.

## Deployment

One JAR, one HTTPS port, one configuration file and one MySQL account. One process serves the operator page and Admin with existing client certificates, CSRF protection and content security policy. Treat terminal output as untrusted. Check privileges on every request.

| Mode | Behavior |
| --- | --- |
| `both` (default) | Gateway and Admin share a listener and database account. That account can change configuration. |
| `gateway` | Operator features only. A separate gateway account can have read-only configuration access. |
| `admin` | Admin UI and API only. No launchers, recording files, decryption keys or terminal cleanup jobs. |

For isolation, run the same JAR twice with `TERMINALIA_MODE=gateway` and `TERMINALIA_MODE=admin` on different ports or hosts, using separate accounts against one database. Only one gateway may own runtime work. Admin-only mode can request deletion through the database. The gateway performs disk cleanup.

## Acceptance cases

Use these people as test fixtures, never as built-in roles.

| Person | Expected behavior |
| --- | --- |
| Bob, operator | Exercise A, A3, B and B5 above via UI and API. Reject production for Verify backup. C stays invisible. |
| Alice, reviewer | Replay others' ClickHouse casts without launch, download, deletion or MySQL access. |
| Carol, exporter | Download her own ClickHouse casts and only replay others'. Refuse deletion until explicitly granted. |
| Dana, ClickHouse editor | Maintain Recovery and its SSH tools within allowed pairs. Refuse MySQL, Podman edits, membership changes and unauthorized secrets. |
| Erin, Production operator | Launch a named command. With own replay disabled and no recording grant, see no casts even after launching it. |
| Sam, admin | Create a tool and grant access alone. Delete a finished recording without receiving replay rights. Find both operations in History. |

## Delivery plan for Claude

Each milestone includes API contracts, examples, documentation and tests for allowed and refused requests. Use disposable databases for integration tests. Only the user commits.

1. **Safety and YAML model.** Prepare the two safety fixes together for the user's first commit. Acquire exclusive gateway ownership before any recovery or cleanup. Test a second gateway on a different port and loss of ownership. Reject grants referencing missing parameters at runtime and reject edits that invalidate limits. Test renaming database to db. Then add schema versioning, stable scopes, immutable tool versions, recording rights and deletion. Verify the permission examples, moves, stale grants and filtered pagination.
2. **Admin for one person.** Implement all three modes, four screens, revision checks, history and YAML round trips. Prove one-account startup works, split Admin leaves a live terminal untouched, stale saves fail and direct calls cannot exceed UI rights.
3. **Simple setup.** Offer a setup command for a local CA, server and first admin certificates and the initial admin mapping. Preserve existing certificates. Test first sign-in and safe reruns.
4. **Zone editors.** Enable delegated editing only after enforcing account, host, secret and recording restrictions. Test cross-zone requests, broad grants, empty lists and Podman restrictions.

Defer second-person approvals, delegated Podman editing and an access simulator until needed. Resolve the scope of inheritance before finalizing milestone 1.
