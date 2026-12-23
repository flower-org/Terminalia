# Terminalia design

Status: draft, 2026-12-22

Terminalia makes selected command-line tools available in a browser. A user authenticates with a client certificate, sees only the tools they are allowed to run, and gets a live terminal for each one. The original outline is in [Terminalia.pdf](../Terminalia.pdf).

## Scope

In scope:

- Run an approved command in a browser terminal built on [xterm.js](https://xtermjs.org), the terminal VS Code uses.
- Run it on the gateway host through pty4j, or on a remote host through Apache MINA SSHD.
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
2. The start page lists the tools they have permission to run, from `GET /tools`.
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
    BE <--> S[MINA SSHD client: remote PTY]
    REC --> FS[(Recordings)]
```

REST handles everything that is request and response: listing tools, starting and ending terminals, fetching recordings. A WebSocket carries the terminal bytes, because OpenAPI does not describe a bidirectional stream.

Both ways of running a command sit behind one interface, so terminals, policy and recording do not depend on where the process runs:

```java
interface TerminalBackend {
    CompletableFuture<TerminalProcess> start(ResolvedCommand command, TerminalSize size);
}

interface TerminalProcess {
    InputStream output();
    OutputStream input();
    void resize(TerminalSize size);
    CompletableFuture<Integer> exit();
    void terminate();
}
```

### Proposed stack

| Part | Choice |
| --- | --- |
| Runtime | Java 17, Spring Boot 4, Spring MVC |
| Build | Gradle, Error Prone, NullAway |
| API generation | OpenAPI Generator, `spring` generator |
| Local PTY | pty4j |
| Remote PTY | Apache MINA SSHD client |
| Browser terminal | `@xterm/xterm` with the fit addon |
| Database | MySQL, MariaDB or Percona, standalone or on Galera |
| Database access | Vert.x MySQL client, with `flower-mysql-transactions` |
| Recordings | Files on disk, asciicast v2 |

**Netty version.** Vert.x 4.5 is built for Netty 4.1, but Spring Boot's dependency management raises it to 4.2. The gateway serves HTTP with Tomcat, so Netty can be pinned to 4.1 when the database client is added.

## API

[`api/openapi.yaml`](../api/openapi.yaml) is the source of truth. The Gradle build generates the interfaces and models from it, and generated code is not checked in.

| Method and path | Purpose |
| --- | --- |
| `GET /api/v1/me` | Current identity and roles |
| `GET /api/v1/tools` | Tools the caller may run, with their parameters |
| `POST /api/v1/terminals` | Authorize and start a tool; returns its terminal |
| `GET /api/v1/terminals` | The caller's terminals |
| `GET /api/v1/terminals/{id}` | State and exit code |
| `DELETE /api/v1/terminals/{id}` | Terminate |
| `GET /api/v1/recordings` | Recordings the caller may view |
| `GET /api/v1/recordings/{id}/content` | The recording, for replay |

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

Futures free the request thread, but do not make blocking work non-blocking. The Vert.x MySQL client is non-blocking, and its results convert with `toCompletionStage().toCompletableFuture()`. Code that continues from such a result runs on a Vert.x event loop, so it must not block there. Process and SSH setup run on their own bounded thread pools. Java 17 has no virtual threads, so each running terminal also needs a thread to read its output. The per-user limit and a gateway-wide limit keep that number bounded.

### Terminal WebSocket

`wss://<host>/ws/terminals/{id}`

The handshake uses mTLS like any other request. The gateway checks that the user owns the terminal and that `Origin` is its own. Reconnecting uses the same URL.

- **Binary frames** carry raw terminal bytes in both directions. Bytes are not decoded in the gateway, since a UTF-8 character can be split across reads.
- **Text frames** carry JSON control messages: `resize` and `ack` from the client; `exit` and `error` from the server.

**Flow control.** A command such as `yes` produces output faster than a browser can draw it. The client acknowledges bytes once xterm.js has processed them. The gateway stops reading the PTY when too many are outstanding, which in turn blocks the process.

## Authentication

1. The gateway requires a client certificate in the TLS handshake and validates it against a dedicated client CA. Public CAs are not trusted for this.
2. The user is looked up from the certificate. Proposed key: a URI or email entry in the Subject Alternative Name, rather than parsing the CN.
3. An unknown or disabled user is rejected, even with a valid certificate.

Points that need care:

- **Revocation.** Use short-lived certificates, CRL/OCSP checks, or both. Disabling a user in Terminalia takes effect at once and ends their running terminals.
- **TLS termination.** The first version terminates TLS in the gateway. If a proxy is added later, the gateway may accept a forwarded certificate only from that proxy over an authenticated connection; otherwise anyone could forge the header.
- **Cross-site requests.** Browsers attach client certificates automatically, much like cookies. The gateway therefore requires its own `Origin` on the WebSocket handshake and applies CSRF protection to state-changing requests.
- **Logout.** There is no login session: the certificate identifies the user on every request. A browser keeps using a selected certificate, so there is no dependable logout button. Idle timeouts cover this.

## Access control

Access is denied unless a permission allows it.

- A **tool** is a program users may be allowed to run: its executable, arguments, parameters and where it runs.
- A **permission** lets a role run one tool, optionally with limits on the parameter values.
- A **terminal** is one running instance of a tool, started by one user.

Users get permissions through their roles. If several of a user's roles permit the same tool, the launch must fit at least one of those permissions in full; limits from different roles are not combined.

Tools and permissions are stored in the database. In the first version an administrator loads them from a YAML file with an import command, which validates the file and applies it in one transaction. Admin screens can come later. The format:

```yaml
tools:
  - id: tail-app-log
    backend: local
    runAs: logs-reader
    executable: /usr/bin/tail
    args: ["-n", "{lines}", "-F", "/var/log/apps/{service}.log"]
    params:
      lines:   { type: integer, min: 1, max: 10000, default: 100 }
      service: { type: enum, values: [billing, orders, auth] }

  - id: db-console
    backend: ssh
    host: db-1.internal
    remoteUser: dbread
    executable: /usr/bin/psql
    args: ["--dbname", "{database}"]
    params:
      database: { type: enum, values: [orders, reporting] }

permissions:
  - role: support
    tool: tail-app-log
    constraints:
      service: [billing, orders]
  - role: dba
    tool: db-console
```

Launch rules:

- The executable is an absolute path, and arguments are passed as an array. No shell is involved locally.
- Every parameter is typed. Free text must match a full-string pattern, and cannot start with `-` unless the tool allows it; otherwise a value could become an option.
- A placeholder expands within one argument and never splits into several.
- The environment is built from an allowlist. The gateway's own environment is not inherited.
- Permissions are checked at launch. The resolved command and tool version are stored with the terminal.
- Changing a tool or permission affects new launches only. Running terminals continue unless an administrator ends them.

**The allowlist controls what starts, not what the tool does next.** Many interactive programs can open a shell: `vim`, `less`, `psql` (`\!`) and others. In the example above, `db-console` effectively grants a shell as `dbread`. The real boundary is the operating-system account the tool runs as, so each tool needs a low-privilege `runAs` user and, where practical, a sandbox. Adding a tool should include a check for shell escapes.

**Write access to the tool tables amounts to running commands on the gateway.** Only the import command's database account can change them; the gateway's own account can only read them. The privileged launcher also keeps its own list of permitted `runAs` accounts on the host, so a changed row cannot select `root`.

## Running commands

### Local: pty4j

pty4j starts the process under the gateway's own account. Switching to `runAs` needs a small privileged launcher, for example a tightly limited `sudo` rule or `systemd-run`. The gateway itself does not run as root.

### Remote: MINA SSHD

The gateway opens an SSH channel with a PTY and runs the command there. Host keys are pinned, and unknown hosts are refused.

**Quoting.** SSH sends a command as a single string, which the remote user's shell normally interprets. The argument array is therefore lost in transit. Each argument must be strictly quoted, or the remote side must use a forced command that validates its input.

**Credentials.** The user's certificate cannot be reused for SSH: mTLS proves the user holds the private key, but never gives it to the gateway. The outline also notes that MINA SSHD has no PKCS#11 support, which affects keys held in an HSM or smart card.

| Option | Benefit | Cost |
| --- | --- | --- |
| Gateway key per remote account | Simple | Long-lived key on the gateway; remote logs show only the gateway |
| Short-lived SSH certificates | Brief exposure; the user's name can appear in remote logs | Needs an SSH CA and host configuration |
| OpenSSH client run under pty4j | OpenSSH supports PKCS#11 | A second remote path; harder error handling |

Recommendation: start with a gateway key per remote account, restricted on the remote host, and move to short-lived certificates. Use the OpenSSH option only if hardware-held keys are required.

## Terminal lifecycle

A terminal is one running tool and its PTY. It has an ID because one user can run several at once, and must be able to reconnect to a specific one.

```mermaid
stateDiagram-v2
    [*] --> STARTING: launch authorized
    STARTING --> RUNNING: process started
    STARTING --> FAILED: start error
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

- A new terminal is detached until its first WebSocket connects.
- A disconnected terminal survives for 2 minutes. A bounded buffer of recent output is replayed on reattach.
- Only the owner can attach, and only one connection is active at a time.
- Proposed limits, adjustable per tool: 15 minutes idle, 8 hours total, 5 terminals per user.
- Termination sends `SIGHUP`, then `SIGKILL` after 5 seconds, to the whole process group.
- Terminals do not survive a gateway restart. On startup, leftover terminals are marked terminated and orphaned processes are cleaned up.

## Recording and replay

Terminals are recorded in [asciicast v2](https://docs.asciinema.org/manual/asciicast/v2/): a JSON header followed by one timestamped event per line. It is easy to stream to disk, and existing asciinema tools can play it. The web UI replays recordings through xterm.js with pause, seek and speed controls.

- Output and resize events are recorded. **Input is off by default**, because it captures passwords that are never shown on screen.
- Output can also contain secrets. Recordings are encrypted at rest, expire after 30 days by default, and need a separate permission to view. Each view is audited.
- Replay shows what appeared on the terminal. It does not run the command again.
- Each tool sets what happens if recording fails: end the terminal, or continue with a warning.

## Audit

The audit log is separate from recordings and append-only. It covers sign-in failures, allowed and denied launches, attach and detach, termination, exit codes, recording views and tool and permission changes. Each entry includes the user, certificate serial number, source address, tool and resolved arguments. Parameters marked `sensitive` are masked.

## Data model

The database holds users, roles, tools, permissions, terminals, recording metadata and the audit log. Recording contents stay on disk.

```mermaid
erDiagram
    users ||--o{ user_roles : has
    roles ||--o{ user_roles : "given to"
    roles ||--o{ tool_permissions : grants
    tools ||--o{ tool_permissions : "permitted by"
    tools ||--o{ terminals : "launched as"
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
    }
    tools {
        varchar id PK "such as tail-app-log"
        varchar name
        varchar description
        boolean enabled
        bigint version "increases with every change"
        varchar backend "local or ssh"
        varchar host "null for local"
        varchar run_as "local or remote account"
        varchar executable "absolute path"
        json args "with placeholders"
        json parameters "names, types and limits"
        varchar recording_policy "off, best effort or required"
        datetime updated_at
    }
    tool_permissions {
        varchar role_id PK, FK
        varchar tool_id PK, FK
        json constraints "narrower limits, null for none"
    }
    terminals {
        varchar id PK
        varchar user_id FK
        varchar tool_id FK
        varchar tool_name "as it was at launch"
        bigint tool_version "as it was at launch"
        varchar backend "local or ssh"
        varchar host "null for local"
        json command "executable and arguments, sensitive values masked"
        varchar state
        varchar termination_reason "null unless terminated"
        int exit_code "null unless exited"
        datetime created_at
        datetime ended_at "null while running"
    }
    recordings {
        varchar id PK
        varchar user_id FK "the user who ran the terminal"
        varchar terminal_id FK, UK
        varchar file_path
        boolean input_recorded
        bigint size_bytes "null while recording"
        bigint duration_millis "null while recording"
        datetime started_at
        datetime expires_at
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
- IDs are UUIDs generated by the gateway, so nothing depends on how `AUTO_INCREMENT` behaves on Galera.
- ID columns use a binary collation, so they match exactly. So does `cert_identity`: a case-insensitive match could confuse two users.
- Times are `DATETIME(3)` in UTC.
- States are `VARCHAR`, not `ENUM`, so adding one needs no table rebuild.

Rules for the tables:

- **Users and tools are disabled, not deleted**, so terminals and audit entries always point to a real one.
- **Audit entries are append-only.** The gateway's database account can insert and read them, but not update or delete them.
- **A recording belongs to the user who ran the terminal.** `user_id` is copied from the terminal when recording starts and never changes, so listing a user's recordings needs no join.
- **Expired recordings** lose both the file and the row. The terminal and its audit entries remain.
- **Main indexes:** `terminals (user_id, created_at)`, `recordings (user_id, started_at)`, `recordings (started_at)`, `recordings (expires_at)` and `audit_events (occurred_at)`.

### Transactions on Galera

- **All transactions go through `GuardedTransactions.run`** from `flower-mysql-transactions`. On Galera, a conflicting commit on another member can roll a transaction back without the client seeing the error. The guard detects this and fails the transaction.
- **Conflicts are retried** a few times with a short delay. The transaction body only touches the database, so running it again is safe.
- **A launch commits before the process starts.** The `STARTING` row and its audit entry are written in one transaction. If that fails, nothing runs.
- **An unknown commit outcome is resolved by reading.** After `CommitOutcomeUnknownException`, the gateway looks the row up by its ID before it continues.
- **Reads that must see the latest write**, such as that lookup or the check that a user is still enabled, set `wsrep_sync_wait = 1` on Galera. Another member may not have applied the write yet.
- **Per-user limits are checked in the gateway's memory**, which works because there is one gateway. Several gateways would need a row that competing launches both update.

## Milestones

1. **Local terminal:** OpenAPI build with `CompletableFuture` controllers, one hard-coded tool, pty4j, WebSocket and xterm.js. Bound to localhost only.
2. **Identity and policy:** mTLS, user lookup, tools and permissions, audit log, `runAs`.
3. **Record and replay:** asciicast writer, replay page, retention.
4. **Remote commands:** MINA SSHD backend, host key pinning, quoting tests.
5. **Hardening:** limits, reconnect, sandboxing, load test, security review.

## Open questions

1. Must SSH keys live in an HSM or smart card? This decides the remote credential approach.
2. Who issues client certificates, and which field identifies the user?
3. Who may define tools and permissions, and does a change need a second person to approve it?
4. Which tools come first, and do any of them need free-text arguments?
5. Is recording mandatory for every tool, and who may watch recordings of other people's terminals?
6. Galera keeps the database available if a member fails, but the gateway is still a single instance. Is that enough? A terminal lives on one gateway, so running several needs routing to the right one.
7. Is the gateway Linux-only? The `runAs` and process-group design assumes so.
