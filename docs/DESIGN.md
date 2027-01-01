# Terminalia design

![Terminalia catappa L.jpg](Terminalia%20catappa%20L.jpg)

Status: first version built, 2026-12-22

Terminalia makes selected command-line tools available in a browser. A user authenticates with a client certificate, sees only the tools they are allowed to run, and gets a live terminal for each one. The original outline is in [Terminalia.pdf](../Terminalia.pdf).

## Scope

In scope:

- Run an approved command in a browser terminal built on [xterm.js](https://xtermjs.org), the terminal VS Code uses.
- Run it on the gateway host through pty4j, in a local Podman container, or on a remote host through Apache MINA SSHD.
- Authenticate every connection with mTLS and take the user's identity from the certificate.
- Authorize each launch by user, tool and command-line arguments.
- Record terminals and replay them for debugging.

Out of scope for the first version:

- A general-purpose login shell
- Password or SSO login
- Shared terminals with several people typing
- More than one gateway instance

## User flow

1. The user opens Terminalia. The browser presents their certificate, so there is no login form.
2. The start page lists the tools they have permission to run, from `GET /tools`, by [zone and system](#zones-and-systems).
3. They select a tool and fill in its parameters, if it has any.
4. Pressing Start opens a new browser tab and calls `POST /terminals`. The tab then goes to `/terminals/{id}` and attaches.
5. If the launch fails, the new tab closes and the start page shows the reason.

- **The tab is opened directly in the click handler**, before the API call returns. Browsers block tabs opened later as pop-ups.
- **The tab's URL names the terminal, not the tool.** Reloading it reconnects to the same process and never starts a second one.
- **Closing the tab detaches the terminal.** It ends after the grace period unless the user reopens it from the list of running terminals on the start page.

## Architecture

```mermaid
flowchart LR
    subgraph Browser
        UI[Tool picker] --- X[xterm.js]
    end
    subgraph Gateway[Spring Boot gateway]
        TLS[mTLS and identity] --> API[REST API, generated from OpenAPI]
        TLS --> WS[Terminal WebSocket]
        API --> POL[Policy engine]
        POL --> SM[Terminal manager]
        WS <--> SM
        SM --> REC[Recorder]
        SM <--> BE{{TerminalBackend}}
    end
    UI -- HTTPS --> TLS
    X -- WSS --> TLS
    BE <--> L[pty4j: local PTY]
    BE <--> P[Podman container on a local PTY]
    BE <--> S[MINA SSHD client: remote PTY]
    REC --> FS[(Recordings)]
```

REST handles everything that is request and response: listing tools, starting and ending terminals, fetching recordings. A WebSocket carries the terminal bytes, because OpenAPI does not describe a bidirectional stream.

All ways of running a command sit behind one interface, so terminals, policy and recording do not depend on where the process runs:

```java
interface TerminalBackend {
  TerminalProcess start(Launch launch) throws IOException; // may block
}

interface TerminalProcess {
  InputStream output();
  OutputStream input();
  void resize(int cols, int rows) throws IOException;
  int waitFor() throws InterruptedException;
  void hangUp();
  void kill();
  int remaining(); // how many of its processes still run
}
```

### Stack

| Part | Choice |
| --- | --- |
| Runtime | Java 17, Spring Boot 4, Spring MVC |
| Build | Gradle, Error Prone, NullAway |
| API generation | OpenAPI Generator, `spring` generator |
| Local PTY | pty4j |
| Remote PTY | Apache MINA SSHD client |
| Containers | Podman, rootless |
| Browser terminal | xterm.js with the fit addon, served by the gateway from WebJars: no CDN, no npm build |
| Database | MySQL or Percona from 8.0.21, or MariaDB from 10.2.6; standalone or on Galera |
| Database access | Vert.x MySQL client, with `flower-mysql-transactions` |
| Recordings | Files on disk, asciicast v2 |

**Netty version.** Vert.x 4.5 is built for Netty 4.1, but Spring Boot's dependency management raises it to 4.2. The gateway serves HTTP with Tomcat, so the build pins Netty to 4.1.

## API

[`api/openapi.yaml`](../api/openapi.yaml) is the source of truth. The Gradle build generates the interfaces and models from it, and generated code is not checked in.

| Method and path | Purpose |
| --- | --- |
| `GET /api/v1/me` | Current identity and roles |
| `GET /api/v1/tools` | Tools the caller may run, with their parameters |
| `POST /api/v1/tools/{id}/preview` | The command a launch would run, for tools that show it |
| `POST /api/v1/terminals` | Authorize and start a tool; returns its terminal |
| `GET /api/v1/terminals` | The caller's terminals |
| `GET /api/v1/terminals/{id}` | State and exit code |
| `DELETE /api/v1/terminals/{id}` | Terminate |
| `GET /api/v1/recordings` | Recordings the caller may replay, and whether they may download them. All for admins |
| `GET /api/v1/recordings/{id}` | One recording's state, size and duration |
| `GET /api/v1/recordings/{id}/content` | The recording, for replay |
| `GET /api/v1/recordings/{id}/download` | The recording, to keep as a file |
| `POST /api/v1/recordings/{id}/deletion` | Delete it, only for admins |
| `GET /api/v1/admin/people` | Everyone, with roles and admin status, and the revision. Only for admins |
| `GET /api/v1/admin/people/{id}` | What someone may launch and replay, and why, and the last change to them. Only for admins |
| `POST /api/v1/admin/people`, `PUT /api/v1/admin/people/{id}` | Add someone, or change their name, whether they're enabled, or their roles: against a revision, confirmed as the preview says. Only for admins, not read-only |
| `POST /api/v1/admin/people/preview`, `POST /api/v1/admin/people/{id}/preview` | What that would do. Writes nothing |

A client never sends a command string. It sends a tool ID and named parameters:

```json
{
  "toolId": "tail-app-log",
  "params": { "service": "billing", "lines": 200 },
  "size": { "cols": 120, "rows": 40 }
}
```

### CompletableFuture controllers

The generator's `async` option makes every method return `CompletableFuture<ResponseEntity<T>>`. Relevant generator options:

```yaml
generatorName: spring
configOptions:
  useSpringBoot4: "true"
  requestMappingMode: api_interface  # keeps the /api/v1 prefix
  async: "true"          # sets the response wrapper to CompletableFuture
  interfaceOnly: "true"  # we write the controllers
  useTags: "true"
```

`reactive` stays off: it wraps responses in Mono/Flux, which is a different programming model.

Rules for working with these methods:

1. **Always name an executor.** `supplyAsync(task)` without one runs on the shared common pool, where a slow SSH connection can starve unrelated work.
2. **Read the identity on the request thread.** Spring Security keeps it in a thread-local that does not follow a future. Controllers resolve the user first and pass it on as an explicit argument.
3. **Map errors in one place.** An exception handler unwraps `CompletionException` and returns `application/problem+json`.
4. **Set timeouts.** A client that disconnects does not cancel the future, so a terminal nobody attaches to is terminated.

Futures free the request thread, but do not make blocking work non-blocking. The Vert.x MySQL client is non-blocking. `Database` turns its results into `CompletableFuture`s that complete on the gateway's own bounded pool, never on a Vert.x event loop, so code that follows them may block. Tasks on that pool never wait for the database, because its answer needs a thread of the same pool. Starting a tool can block for long, so it has a pool of its own. Java 17 has no virtual threads, so each running terminal also has a thread for its output and one for its input. The per-user limit and a gateway-wide limit keep that number bounded.

### Terminal WebSocket

`wss://<host>/ws/terminals/{id}`

The handshake uses mTLS like any other request. The gateway checks that the user owns the terminal and that `Origin` is its own. Reconnecting uses the same URL.

- **Binary frames** carry raw terminal bytes in both directions. Bytes are not decoded in the gateway, since a UTF-8 character can be split across reads.
- **Text frames** carry JSON control messages: `resize` and `ack` from the client; `exit` and `inputRoom` from the server. `exit` has the state, and the exit code or the reason the terminal was ended, which the page shows.

**Flow control.** A command such as `yes` produces output faster than a browser can draw it. The client acknowledges bytes once xterm.js has processed them. The gateway stops reading the PTY when too many are outstanding, which in turn blocks the process.

Input is limited in the other direction, so a large paste is not lost if the tool reads slowly. At most 256 KB may be on its way to the tool, whichever connections it came from. A new connection is told how much of that is left with `{"type":"inputRoom","bytes":262144}`, and sends nothing before. Further `inputRoom` messages allow that much more, once input has been passed on: they do not say whose. The rest waits in the browser, which says so. If a connection is lost, input is never sent again by itself, because it could run a command twice. The page warns that some may be missing instead.

The gateway keeps at most 512 KB of unread input per terminal, plus the up to 16 KB it is writing, so about 50 MB for 100 terminals. Only a client that ignores `inputRoom` can reach that. It is disconnected with code `4429`. One limit remains: if an old connection is stuck just as it is told of new room, input from the one that replaced it can wait for up to about 20 seconds, until the web server gives up on the old one.

## Authentication

1. The gateway requires a client certificate in the TLS handshake and validates it against a dedicated client CA. Public CAs are not trusted for this.
2. The user is looked up from the certificate. Proposed key: a URI or email entry in the Subject Alternative Name, rather than parsing the CN.
3. An unknown or disabled user is rejected, even with a valid certificate.

Points that need care:

- **Revocation.** Use short-lived certificates. Disabling a user takes effect on their next request, and ends their running terminals within seconds. CRL and OCSP checks are not implemented.
- **TLS termination.** The first version terminates TLS in the gateway. If a proxy is added later, the gateway may accept a forwarded certificate only from that proxy over an authenticated connection; otherwise anyone could forge the header.
- **Cross-site requests.** Browsers attach client certificates automatically, much like cookies. The gateway therefore requires its own `Origin` on the WebSocket handshake and applies CSRF protection to state-changing requests.
- **Logout.** There is no login session: the certificate identifies the user on every request. A browser keeps using a selected certificate, so there is no dependable logout button. Idle timeouts cover this.

## Access control

A launch is denied unless a launch rule allows it.

- A **tool** is a program users may be allowed to run: its executable, arguments, parameters and where it runs.
- A **terminal** is one running instance of a tool, started by one user.
- A **role** says what its users are: `admin`, `reviewer` or `manageTerminals`. It allows no launch by itself.
- **Launch rules** are on [zones, systems](#zones-and-systems) and tools, under `launch`: a rule for all, one per role and one per user, by their certificate identity, each `allow` or `deny`.

```yaml
zones:
  applications:
    name: Applications
    launch: { roles: { rules: { support: allow } } }
tools:
  - id: restart-app
    zone: applications
    launch: { roles: { rules: { support: deny } } }
  - id: purge-reports
    launch: { all: deny, roles: { mode: replace, rules: { dba: allow } }, users: { mode: replace } }
```

Which rules reach a tool:

- **The nearest rule counts, for each role and user on their own**: the tool's, or else its system's, or else its zone's. So does the rule for all. A rule of a zone or system also applies to tools added later.
- **`mode: replace`** makes the roles', or users', rules start empty at that zone, system or tool, instead of with those inherited. Without rules of its own, none apply there. The default, `merge`, keeps what's inherited and adds its own.

Whether a person may launch it, from those rules, in this order:

1. **Their own rule decides**, Allow or Deny.
2. **Else their roles' rules**: if any allows it, it's allowed, as one Allow is enough; if they only deny, it's denied.
3. **Else the rule for all.**
4. **Else it's denied.**

A deny of a role is no ban: another role of theirs can allow the tool, and their own rule decides before both.

**A variant is a narrower right.** It is a tool of its own, with `variantOf` and `limits`, and runs exactly what its base runs with those parameters narrowed: an enum to some of its values, a number to a smaller range, a parameter that may otherwise be left out to one that must be given. It has its own launch rules and its own recordings, and needs no right to its base. Its base can't be a variant, and the import refuses limits that don't suit the base, or that narrow nothing.

```yaml
  - id: tail-app-log-support
    zone: applications
    system: logs
    variantOf: tail-app-log
    limits: { service: [billing, orders], lines: { max: 1000 } }
    launch: { all: deny, roles: { mode: replace, rules: { support: allow } }, users: { mode: replace } }
```

- **A variant the database has otherwise than the import would leave it can't be used**, whatever its rules say: one without limits, or limits that don't suit its base; one stored without its base, or whose base is retired, unreadable or a variant itself; and one that doesn't run what its base runs. The gateway, People and the import's report all go by this, and its recordings are seen by nobody. An import repairs it, unless the stored base itself has changed, which it refuses: what a tool is a variant of never changes.

The start page, the preview, the launch, the recordings and the People page all decide this with the same code: `LaunchRules` for the rules, and `Launchability` for whether a tool can be used at all.

### Admins

**Admins** can [delete recordings](#deleting-recordings) and add and change people and roles in the browser, and will manage tools there too. Being an admin gives no right to launch tools, to see or end others' terminals, or to replay or download recordings. Those need a role, as for everyone else.

- **A role with `admin: true` makes its users admins.** It is looked up with every request, like all rights, so a change counts at once. The import names the roles that begin or stop to do this, and so does the audit log.
- **The settings can name one more admin**, `terminalia.identity.admin`, as in their certificate. They can always sign in and are always an admin, even if an import has left them out, disabled them or deleted their role. So there is a way back after a mistake.
- **The import needs the same setting.** It adds that user if the file does not have them, without any roles, and refuses a file that disables them. The gateway writes users only when an admin saves them in the browser: if this one is not in the database yet, it says so in its log at the start.
- **An identity cannot begin or end with a space**, neither in the settings nor in the file, and has at most 512 characters. The database ignores spaces at the end, so another user could otherwise take the place of this admin.
- **To remove this admin, change the setting and restart the gateway.** Disabling the user in the file is not enough.
- **The Admin pages are for admins only, checked on the server.** Every `/api/v1/admin` request first looks at whether the caller is an admin, as their certificate's user is read again for each request, and answers 403 otherwise, whatever it asks for, so that nobody else learns even whether someone exists. Revoking admin refuses the very next request. The page at `/admin` is only a page; the start page links to it only for admins. When it gets a 403, it takes away what it showed.
- **People shows what someone may do and why, from the same rules as the gateway.** `EffectiveAccess` reads the configuration as the export does, one revision, and decides with `LaunchRules` and `Launchability`, which the gateway's own checks go through. It lists every tool that can be launched now; retired ones, and those in a retired place, are left out. For each: whether the person may launch it; the tier that decided, their own rule, their roles' or the rule for all, and the rules of that tier that did, with the zone, system or tool that has each and whether it's inherited; apart from those, the rules that reach them but were overridden, such as their roles' when their own decides, a role's Deny that another's Allow wins over, or the rule for all; when the rules deny it, the kind of denial: `EXPLICIT`, by a Deny on the tool itself, `INHERITED`, from its system or zone, `ALL`, by the rule for all, or `DEFAULT`, as no rule is for them; for a variant, its base and limits, decided by its own rules whatever its base's say; and why nobody may launch it, whatever the rules say, such as a damaged variant, with no denial made up for one its rules allow. The page lists what they may launch first, then what their own rules or their roles' deny, and folds what only the rule for all or no rule keeps from them under **Not for them**. Their kind, user, reviewer or admin, with the role that makes it, decides which recordings of those tools they see. Admin and Manage terminals are shown apart, and so is the recovery admin, with why. Never a definition, and never limits of a parameter that is sensitive or no longer there.
- **A save in the browser changes one thing, against the revision the admin saw.** Every Admin page saves through `AdminWriter`. In one transaction it locks the configuration row; checks again, from the configuration as it is then, that the caller is an admin who may sign in, before it says anything of the revision; refuses with 409 and the current revision if that isn't the one the caller gave, number and UUID; applies only the change to the snapshot and validates the result as the import would; and writes nothing if nothing changes. Otherwise it writes the rows that change, the new revision with the caller as its author, the history, and an audit entry `CONFIGURE`, together: if the audit entry can't be written, nothing is. The first such save sets `admin_edited` for good, so a file without a revision is refused from then on. A retry checks all of it again against what the caller gave.
- **What a save does is shown first, and confirmed where it matters.** A preview works out the same, writing nothing: who becomes an admin or stops being one, the caller included; who can no longer sign in, and how many of their terminals are running; and how many of others' recordings someone may replay or download and couldn't, counted as the import counts them. Becoming an admin, being disabled and newly visible recordings have to be confirmed. The save works it out again, after the lock: if it needs a confirmation that wasn't given, or more recordings than were confirmed, it's refused with 409 `confirmation_needed` and what it does now. Losing admin rights, also one's own, is only warned of. Refusals of a non-admin's save, or of any save when read-only, are logged as `DENIED` on their own, so that a log that can't be written still refuses; conflicts, invalid changes and confirmations aren't logged.
- **People are added with their certificate identity, which then stays.** One that someone has, also if disabled, is refused with 409 `identity_taken`. What a change leaves out stays as it is: renaming the admin the settings name leaves their stored flag alone, and they can be disabled here only if they are already. No save may leave nobody who administers Terminalia: an admin who may sign in, or the admin the settings name, with a user of exactly that identity. Disabling someone ends their terminals, as the gateway checks every few seconds; taking away what they may launch leaves those running.
- **Roles are added with an ID that then stays, and removed as an import removes them.** One that exists is refused with 409 `role_taken`. Their description, Admin, Reviewer and Manage all terminals change in the browser, and the page shows the kind they make; what they may launch changes on Rules. Removing a role deletes its memberships and its launch rules, also those kept for retired scopes, and needs `confirmed.removal`, which the server checks. Its preview lists what goes and, for each member, what changes for them, measured against their other roles and their own rules: admin, Manage all terminals, their kind before and after, and each tool they can no longer launch, or may launch now, as a Deny of the role goes, with why. Who gains or loses Manage all terminals is shown with every save, not confirmed; who may see others' recordings and couldn't has to be confirmed, with how many. The People, Roles and Rules pages share one editor, so all three behave the same on conflicts, stale previews and saves on their way.
- **Rules shows and saves one zone's, system's or tool's launch rules.** `GET /api/v1/admin/rules` has the zones with their systems and tools, each marked when it has rules of its own, damaged ones or is retired, and the revision. `GET /api/v1/admin/rules/zones/{zone}`, `…/zones/{zone}/systems/{system}` and `…/tools/{tool}` have, at one revision, from `RuleView`:
  - its own block: the rule for all, and for roles and users the mode, Merge or Replace, and one rule per role or person, by ID, name and identity;
  - what it inherits, its parent's effective rules, and what reaches it, its own on top of those, each with the zone, system or tool it's from;
  - for a tool, everyone who may sign in with their verdict, as People explains it, the admin the settings name included even if disabled; for a zone or system, the tools below, each with how many may launch it;
  - its own rules with no effect today: removing the rule, or merging instead of replacing, changes no one's launch outcome on any tool below, whether they may launch it, the tool being usable included. They're marked, never removed. A rule for someone who can't sign in is marked as for someone disabled instead, as it counts once they can;
  - damaged rules, marked with what's wrong and how the gateway reads them, without the stored value: a decision it can't read denies, a replace flag other than 0 or 1 replaces, and a rule for a role or user that isn't stored matches nobody. `damagedAbove` names the zones and systems further out that have damaged rules, not the rules themselves, which are marked there.

  A `PUT` to the same path sends the scope's whole block, against the revision. Leaving out the rule for all means it's inherited. Both tiers, roles and users, have to be given, each with its mode and its rules, as an empty list for none: a tier or a list that's left out or null, or a rule that's null, is refused, never read as none. Decisions and modes are strings, checked by `RuleEdit`, so that a malformed one is refused with what's wrong. A role or person that isn't there, a duplicate, or a retired scope, or one in something retired, is refused, as the import would: the rules kept for retired scopes change only by import, or go when their role is removed, as removing a role deletes its rules on retired scopes too. `POST …/preview` works it out, writing nothing. A save writes only that scope's three columns of `scopes` and replaces its rows in `launch_role_rules` and `launch_user_rules`, with the privileges the README names. A block that inherits everything removes the scope's rules; an empty replacement is kept, and exports and imports as saved. The audit summary names the scope and what changed, such as "Changed launch rules of system a/a3 in the browser: roles support allow → deny"; the history has a damaged decision or mode only as changed, never as stored.
- **What a rules save does is shown first.** Its preview has, as every save's, each person's gains and losses on every tool below, and newly visible recordings of others, to be confirmed. A block with damaged rules replaces or removes each of them, as it replaces the whole block: the preview lists each, with what's wrong and what it becomes, and the save needs `confirmed.damaged`. A damaged rule of another scope stays as stored. For a tool below where the rule for all becomes Allow, the preview says whom it newly lets launch it, who already could, and who stays kept out, by a Deny of theirs or of their roles, by name.
- **The Rules page edits a draft of the whole block.** Each role or person a rule can be added for is one that exists. Removing a rule in a merged tier shows what it then inherits. The three ways to remove differ, and the page says which: Replace back to Merge keeps the scope's own rules, **Inherit this tier** drops them and the mode, and deleting the last rule of a replacement leaves an empty replacement, which allows nothing through that tier while the other tiers still can. **Replace, keeping what's inherited** copies what reaches the tier as the scope's own, its own rules first, and says that later changes further out no longer reach it there. After a 409 it reads the scope and the tree again, keeps the draft, says what changed in the block, and needs a new preview; it never saves by itself. An open editor stays, with its draft, while other scopes are shown. Retired scopes, and everything when read-only, have no Edit. Each tool on People's Access links to its rules, as the Roles editor does to Rules.
- **The page sends only what the admin changed.** A field changed back counts as unchanged, and roles go as the person's current ones with those ticked or unticked added or taken away, so a change made meanwhile by someone else isn't undone. Only the answer to the latest preview counts, and changing anything takes back what was confirmed. While a save is on its way nothing can be changed. After a 409 it reads the person and the roles again, at one revision, keeps what was typed and asks for a new preview; it never saves by itself.
- **`terminalia.admin.read-only=true` refuses every save with 403**, whatever the database account may do, and previews too. The pages say so and show nothing to change. Looking, the import, terminals and deleting recordings work as before, also with an account that may only read the configuration: see the README. It changes nothing stored, so `admin_edited` stays as it is.

Tools and roles are stored in the database. An administrator loads them from a YAML file with an import command, which validates the file and applies it in one transaction; people, roles and launch rules can also be changed in the Admin pages. Every file has `format: 3` among its top-level keys. The format:

```yaml
format: 3

roles:
  support: {}
  dba: {}

zones:
  applications:
    name: Applications
    launch: { roles: { rules: { support: allow } } }

tools:
  - id: tail-app-log
    zone: applications
    backend: local
    runAs: logs-reader
    executable: /usr/bin/tail
    args: ["-n", "{lines}", "-F", "/var/log/apps/{service}.log"]
    params:
      lines:   { type: integer, min: 1, max: 10000, default: 100 }
      service: { type: enum, values: [billing, orders, auth] }
    launch: { roles: { rules: { support: deny } } }

  - id: tail-app-log-support
    zone: applications
    variantOf: tail-app-log
    limits: { service: [billing, orders] }
    launch: { roles: { rules: { support: allow } } }

  - id: db-console
    backend: ssh
    host: db-1.internal
    remoteUser: dbread
    executable: /usr/bin/psql
    args: ["--dbname", "{database}"]
    params:
      database: { type: enum, values: [orders, reporting] }
    launch: { roles: { rules: { dba: allow } } }

  - id: queue-status
    zone: applications
    name: Queue status
    runAs: queue-reader
    executable: /usr/local/bin/queue-status
    env: { QUEUE_TOKEN: "{secret:queue-token}" }
```

What every launch must meet:

- The executable is an absolute path, and arguments are passed as an array. No shell is involved locally.
- Every parameter is typed. Free text must match a full-string pattern, and cannot start with `-` unless the tool allows it; otherwise a value could become an option.
- A placeholder expands within one argument and never splits into several.
- A variant's limit that does not suit its base, such as one on a parameter the base no longer has, allows nothing. The import refuses it. If the database has one, the variant can't be used at all, and the gateway's log says why.
- What a variant limits can't be left out: the program's own default might be more than the variant allows.
- The environment is built from an allowlist. The gateway's own environment is not inherited.
- Access is checked at launch. The resolved command and tool version are stored with the terminal.
- Changing a tool, a launch rule or a role affects new launches only. Running terminals continue, also without the right to start them, unless an administrator ends them or the user is disabled.

**The allowlist controls what starts, not what the tool does next.** Many interactive programs can open a shell: `vim`, `less`, `psql` (`\!`) and others. In the example above, `db-console` effectively grants a shell as `dbread`. The real boundary is the operating-system account the tool runs as, so each tool needs a low-privilege `runAs` user and, where practical, a sandbox. Adding a tool should include a check for shell escapes.

**A mistake in the file must not allow more than was meant**, so the import takes nothing for something it isn't:

- A setting that is left out has its default. One that is there without a value, such as `enabled:` or `pattern: null`, is refused, also in a list. The import names each place.
- `""`, `false` and `0` are values, and allowed wherever they make sense.
- Only a role, a zone or a system may have nothing after its ID, as in `viewer:`.
- `"false"` is not `false`, and 1.5 is not a whole number. That goes for defaults and limits too, by the type of their parameter. Where text is needed, a number can be written without quotes, as in `PORT: 8080`, and stays as it is written: `1.50` is not `1.5`.
- Unknown and repeated keys are refused, as are a second document in the same file and a file without any settings.
- Anchors, aliases and tags (`&a`, `*a`, `!!str`) are not supported, and refused. Text that starts with one of these characters needs quotes.

**Write access to the tool tables amounts to running commands on the gateway.** Only the import command's database account can change them; the gateway's own account can only read them. The privileged launcher also keeps its own list of permitted `runAs` accounts on the host, so a changed row cannot select `root`.

### Rights to recordings

What someone may see goes by what they may launch now, and by their kind: user, reviewer or admin, the highest of their roles'.

- **A user sees their own recordings of the tools they may launch now.** A role with `reviewer: true` makes its users reviewers, who see everyone's recordings of those tools. An admin does too, whatever `reviewer` says: that flag says what's left if `admin` is taken away. Seeing a recording means replaying and downloading it.
- **A recording goes by its tool**, wherever the tool was when it was launched. A variant's recordings are its own, not its base's.
- **Rights are for past recordings too.** A change counts from the next request. Without the right to launch a tool now, nobody sees its recordings: the same for a tool that is retired or can't be used.
- **A recording that the user may not see does not exist for them.** Only admins see that it is there, to delete it. It is not in the list, also not as a gap in a page, and asking for it by ID gives 404, as for an ID that was never used. The response for a terminal leaves out its ID. The audit log has the attempt.
- **Each recording comes with its `actions`**, which the pages use to offer *Replay* and *Download*. The gateway checks again with every request.
- **A list is as fast with a long history as with a short one.** Its query has the tools the user may launch as conditions, and not each place there is in the history. The gateway first looks through the 2,000 newest recordings, which is enough for users who may see much. If that does not fill the page, it asks again, separately for the user's own recordings and for others', through the indexes for users and tools. The queries name these, as with a wrong one the database reads the whole history. What remains slower is a page of recordings that are many but all older than those 2,000, as they are sorted first.
- **Filters never decide about rights.** Whether a recording is the user's own is decided in the query, by the owner stored with it, and not by the `userId` that the request asks for.
- The owner, tool and path are stored with the recording and with its terminal. If they do not agree, nobody can see the recording.

### Deleting recordings

Admins can delete any recording that is finished, with *Delete* on the start page.

- **They see all recordings in the list**, with the tool, the owner and the time, so that they can find the right one. To replay or download one, they need a role, like everyone else.
- **If the tool had to be recorded when it was launched, a reason is needed.** It must have at least a letter or digit, as there are many characters nobody can see. It goes to the audit log, with the admin, in the same transaction as the deletion. Changing the tool later makes no difference.
- **From that moment on, nobody can replay or download it.** The gateway deletes the file at once. If that fails, or the disk is away, it tries again with the hourly clean-up, also after a restart. Until then the start page says so.
- **The entry stays in the list until it would have expired**, as *Deleted by Sam*, for everyone who could see it.
- What is still being recorded cannot be deleted, but what cannot be read can.
- **Refused attempts are audited too**, with why: no permission, no reason, still being recorded, or already deleted.
- Deleting does not reach copies that were downloaded, backups, or replays that are open.

### Zones and systems

A **zone**, such as ClickHouse, is a team's area, and a **system** in it, such as Recovery, groups tools. A tool names its zone and system by ID, and both are defined under `zones` in the import file. Without a zone, a tool is in `general`, which always exists. The start page has a tab for each zone, with its systems as sections that open, and below them the tools that have no system, like folders and files. Zones and systems are in alphabetical order, and the tools in a system in the order `GET /tools` gives them. If all of a user's tools are directly in `general`, they get a plain list.

- **Launch rules of a zone or system are for everything in it**, see [Access control](#access-control). A tool's ID is unique everywhere.
- **IDs stay, names can change.** Zones, and the systems in one, must have different names, because users only see those.
- **A tool can move within its zone, but not to another one.** The import refuses that, also for a tool that is retired. To transfer a tool, give it a new ID there and leave the old one out.
- **All tools in a zone must have `recording: required`**, unless the zone has `recordingOptional: true`. This is checked at launch too: a tool that breaks the rule in the database cannot be used.
- **The page makes the groups** from the tools the user may run, so its tabs and sections have only groups the user has something in.
- **Terminals and recordings keep the path of their launch**, as `ClickHouse → Recovery → Verify backup`, with the names of that time. It stays the same if the tool moves, is renamed or is retired. The arrow beside it goes to the tool where it is now, and is disabled if the user may not run it.
- **What is no longer in the file is retired, not deleted**: zones, systems and tools. If the same ID comes back, it is the same zone, system or tool again, and a tool's versions continue. The import's summary says what was retired and what came back.
- **A tool in a retired system or zone cannot be launched**, even if the tool itself is not retired. An import never leaves it so, but the database may. The gateway, People and the import's report all go by this, and by whether the tool's row is in its own scope. Recordings made there stay as they were.
- **What is retired keeps its launch rules.** If it comes back, the file's rules count again. The import names each kept rule that the file no longer has, as what's inherited then counts instead. Its summary goes to the audit log too, cut off after 60,000 characters. A role that is not in the file is deleted, with its launch rules: another one with the same ID starts with only what the file says.
- **Tabs and sections only hide what's in them**, so what a user has entered stays until they leave the page. None of it is kept in the browser's storage.

## Arguments

A tool's arguments and its parameters are defined separately. A parameter has a type, and is what the form asks for. An argument says where that value goes on the command line. Arguments always keep the order of the definition.

| In `args` | Becomes |
| --- | --- |
| `install`, `"/logs/{service}.log"` | That text, with parameters and secrets put in. It is always there |
| `{ constant: install }` | The same, without parameters |
| `{ param: package }` | The value |
| `{ option: --lines, param: lines }` | Two arguments, `--lines` and `100` |
| `{ option: --lines, param: lines, joined: true }` | One argument, `--lines=100` |
| `{ flag: --fix, param: fix }` | `--fix` if the parameter is true, otherwise nothing |

**Types** are `string`, `integer`, `number`, `boolean` and `enum`. Integers and numbers need `min` and `max`. Numbers are always written without an exponent or zeros at the end, such as `0.5`. They are never rounded: one with more than 15 digits, which browsers can't keep, is refused, both in the file and in requests.

**Suggestions**, such as `suggestions: [main, develop]`, are for strings and numbers. The form offers them in a list, but anything else that the parameter accepts can be typed too. For a fixed list of values, use `enum`.

**Optional parameters** have a checkbox beside them in the form. Without it, the whole argument is left out, with its option's name, and its value is cleared. Checking it again brings back the default. A flag needs no second checkbox: `false` already leaves it out, so the import refuses an optional one. An optional parameter can't be used in plain text, which is always there.

Only options can be optional. An argument without a name, `{ param: package }`, is always required: if it were left out, the program would take the next one for it.

| Request | Result |
| --- | --- |
| Doesn't name the parameter | Its default. An optional one is left out, unless it has `included: true` |
| `null` | An optional parameter is left out. Others have their default |
| `""`, `0`, `false` | That value. It is never the same as leaving it out |
| The same name twice | Refused |

`included` says whether the form starts with the checkbox checked. It is false unless set, whether or not there is a default.

**Limits.** If a role limits an optional parameter, a launch under it must include that parameter. Limits work on flags too: `dryRun: [true]` allows only launches with `--dry-run`. As always, one role must allow the whole launch.

**The form** is folded under each tool. The line that's left shows the chosen values, but never sensitive ones. It opens by itself if something in it is missing or refused.

**Showing the command.** With `showCommand: true`, the form follows the order of the command, shows the executable and the constants, and has a preview. Without it, which is the default, users see only the parameters. `hidden: true` keeps single arguments out of both; the preview then says that some aren't shown. A secret is shown as `****`, such as `--password=****`, but a password written directly in the file is shown as it is. Hiding an argument doesn't hide its parameter, or what the program itself prints.

The gateway builds the preview with the code that builds the real command, so they can't differ. A preview never reads secrets, and the browser sends `****` instead of sensitive values.

## Secrets

Some tools need a password or token that their users must not see.

- **A tool refers to a secret by name**, as `{secret:name}` in `env` or `args`. The value is a file in `terminalia.secrets.directory` that only the gateway's account can read. It is never in the import file, the database or the API.
- **A value a user types is never expanded**, so typing `{secret:name}` into a parameter gives just that text.
- **Values are masked** as `****` in what a tool prints, before the browser, the reconnect buffer or the recording gets it. They are also masked in the stored command, the audit log and error messages. The same goes for parameters marked `sensitive`. What masking can miss is listed below.
- **Prefer `env` to `args`.** Every account on a host can read other processes' arguments, for example with `ps`. Podman gets only the variable's name as an argument.

**Masking hides values from view; it is not a security boundary.** It finds a value only if the tool prints exactly its characters, in one go. A value gets through when it is:

- **printed in parts with a pause between them.** Output that may be the start of a value is held back for 20 ms, then shown. Holding it longer would make typing feel slow.
- **interrupted by anything else**, such as a line break, a colour code or a cursor movement.
- **encoded, reversed or otherwise changed**, which a user can do in any tool that runs other programs.

A tool that gets a secret is therefore trusted not to reveal it. Give one only to tools whose users cannot make them print it, and give the account behind it as few rights as possible. Where a tool can work without the secret in its own process, prefer that.

These rules avoid leaks through the masking itself:

- **Sensitive values need at least 8 characters**, both secrets and what users type into `sensitive` parameters. Shorter ones are refused: they would turn up in ordinary output, and masking them there would tell what they are.
- **A `sensitive` parameter is a string without a default, and limits cannot list its values.** The browser gets defaults and lists of values, to build the form. The import refuses such tools, and one that is already in the database is not offered or run until it is corrected; the gateway's log says why. A role with such a limit does not allow the tool, but others still do.
- **What is held back never depends on the output**, so timing does not reveal whether the start of a secret was typed.

Passing `env` on needs support from what runs the tool:

- **Local and Podman tools under another account:** the `sudo` rule needs the `SETENV` tag.
- **SSH:** the remote `sshd` needs the variable in `AcceptEnv`, and silently ignores it otherwise.

## Running commands

### Local: pty4j

pty4j starts processes under the gateway's own account, which must not be `root`. A launcher switches to the tool's `runAs` account. By default it is `sudo -n -u {runAs} --preserve-env={env} --`, and the `sudoers` file must allow exactly the tools' executables, and `/bin/kill` for ending them. Tools do not inherit the gateway's environment.

### Containers: Podman

A tool can run in a rootless Podman container on the gateway host, attached to a local PTY.

**The gateway cannot pull images.** It only runs images that an administrator has installed for the `runAs` account:

- Before each launch it checks that the image exists locally, and refuses the launch if not.
- Every run uses `--pull=never`, and the gateway has no code that pulls.
- An image must be a plain name. Forms that could fetch one, such as `docker://`, are refused at import.

By default a container has no network, no capabilities, a read-only root file system and a writable `/tmp`. A tool can name a network, mounts (read-only unless stated), and memory and process limits. The host's network is not allowed. Containers are removed when they end, and leftovers from a crash are removed at startup.

*Status: a prototype. The command it builds is tested, but it has not yet run against Podman itself. Rootless Podman under another account also needs `loginctl enable-linger` for that account.*

### Remote: MINA SSHD

The gateway opens an SSH channel with a PTY and runs the command there. Host keys are pinned, and unknown hosts are refused.

**Quoting.** SSH sends a command as a single string, which the remote user's shell normally interprets. The argument array is therefore lost in transit. Each argument must be strictly quoted, or the remote side must use a forced command that validates its input.

**Credentials.** The user's certificate cannot be reused for SSH: mTLS proves the user holds the private key, but never gives it to the gateway. The outline also notes that MINA SSHD has no PKCS#11 support, which affects keys held in an HSM or smart card.

| Option | Benefit | Cost |
| --- | --- | --- |
| Gateway key per remote account | Simple | Long-lived key on the gateway; remote logs show only the gateway |
| Short-lived SSH certificates | Brief exposure; the user's name can appear in remote logs | Needs an SSH CA and host configuration |
| OpenSSH client run under pty4j | OpenSSH supports PKCS#11 | A second remote path; harder error handling |

The first option is built: `terminalia.ssh.key-directory` holds one key per remote account, named `user@host`. Restrict each key on the remote host. Short-lived certificates are the next step. Use the OpenSSH option only if hardware-held keys are required.

## Terminal lifecycle

A terminal is one running tool and its PTY. It has an ID because one user can run several at once, and must be able to reconnect to a specific one.

```mermaid
stateDiagram-v2
    [*] --> STARTING: launch authorized
    STARTING --> RUNNING: process started
    STARTING --> FAILED: start error
    STARTING --> TERMINATED: cancelled
    RUNNING --> DETACHED: browser disconnects
    DETACHED --> RUNNING: reattach
    RUNNING --> EXITED: process exits
    DETACHED --> EXITED: process exits
    RUNNING --> TERMINATED: user, admin or time limit
    DETACHED --> TERMINATED: grace period ends
    FAILED --> [*]
    EXITED --> [*]
    TERMINATED --> [*]
```

- **A terminal can be ended while it is starting**, by its user, an administrator, disabling the user, or stopping the gateway. One that waits for its turn never starts. One that is starting is aborted, for example by closing the SSH connection. If the tool starts nevertheless, it is ended at once. The request that launched it gets a `409`.
- A start that is being aborted still counts towards the limits until it has stopped, so repeated launches cannot use up all threads.
- A new terminal is detached until its first WebSocket connects.
- A disconnected terminal survives for 2 minutes. A bounded buffer of recent output is replayed on reattach.
- Only the owner can attach, and only one connection is active at a time.
- Default limits, the same for all tools: 15 minutes idle, 8 hours total, 5 terminals per user.
- Termination sends `SIGHUP`, then `SIGKILL` after 5 seconds, to the tool and all processes it started. If something still runs then, killing is tried again, less and less often.
- **A terminal owns every process its tool starts.** Putting a process in the background, detaching it from the terminal or making it ignore hangups, as `nohup` does, does not let it outlive the terminal. Work that must continue needs a service or job that is managed separately.
- **Once a terminal is being ended, it takes no more input**, and is shown as ending. The tool gets `SIGHUP`, also if the gateway itself was started so that it ignores it, as with `nohup`. If it is still there after the kill delay, 5 seconds by default, it gets `SIGKILL`.
- **A terminal ends only once everything the tool started has ended.** If the tool ends by itself and leaves processes running, they get 1 second to finish, then the same `SIGHUP` and `SIGKILL`. The terminal still ends with the tool's exit code. If they cannot be killed within another 10 seconds, the gateway gives up: the terminal ends, and the log and the audit entry say how many are left.
- Once no process is left, the rest of the output is read before the terminal ends. A browser that does not acknowledge it can hold that up for 5 seconds. Then it is disconnected, and the rest goes to the recording and the reconnect buffer. It can connect again.
- If the output does not end although the tool has, the gateway closes it: after 1 silent second if processes are known to be left, otherwise after 30, and in any case after 60 seconds in all. If output was still arriving, the recording is `INCOMPLETE`.
- **With cgroups, nothing a tool starts can go unnoticed**, and the kernel kills all of it at once, whatever account it runs as. That needs a cgroup that belongs to the gateway: `Delegate=yes` in its systemd unit. `terminalia.local.require-cgroups` makes the gateway refuse to start without. There are two limits: a tool that runs as the gateway's own account can leave its cgroup, and so can one whose launcher moves it, as `pam_systemd` in sudo's PAM configuration may.
- Without cgroups, the gateway looks every second for processes below the tool, and in the sessions it began. A process that detaches itself completely within that second is missed, and keeps running.
- Over SSH, closing the channel makes the remote server send `SIGHUP`; there is no way to force a remote process to end.
- A tool that has just ended keeps its last output for the same 2 minutes, so a quick one can still be read.
- **An end that cannot be saved is kept in memory and tried again** until the database takes it, waiting longer after each failure, up to 30 seconds. Its audit entry is saved with it, exactly once, with the time it really ended. If only saving fails, but the database can be read, the gateway meanwhile shows the end from memory. The state of recordings is kept and saved in the same way, but not shown from memory: a recording counts as still being recorded, and cannot be replayed, until its state is saved.
- Up to 4 such changes are tried at once, so one that takes long does not hold up the others. If all 4 take long, the others wait for longer than their 30 seconds.
- **A silent database connection is closed.** If nothing is sent or received on it for 20 seconds (`terminalia.database.response-timeout`), the operation waiting for it fails. An operation that keeps exchanging data may take longer.
- If the connection is lost during a launch's commit, the gateway may not know whether the launch was saved. It then does not start the tool. Every 5 minutes, and soon after such a launch, it marks terminals `FAILED` that are in the database but that it does not have.
- Stopping the gateway waits up to 5 seconds for what is not saved yet. If the database is still away, or the gateway crashes, those ends and their audit entries are lost, as they are only in memory. When stopping, the log names them. The next start marks these terminals terminated and audits that.
- **Only one gateway can use a database**, because each ends the terminals there that it does not have. It claims the database when it starts, renews the claim every 5 seconds, and gives it back when it stops. A second gateway refuses to start. If the first one crashed, its claim expires after 90 seconds.
- **A gateway that cannot renew its claim for 60 seconds ends its terminals and exits.** It goes by its own clock, as it cannot see whether another has taken over. So terminals survive a database outage of up to about a minute. If ending them takes more than 20 seconds, the gateway stops at once, as in a crash.
- Two limits remain. A local tool that ignores `SIGHUP` can outlive a gateway that stopped at once. And a gateway that was paused itself, because its machine was suspended or its JVM stood still, notices only afterwards that its claim is lost: until then, two gateways can overlap.
- Terminals do not survive a gateway restart. Stopping the gateway asks them to end, and after 5 seconds kills those that are left, including a tool that only finishes starting then. After a crash, the next start marks them terminated and audits that; the kernel hangs up their PTYs when the gateway dies.

## Recording and replay

Terminals are recorded in [asciicast v2](https://docs.asciinema.org/manual/asciicast/v2/): a JSON header followed by one timestamped event per line. It is easy to stream to disk, and existing asciinema tools can play it. The web UI opens a recording at its end, as what the tool left on the screen is what most people look for, and *Play* starts from the beginning. It replays recordings through xterm.js with pause, seek and speed controls, and steps to the next or previous change, which skip the time when nothing happens. It plays forward and backward. Fast forward and fast backward shorten every pause, to 0.1 seconds or what the user sets. A terminal cannot undo output, so going back draws the recording again from its start.

- Output and resize events are recorded. **Input is not recorded**, because it would capture passwords that are never shown on screen.
- Output can also contain secrets. Recordings are encrypted with AES-256-GCM and expire after 30 days by default. [Roles](#rights-to-recordings) decide who can replay them. Each view is audited, also a refused one.
- Replay shows what appeared on the terminal. It does not run the command again.
- **A downloaded recording has none of this protection.** It is not encrypted, does not expire, and anyone who has the file can play it. So a role can allow replays without downloads, and downloading is audited separately from viewing. This controls the feature, not the data: whoever can view a recording has it in their browser, and could save it by other means.
- A recording is downloaded as an asciicast file (`.cast`), or as a web page (`.html`) that has the recording, the player and xterm.js in it. The browser puts that page together. It works without the gateway and connects to nothing: its content security policy forbids it.
- The player, also the downloaded one, opens `.cast` files from the user's disk. They are not uploaded. *Open cast* on the start page does so in a new tab, for every user, and the gateway is not involved. The player can be saved there as a web page without a recording. **Recordings are untrusted input**, as a tool can print anything: the page has its recording in Base64, so nothing in it can become HTML or a script. That makes it a third larger.
- Opened files that do not have the end marker described below are shown with a note that their end may be missing.
- Each tool sets `recording`: `required` (the default), `best_effort` or `off`. If recording cannot start, a `required` tool is not started, and a `best_effort` one runs without. If it fails later, a `required` one is ended, and a `best_effort` one goes on.
- **The terminal page says *Not recorded* if a session is not**, also to users who may not replay recordings. The API has that as `recorded`, which stays known after the recording has expired. Starting a `best_effort` tool without a recording is audited.

**A recording is shown as complete only if it was finished without an error.** It has one of these states:

| State | Meaning |
| --- | --- |
| `RECORDING` | The terminal has not ended |
| `COMPLETE` | All output the gateway received from the tool is on disk |
| `INCOMPLETE` | It can be replayed, but its end is missing: writing failed, output was cut off, or the gateway stopped unexpectedly |
| `FAILED` | There is nothing to replay |
| `UNREADABLE` | A crash interrupted it, and its file cannot be read now, so what it has is not known |

- After the first failed write, nothing more is written, so a recording never has a gap in the middle.
- Once the tool has ended, the gateway waits until all output is on disk. Only then does it write an end marker, an empty output event, and waits for that too. If any of this fails, the recording is `INCOMPLETE`, and a terminal whose recording is `required` ends as `RECORDING_FAILED` even if its tool finished normally.
- After a crash, the gateway reads the files of unfinished recordings: with the end marker they are `COMPLETE`, otherwise `INCOMPLETE`. The marker alone decides, because it proves that everything before it had reached the disk. That holds even if saving the marker itself had seemed to fail. Up to about a second of output before the crash can be missing, or more if the whole machine went down.
- The database stores how much of the file can be replayed, and replay reads exactly that. The gateway never changes a file to repair it.
- If a file is missing, cannot be opened or cannot be decrypted at all, the recording is `UNREADABLE` rather than `FAILED`: the disk may not be mounted, or the key may be wrong. Every start of the gateway tries these again. They expire like all others.
- The gateway cannot tell a lost connection to a tool from the end of its output in every case, so `COMPLETE` does not prove that the tool printed nothing more.

## Audit

The audit log is separate from recordings and append-only. It covers sign-in failures, allowed and denied launches, attach and detach, termination, exit codes, recordings that could not start, recording views, downloads and deletions, also refused ones, and imports of tools and roles. Each entry includes the user, certificate serial number, source address, tool and resolved arguments. Parameters marked `sensitive` are masked.

## Data model

The database holds users, roles, zones, systems, tools and their launch rules, terminals, recording metadata and the audit log, and which gateway is using it. Recording contents stay on disk.

```mermaid
erDiagram
    users ||--o{ user_roles : has
    roles ||--o{ user_roles : "given to"
    roles ||--o{ launch_role_rules : "decides in"
    users ||--o{ launch_user_rules : "decides in"
    scopes |o--o{ scopes : contains
    scopes ||--o| tools : "is"
    scopes ||--o{ terminals : "launched from"
    scopes ||--o{ launch_role_rules : has
    scopes ||--o{ launch_user_rules : has
    tools |o--o{ tools : "is the base of"
    tools ||--o{ terminals : "launched as"
    tool_versions ||--o| tools : "is now"
    tool_versions ||--o{ terminals : "launched with"
    configuration_revisions ||--|{ configuration_changes : "changed"
    users ||--o{ configuration_revisions : "changed by"
    users ||--o{ terminals : runs
    users ||--o{ recordings : "recorded from"
    terminals ||--o| recordings : "recorded as"
    users |o--o{ audit_events : "acts in"
    terminals |o--o{ audit_events : "subject of"

    users {
        varchar id PK
        varchar cert_identity UK "SAN entry from the certificate"
        varchar display_name
        boolean enabled
        datetime created_at
    }
    user_roles {
        varchar user_id PK, FK
        varchar role_id PK, FK
    }
    roles {
        varchar id PK "such as support or dba"
        varchar description
        boolean manage_terminals "may end everyone's"
        boolean admin "its users are admins"
        boolean reviewer "its users see everyone's recordings of what they may launch"
    }
    scopes {
        varchar id PK "such as zone:clickhouse, system:clickhouse/recovery or tool:verify-backup"
        varchar kind "zone, system or tool"
        varchar parent_id FK "null for a zone"
        varchar name
        boolean retired
        boolean recording_optional "null unless a zone"
        varchar launch_all "allow or deny for all, null if inherited"
        boolean roles_replace "the roles' rules start empty here"
        boolean users_replace "the users' rules start empty here"
    }
    tools {
        varchar id PK "such as tail-app-log"
        varchar scope_id FK, UK
        bigint version FK "the definition that is launched now"
        datetime updated_at
        varchar variant_of FK "the base of a variant, never changed; null for others"
    }
    tool_versions {
        varchar tool_id PK
        bigint version PK "1 for the first, one more with every change of the definition"
        json definition "backend, executable, arguments, parameters"
        datetime created_at
    }
    configuration {
        int id PK "always 1"
        bigint revision "one more with each change"
        varchar revision_id "a new UUID with each change"
        boolean admin_edited "whether it was ever changed in the browser"
    }
    configuration_revisions {
        bigint revision PK
        varchar revision_id
        datetime changed_at
        varchar source "import or admin"
        varchar user_id FK "null for an import"
    }
    configuration_changes {
        bigint revision PK, FK
        varchar kind PK "user, role, zone, system or tool"
        varchar item_id PK
        json details "values before and after, without those that may be secret"
    }
    launch_role_rules {
        varchar scope_id PK, FK
        varchar role_id PK, FK
        varchar decision "allow or deny"
    }
    launch_user_rules {
        varchar scope_id PK, FK
        varchar user_id PK, FK
        varchar decision "allow or deny"
    }
    terminals {
        varchar id PK
        varchar user_id FK
        varchar tool_id FK
        varchar parent_id FK "the system or zone it was launched from"
        varchar zone_name "as it was at launch"
        varchar system_name "as it was at launch, null without a system"
        varchar tool_name "as it was at launch"
        bigint tool_version FK "as it was at launch"
        varchar backend "local, ssh or podman"
        varchar host "only for ssh"
        json command "executable and arguments, sensitive values masked"
        varchar state
        varchar termination_reason "null unless terminated"
        int exit_code "null unless exited"
        boolean recording_required "at launch"
        boolean recorded "whether recording started, null until the tool has"
        datetime created_at
        datetime ended_at "null while running"
    }
    recordings {
        varchar id PK
        varchar user_id FK "the user who ran the terminal"
        varchar tool_id FK "copied from the terminal"
        varchar parent_id FK "copied from the terminal"
        varchar terminal_id FK, UK
        boolean input_recorded
        varchar state "recording, complete, incomplete, failed or unreadable"
        varchar problem "null if there was none"
        bigint size_bytes "null if recording or unreadable"
        bigint duration_millis "null if recording or unreadable"
        datetime started_at
        datetime expires_at
        datetime deleted_at "null unless an admin deleted it"
        varchar deleted_by FK "the admin"
        datetime file_deleted_at "null while its file may still exist"
    }
    audit_events {
        varchar id PK
        datetime occurred_at
        varchar event_type
        varchar outcome "allowed, denied or failed"
        varchar user_id FK "null if the user is unknown"
        varchar cert_serial
        varchar source_address
        varchar terminal_id FK "null if not about a terminal"
        varchar tool_id
        json details
    }
```

Conventions, following Poplavok's Ephemra schema:

- Every table is InnoDB with a primary key, as Galera requires.
- IDs are UUIDs generated by the gateway, or come from the import file, as those of roles, zones, systems and tools do. Nothing depends on how `AUTO_INCREMENT` behaves on Galera.
- ID columns use a binary collation, so they match exactly. So does `cert_identity`: a case-insensitive match could confuse two users.
- Times are `DATETIME(3)` in UTC.
- JSON is stored as `TEXT`, because MySQL and MariaDB implement a JSON column differently.
- States are `VARCHAR`, not `ENUM`, so adding one needs no table rebuild.
- `schema_version` has one row with the version of the tables. The gateway and the import check it before they do anything else, and refuse another version, or tables without one. This build has version 11. There are no upgrades: another version is refused with a message to use a new, empty database and import a file of format 3. With `terminalia.database.create-schema`, an empty database gets the tables.

Rules for the tables:

- **Users are disabled, and zones, systems and tools retired, not deleted**, so terminals and audit entries always point to a real one.
- **Every definition of a tool is kept**, in `tool_versions`. The import adds a version when the definition has changed, which includes the tool's name. It adds none when a tool moves, when its zone or system is renamed, when it is retired or comes back, or when the same file is imported again. Versions are never changed or deleted, and a foreign key makes sure that the one a terminal was launched with, and the one a tool has now, exist. So a password written into a definition by mistake stays in its old version: change the password.
- **Configuration changes one at a time.** Users, roles, launch rules, zones, systems and tools have one revision together, such as `13-` and a UUID, in the single row of `configuration`. Whatever changes them locks that row before it reads anything, and updates it. On Galera, where a lock is only seen by its own node, two changes then conflict in that row, and one of them is retried from the start. A change can name the revision it was made for: if there has been another since, it is refused, also when it is retried. Launches, recordings and the audit log have no part in this.
- **An export is a file the import takes back unchanged.** `export FILE` writes users, roles, zones, systems, tools and their launch rules at one revision, which follows `format: 3` at the top of the file. Retired ones are there with `retired: true`. It reads the file back with the import's own parser, and writes nothing if importing it would change anything, or if the file doesn't have every user, role, launch rule, zone, system and tool that's stored, and nothing else. Then something stored is damaged, and the message names it, but not why the import would refuse it, which could quote a definition. Tool definitions are read strictly here: each must be just as it would be written again, so a field that's there twice or isn't a tool's, or a value only taken for another, such as `0` for the first choice or `null` for false, is damage, though launching takes it. Only fields newer than the definition may be missing. The file is new, and only its owner can read it. Secrets are written as they are referred to, `{secret:name}`, never resolved. A password written into a definition is in the file, though. Its read locks the row of `configuration` in share mode, which `SELECT` alone allows everywhere but on MySQL 8.0.21: see the README.
- **The file has the launch rules of what it names**, also of what it has as retired: removing one there makes what's inherited count again. What the file leaves out entirely is retired, and keeps its rules. A variant stays the variant of its base, and a tool that isn't one can't become one: the import refuses either change, and a variant whose base would no longer suit its limits. An active system or tool can't be in a retired zone or system. A retired tool is checked against its zone's recording policy only when it comes back.
- **An import that changes nothing writes nothing**: no revision, no history, no audit entry. It works out the whole result first and compares it with what is stored. Stored values that are not valid count as a change, so importing again repairs them.
- **An import needs the revision it was made for.** In this order: a file whose result is invalid is refused; one that changes nothing is **Already current**, however old it is or if it has no revision, so a retry after a lost connection is safe; an installation still at revision 0 takes any file, also one exported elsewhere, and starts at 1; otherwise the file's `revision` must be the current one, number and UUID, as two databases can both reach 13. A file without a revision is taken only while `admin_edited` is off. Everything else is refused, with how to reconcile: export, carry the changes over, preview, import. There is no switch to force it. The revision is checked after the configuration row is locked, also when the transaction is retried, against what the caller gave.
- **Preview and import decide the same way**, in `ImportPlan`, from the configuration's state and a snapshot. The import locks the row first. `import FILE --preview` reads in share mode, and checks that the revision is the same after reading everything, as an export does; it holds nothing once it has printed. It writes nothing, not even the tables: `Database.inspect` tells an empty database from one with other tables, or another version. It goes by `schema_version`, and doesn't look for missing tables, which a read-only account may not even see; an import that needs one fails and rolls back. Both print the same report: changes by kind and which fields, never their values; retirements and returns; the settings roles keep for what's retired now; who gains or loses admin rights, with the admin the settings name counted as the gateway does; which roles make reviewers now or no longer; each launch rule removed, with whose it is, the scope and what's inherited instead, all of them, also of what's retired or back now; which roles may launch a tool now, no longer, or otherwise, with where that comes from; variants that may allow more as their base changed; and one count of distinct recordings of others that someone may replay or download now and couldn't, without deleted, failed or expired ones, up to 1,001. That count is only looked up if the import changes something and someone's rights to others' recordings grow.
- **The history says what each revision changed**, in `configuration_changes`: the values before and after, for each user, role, zone, system and tool. Of arguments, environment variables, parameters and limits it has only the names of those that were added, changed or removed, and the order of parameters. For arguments, only that they have changed.
- **Audit entries are append-only.** The gateway's database account can insert and read them, but not update or delete them.
- **A recording belongs to the user who ran the terminal.** `user_id` is copied from the terminal when recording starts and never changes, so listing a user's recordings needs no join.
- **Expired recordings** can no longer be seen from that moment on. The hourly clean-up then deletes both the file and the row. The terminal and its audit entries remain.
- **Recordings are created and deleted only in the right directory.** The first start puts a `storage-id` file there, and its id into the database. If the file is missing or has another id, the disk may not be mounted. Then nothing can be recorded, as that would go to the wrong place, and nothing expires, as a missing recording could come back. The log says so. Once the directory is back, both work again without a restart.
- The id is checked in the same open directory that the file is then created in or deleted from, so it does not matter if the disk goes in between.
- If a launch fails and its recording cannot be deleted, the row stays, as `FAILED`, and both expire later.
- **A disk that stalls does not stop supervision.** Recordings are flushed and deleted on threads of their own, so limits are still enforced, disabled users' terminals are still ended, and database writes are still repeated. A tool that is being recorded is ended too, but its terminal stays unfinished until the disk answers. Launches of recorded tools wait for the disk.
- **Replays and downloads cannot take up all threads either.** At most 32 recordings are read at a time, and their files are opened on separate threads. Further requests are refused with 503 `busy` right away, and audited like any other view or download. A request gives its place back however it ends, but if the disk stalls, only once the disk answers.
- If the directory is lost for good, delete the row in `recording_storage` and restart the gateway: it accepts the directory it has then.
- **Main indexes:** `terminals (user_id, created_at)`, `recordings (user_id, started_at)`, `recordings (started_at)`, `recordings (tool_id, parent_id, started_at)`, `recordings (parent_id, tool_id, started_at)`, `recordings (expires_at)`, `recordings (deleted_at)` and `audit_events (occurred_at)`.

### Transactions on Galera

- **All transactions go through `GuardedTransactions.run`** from `flower-mysql-transactions`. On Galera, a conflicting commit on another member can roll a transaction back without the client seeing the error. The guard detects this and fails the transaction.
- **Conflicts are retried** a few times with a short delay. The transaction body only touches the database, so running it again is safe.
- **A launch commits before the process starts.** The `STARTING` row and its audit entry are written in one transaction. If that fails, nothing runs.
- **An unknown commit outcome is resolved by reading.** After `CommitOutcomeUnknownException`, the gateway looks the row up by its ID before it continues.
- **Reads that must see the latest write**, such as that lookup or the check that a user is still enabled, matter on Galera because another member may not have applied the write yet. With `terminalia.database.galera` set, every connection uses `wsrep_sync_wait = 1`.
- **Per-user limits are checked in the gateway's memory**, which works because there is one gateway. Several gateways would need a row that competing launches both update.

## Status

Built and tested end to end over mTLS against MariaDB: the API, local tools, WebSocket streaming, permissions, secrets, recording, replay and the browser UI. The SSH backend is tested against an embedded server.

Not yet tested or built:

1. Podman: a prototype, see above.
2. The `sudo` launcher: tested only as far as the command it builds.
3. Galera: tested only against a single MariaDB server.
4. Short-lived SSH certificates, CRL and OCSP checks, admin screens.
5. A load test and a security review, before any production use.

## Open questions

1. Must SSH keys live in an HSM or smart card? This decides the remote credential approach.
2. Who issues client certificates, and which field identifies the user?
3. Who may define tools and permissions, and does a change need a second person to approve it?
4. Which tools come first, and do any of them need free-text arguments?
5. Is recording mandatory for every tool, and who may watch recordings of other people's terminals?
6. Galera keeps the database available if a member fails, but the gateway is still a single instance. Is that enough? A terminal lives on one gateway, so running several needs routing to the right one.
7. (Answered) The gateway is for Linux. Elsewhere it may run for development, but following what tools start is only best effort there.
