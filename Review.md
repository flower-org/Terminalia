# Terminalia — project review

My overall impression is that this is a surprisingly well-considered first implementation. There is a coherent product idea here, a sensible architecture, and considerable attention to failure modes that many first versions overlook.

I would keep the fundamental design. I would also hold off on production deployment and postpone the administration screens until a few underlying issues are resolved.

I reviewed the Java implementation, browser frontend, database layer, OpenAPI specification, examples, design document, build configuration and tests.

## Overall assessment

| Area | Rating | Assessment |
|---|---|---|
| Architecture | 8.5/10 | Clean separation of responsibilities |
| Code quality | 8/10 | Readable, consistent, restrained |
| Correctness | 6.5/10 | Several important lifecycle and concurrency issues |
| Security design | 7/10 | Good foundations, some consequential gaps |
| API design | 8/10 | Clear and mostly consistent |
| Usability | 6.5/10 | Functional, with some frustrating edge cases |
| Practicality | 7.5/10 | A genuinely useful product for the right environment |
| Testing | 7.5/10 | Substantial coverage for such a young project |
| Documentation | 8.5/10 | Particularly good design documentation |
| Production readiness | 4/10 | Needs hardening and operational testing |

These are engineering judgments, with the age and scope of the project taken into account.

## What I verified

I ran a fresh Gradle build and test execution using the installed JDK 17 and Gradle 8.14.8.

| Test suite | Passed | Skipped |
|---|---:|---:|
| ToolsTest | 25 | 0 |
| BackendsTest | 7 | 0 |
| RecordingsTest | 2 | 0 |
| GatewayIT | 0 | 12 |
| Total | 34 | 12 |

Build successful.

The existing test reports also showed all 12 integration tests passing during your previous run. I did not rerun those because they replace the contents of their configured database, and I had no disposable database available.

I independently reproduced two output-masking problems using synthetic values and the actual implementation.

The browser assessment is based on source inspection. I haven't exercised the live browser interface, actual Podman, production sudo configuration or a Galera cluster.

I made no changes to your repository.

———

# 1. What you got particularly right

## The product concept

The most valuable aspect of Terminalia is its abstraction.

An administrator defines a capability such as following an application log, inspecting a queue or opening a reporting console. A user selects that capability, supplies permitted parameters and receives an interactive terminal.

That is a useful middle ground between granting infrastructure access and building a dedicated web application for every internal operational task.

It has several natural applications.

- First-line support and operations.
- Controlled access to legacy command-line applications.
- Internal diagnostic and maintenance tools.
- Database administration.
- Temporary access for contractors.
- Training and demonstration environments.
- Giving less technical employees access to existing automation.

The ability to put a web interface in front of an existing interactive CLI without rewriting it is compelling.

## The separation of responsibilities

The implementation follows the domain quite naturally.

Browser
│
├── REST API ─────── Authentication / Permissions
│                         │
│                    CommandResolver
│                         │
└── WebSocket ───── TerminalManager
│
RunningTerminal
│
┌───────────┼───────────┐
Local       Podman       SSH
│
Recording / Audit

The separation between TerminalManager, RunningTerminal, TerminalBackend and TerminalProcess is particularly good.

You have avoided turning the controllers into application logic containers. The backend abstraction is small enough to understand and useful enough to justify its existence.

I would retain this structure.

## Permission semantics

The decision to require a launch to satisfy one complete permission is excellent.

Suppose someone has these permissions.

| Role | Service | Maximum lines |
|---|---|---:|
| Support | billing | 100 |
| Operations | orders | 10,000 |

Terminalia correctly avoids granting access to 10,000 billing lines by combining the two permissions.

That is exactly the kind of subtle authorization mistake that is easy to introduce.

The implementation in CommandResolver.java is straightforward and understandable.

## Other decisions I particularly like

- Argument arrays for local execution.
- Explicit SSH host verification.
- Separating the importer's database permissions from the gateway's.
- Persisting the launch and audit entry before execution.
- Handling uncertain transaction commits during launch.
- Keeping terminal input out of recordings.
- Browser acknowledgements for output backpressure.
- Keeping recently exited terminals available for quick commands.
- Preventing even terminal administrators from attaching to someone else's terminal.
- Using a standard recording format.
- Avoiding a separate JavaScript build system for a relatively small frontend.
- Using Error Prone and NullAway from the beginning.

There is a consistent engineering philosophy throughout the project. That is worth preserving.

———

# 2. Important correctness findings

These are the issues I would address first.

## 🔴 1. The shared executor can deadlock

Severity — Critical

Relevant files:

- GatewayConfig.java
- Database.java
- TerminalManager.java

The application creates a fixed pool of 32 workers.

Those workers perform both:

- Blocking terminal startup operations.
- Completion of database futures.

During startup, a worker executes:

persist(info.id(), () -> store.started(info.id())).join();

The problem is that the database future it is waiting for needs a worker from the same pool to complete.

Under sufficient concurrent startup activity, the following situation is possible.

32 workers starting terminals
│
▼
32 workers waiting on database futures
│
▼
Database results waiting for available workers
│
▼
0 available workers

The gateway can stop making progress even when the database itself is healthy.

This is particularly significant because the default global terminal limit is 100.

There is a similar blocking dependency in expired-recording cleanup.

### Recommendation

Compose the database operations asynchronously and reserve a separate executor for blocking backend operations.

I would establish a simple project-wide rule that a worker must never synchronously wait for a future whose completion depends on the same executor.

Add a concurrency test that launches more terminals than there are executor workers.

This is a code-inspection finding. I haven't reproduced the deadlock under load.

———

## 🔴 2. Sensitive output masking does not consistently work

Severity — Critical when confidentiality is expected

Relevant files:

- Masker.java
- MaskedInputStream.java
- Secrets.java

I reproduced two distinct failures.

### Short sensitive parameters

Masker silently excludes values shorter than eight characters.

That restriction is enforced when reading a secret file. It is not enforced when accepting a parameter marked sensitive.

Consequently, a short sensitive parameter can appear in terminal output and recordings even though its stored argument is masked.

### Output split across a pause

The masking stream holds back output for 20 milliseconds. After that, it flushes the remaining bytes.

An exact sensitive value printed in separate chunks with a sufficiently long pause between them is displayed intact.

My isolated test produced the following results using dummy values.

| Scenario | Expected | Actual |
|---|---|---|
| Ordinary long sensitive value | **** | **** |
| Four-character sensitive parameter | **** | Original value |
| Long value split across a pause | **** | Original value |

Your design document already acknowledges that masking is not a security boundary. That is good. The README and some of the stronger guarantees in the design document still overstate what the implementation provides.

### Recommendation

- Validate sensitive parameter requirements explicitly.
- Define precise guarantees for masking and document its limitations.
- Add regression tests covering delayed output and short values.
- Treat tools that receive credentials as trusted applications.
- Keep credentials outside interactive tools whenever possible.

There is a fundamental trade-off here between immediate interactive output and withholding incomplete sensitive strings. It deserves an explicit product decision.

———

## 🔴 3. Required recording can fail while the terminal is reported as successful

Severity — High

Relevant files:

- RunningTerminal.java
- TerminalManager.java
- Recorder.java

The implementation handles recording failures during normal output processing reasonably well.

However, the final recording flush is different.

try {
recorder.close();
} catch (IOException e) {
LOGGER.error("Couldn't finish the recording of {}", info.id(), e);
}

Execution continues, the terminal can be marked EXITED, and the recording metadata is finalized.

This means a required recording could be incomplete while the database and UI present it as complete.

A similar problem exists for best-effort recordings that fail partway through.

### Recommendation

Give recordings an explicit lifecycle.

PENDING
↓
RECORDING
├── COMPLETE
├── INCOMPLETE
└── FAILED

Store the failure reason, last successful write time and actual recorded duration.

Most importantly, never advertise a failed recording as complete.

The distinction matters if recordings are ever used to investigate an incident.

———

## 🔴 4. A termination request can disappear during startup

Severity — High

TerminalManager.java

Terminalia first inserts a STARTING terminal into the database. It then starts the backend and adds the resulting RunningTerminal to the in-memory map.

During that interval, a user or administrator can see the terminal and request termination.

The termination implementation looks up the in-memory object.

RunningTerminal running = terminals.get(id);

If startup hasn't finished, that object is absent. The termination request does nothing, but the API can still return 202 Accepted.

The tool subsequently starts.

This is particularly relevant to slow SSH connections and container startup.

### Recommendation

Register a lifecycle object before beginning backend startup. Let that object remember cancellation requests and honor them as soon as the backend becomes available.

A terminal in STARTING should have a meaningful cancellation path.

———

## 🟠 5. Database state can become inconsistent indefinitely

TerminalManager.java

The persist() helper logs failures and converts them into successful future completions.

That is understandable for maintaining availability, but it creates several problematic outcomes.

- An exited terminal may remain DETACHED in the database.
- A completed recording may remain unfinished.
- A failed tool may continue appearing as STARTING.
- An end audit event may be absent.

The in-memory terminal temporarily conceals some of these inconsistencies. Once the terminal is forgotten, the stale database state becomes visible.

Restart cleanup eventually reconciles some cases, but restarting the gateway should not be necessary to repair ordinary database failures.

### Recommendation

Introduce a small reconciliation mechanism for failed lifecycle writes.

Even a bounded retry queue with idempotent updates, metrics and periodic reconciliation would materially improve reliability.

———

## 🟠 6. Process termination is weaker than the design implies

LocalProcesses.java

The implementation takes a snapshot of the process tree, signals it, then attempts to kill surviving processes later.

This is a reasonable prototype.

It cannot guarantee that every descendant has terminated, particularly when processes detach, change parentage or outlive the original PTY process.

There is also an important lifecycle detail. Once the primary process finishes, RunningTerminal.tick() stops enforcing termination. Surviving descendants may therefore avoid the delayed cleanup.

For an ordinary diagnostic command, that might be acceptable. For arbitrary interactive programs or resource-intensive tools, it becomes significant.

### Recommendation

For Linux production deployments, investigate assigning each terminal a dedicated systemd scope or cgroup. That would provide a much stronger unit for accounting, resource management and cleanup.

I would make this part of the production execution model.

———

## 🟠 7. The input queue has a surprisingly large memory budget

RunningTerminal.java

TerminalWebSocketHandler.java

The implementation limits queued input by message count.

MAX_QUEUED_INPUTS = 1024
MAX_MESSAGE_BYTES = 64 * 1024

That permits the following approximate queued input payloads.

| Scope | Potential input memory |
|---|---:|
| One terminal | 64 MiB |
| Five terminals | 320 MiB |
| 100 terminals | 6.25 GiB |

That excludes Java object overhead, output buffers, recordings and the application itself.

The standard browser sends smaller chunks, but the server accepts larger ones.

### Recommendation

Limit queued input by total bytes. Something around 256 KiB to 1 MiB per terminal would be a reasonable starting point to measure.

Also consider a gateway-wide memory budget.

Your output backpressure design is considerably better than the current input handling.

———

# 3. API and permission correctness

## The frontend can offer combinations that the backend refuses

Controllers.java

The backend combines role constraints correctly when authorizing a launch.

The API simplifies those constraints into independently permitted parameter ranges and lists.

Using the earlier example:

| Role | Service | Lines |
|---|---|---:|
| Support | billing | 1–100 |
| Operations | orders | 1–10,000 |

The generated form can offer:

- Service — billing or orders.
- Lines — 1 through 10,000.

A user can therefore select billing and 5,000 lines, submit the form and receive a permission error.

The backend remains correct. The representation presented to the user is incomplete.

The same issue occurs with disjoint integer ranges and integer allowlists.

### Recommendation

Expose the permitted combinations in the API as alternatives.

For example:

{
"alternatives": [
{
"service": ["billing"],
"lines": { "maximum": 100 }
},
{
"service": ["orders"],
"lines": { "maximum": 10000 }
}
]
}

The frontend can dynamically narrow available fields based on earlier selections.

This would make the authorization model much more usable.

## Defaults can be outside permitted ranges

The tool's default parameter value is returned even when a user's constraints exclude that value.

An administrator might define a default of 1,000 lines and grant a support role a maximum of 100.

The support user would receive a form with an initially invalid value.

Defaults should be validated against the effective permissions or omitted if incompatible.

## Sensitive defaults should be prohibited

The importer accepts a parameter marked sensitive with a default value. The controller then returns that default value through the API.

For sensitive parameters, I would reject defaults at import time and direct administrators to the existing secret-reference mechanism.

## Filtered pagination can return empty pages

TerminalManager.java

The database retrieves a page before the manager distinguishes RUNNING, DETACHED and STARTING.

The manager subsequently filters the retrieved page in memory.

A request for running terminals can therefore return an empty page with a next cursor even though matching terminals exist farther down the result set.

The default UI largely avoids this by requesting all three active states, but API consumers can encounter it.

## The API generally deserves praise

The explicit terminal states, structured error responses, cursor pagination and separation between REST operations and interactive streaming are all good decisions.

I would keep OpenAPI as the primary API contract.

———

# 4. Recording and replay

Recording is one of the strongest product features, and probably the subsystem most likely to cause operational problems later.

## Recording size is unbounded

There are time limits on terminals, but I did not find a corresponding recording-size limit.

A command producing continuous output can generate a substantial amount of data.

For illustration, assuming a constant output rate over the default eight-hour maximum:

| Output rate | Raw output per terminal |
|---|---:|
| 10 KiB/s | 281 MiB |
| 100 KiB/s | 2.75 GiB |
| 1 MiB/s | 28.1 GiB |
| 10 MiB/s | 281 GiB |

Recording overhead is additional.

Thirty-day retention does not protect against a filesystem filling today.

I would add:

- Per-recording byte limits.
- Global storage quotas.
- Minimum free-space requirements.
- Storage utilization metrics.
- Configurable behavior when recording capacity is unavailable.
- Compression where appropriate.

A required recording should refuse to start if sufficient recording capacity is unavailable.

## Replay loads the entire recording into browser memory

replay.js

const lines = (await (await call(...)).text())
.split('\n')
.filter(Boolean);

events = lines.slice(1).map((line) => JSON.parse(line));

This is fine for short demonstrations.

For larger recordings, the browser may simultaneously hold the original response, individual lines, parsed event objects and xterm's buffers.

Seeking backward also resets the terminal and processes everything from the beginning.

Large recordings will eventually make this approach impractical.

### Recommendation

Introduce recording chunks and a timestamp index. Add periodic terminal-state snapshots if repeated random seeking becomes important.

You could begin with streaming parsing and a maximum supported recording size before building a more sophisticated player.

## Recording duration is inconsistent

TerminalManager calculates recording duration from terminal creation through process completion.

The player derives duration from the final recorded event.

Consider a process that prints a message, waits ten minutes, and exits silently.

The recording list can report ten minutes while the player displays only a few seconds.

Store and use the authoritative recording duration consistently.

## Crash recovery is too optimistic

TerminalStore.java

Startup currently sets unfinished recording sizes and durations to zero.

That loses useful information about recordings that may contain substantial partial output.

Mark these recordings as interrupted and recover actual available metadata where possible.

A partial recording can be especially valuable after a crash.

## Key management needs a lifecycle

Having an encryption key is a good start.

Before production, define:

- How recording keys are backed up.
- How they are rotated.
- How older recordings remain readable.
- What happens if a key is unavailable.
- How recordings survive database and filesystem restoration.

I would associate recordings with key identifiers early, while the schema is still easy to change.

———

# 5. Architecture and design

## I would keep the modular monolith

The application is appropriately sized for one Spring Boot deployment.

I see no compelling reason to introduce microservices, message brokers, distributed caches or a separate frontend application.

The persistent data genuinely belongs in a database. Live terminal state genuinely belongs near the process and its PTY.

That division makes sense.

## TerminalManager is approaching its natural limit

At present it handles:

- Authorization coordination.
- Tool startup.
- Recording creation.
- Session registration.
- Concurrency limits.
- State persistence.
- Terminal queries.
- Attachment.
- Termination.
- Disabled-user enforcement.
- Recording expiration.
- Shutdown.
- Crash recovery.

It remains readable, but further development will put pressure on it.

I would gradually extract three responsibilities.

| Component | Responsibility |
|---|---|
| TerminalRegistry | Live sessions, slots and lifecycle synchronization |
| TerminalLauncher | Authorization, command resolution and backend startup |
| RecordingMaintenance | Retention, recovery and storage capacity |

Keep TerminalManager as the application-facing coordinator.

I would do this alongside the concurrency fixes, since those responsibilities are directly related.

## Java 17 and asynchronous programming

The current combination of Spring MVC, CompletableFuture, Vert.x and dedicated terminal threads is workable.

It also introduces considerable complexity around blocking operations, executor ownership and shutdown.

If you are free to change the Java baseline, I would seriously consider Java 21 or later and evaluate virtual threads for blocking backend operations.

The benefits would primarily be simpler execution flow and easier reasoning about blocking tasks.

You would still need explicit limits for processes, filesystem operations, database connections and memory.

I would avoid a wholesale reactive rewrite.

## The Flower dependency

Reusing your existing transaction library makes sense, especially given the uncertain transaction outcome handling.

The development experience could be improved.

Currently, cloning Terminalia requires either a particular neighboring checkout or manually supplying the transaction project.

A new contributor cannot simply clone and build.

I would choose one of:

1. Publish the dependency to a Maven repository.
2. Include a pinned Git submodule.
3. Use a Gradle composite build as an optional local override.

Also commit a Gradle wrapper.

These are small changes that would significantly improve reproducibility.

———

# 6. Security and operational trust

The security model deserves particular care because Terminalia is fundamentally infrastructure that executes programs on behalf of users.

## Authentication is well suited to the intended audience

Client certificates are a sensible choice for controlled infrastructure environments.

Advantages include:

- No gateway password database.
- Established machine and user identity.
- Strong integration with existing organizational certificate infrastructure.
- Straightforward access termination by disabling the mapped user.

The stateless authentication configuration and repeated database authorization checks are good choices.

Certificate provisioning, browser certificate selection, renewal and revocation will be the operational challenges.

For an organization that already manages certificates, this is quite practical. For an organization without that infrastructure, onboarding will be comparatively expensive.

## The tool itself is part of the trust boundary

This is the most important product-design point.

Validating executable names and arguments only controls how a program starts. A program's interactive features determine much of what the user can subsequently do.

A database console, editor, interpreter and log viewer all have very different trust properties.

I would classify tools explicitly.

| Category | Example | Isolation expectation |
|---|---|---|
| Fixed operation | Queue status | Dedicated restricted service account |
| Parameterized operation | Follow selected logs | Restricted filesystem access |
| Interactive application | Database console | Dedicated restricted account and application permissions |
| General-purpose interpreter | Python | Strong isolated execution environment |

The examples already acknowledge this distinction. I would promote it into the main design and administration model.

## Production backend preference

My suggested preference for deployment would be:

| Backend | Recommended use |
|---|---|
| SSH | Existing managed infrastructure with restricted remote accounts |
| Podman | Isolated interactive environments once integration-tested |
| Local | Trusted diagnostic tools with carefully managed OS accounts |

I would retain all three backends.

I would also make the development-only gateway-account mode extremely visible whenever enabled, ideally with a prominent startup warning.

## Audit guarantees need clarification

Audit.java

The launch audit entry is committed transactionally, which is excellent.

Other events are written asynchronously, with failures falling back to application logging.

That means the database audit trail can be incomplete during an outage.

Decide which operations require durable auditing before they proceed. Recording access and changes to permissions or executable definitions deserve particular attention.

## Disabling a tool and disabling a user have different effects

Disabled users have their running terminals terminated periodically.

Disabling a tool or removing a permission appears to affect future launches while existing terminals continue.

That may be intentional. Either policy can make sense.

I would document it explicitly and give administrators an option to terminate existing sessions when making urgent permission changes.

———

# 7. Usability review

The browser interface has a sensible basic workflow and a refreshingly small implementation.

The following improvements would make a noticeable difference.

## Highest-priority usability improvements

### Show why a terminal ended

terminal.js

Currently, many termination scenarios simply display Ended.

The domain already captures useful termination reasons. Send them to the WebSocket client and display them.

Examples:

- Ended after 15 minutes of inactivity.
- Maximum session duration reached.
- Ended by an administrator.
- Recording failed.
- Connection to the remote host was lost.
- The gateway restarted.

This information will also reduce support requests.

### Warn before timeout

A user should know that an interactive session is approaching its idle or maximum-duration limit.

A small countdown during the final minute would be sufficient.

### Make reconnect behavior clearer

A reconnect resets the terminal and replays a bounded byte buffer.

That works well for ordinary text output.

For full-screen terminal applications, the last 256 KiB of output may be insufficient to reconstruct the screen correctly. The buffer can begin in the middle of a control sequence or after important initialization events.

I would document reconnect as best-effort screen restoration and eventually investigate terminal-state snapshots or a forced application redraw.

### Handle input overload explicitly

The server has a dedicated WebSocket close code for a tool that is not consuming input.

The browser currently treats it as a generic connection failure and attempts to reconnect.

It should explain that the tool is not reading input and that some pasted data may have been lost.

### Make session endings less accidental

The End button immediately requests termination.

For interactive work where unsaved state is possible, consider a confirmation or an explicit distinction between:

- Close tab.
- Disconnect.
- End terminal.

The distinction is important because Terminalia supports detached sessions.

### Clear sensitive form values

After successful launch, sensitive fields should be cleared from the original form.

Currently the form remains populated after the new tab opens.

## Dashboard improvements

I would prioritize:

- Search and grouping when there are many tools.
- Tool categories.
- Recently used tools.
- Active-session duration.
- Clear recording status.
- Recording filters by tool, user and date.
- More useful failure messages.
- Automatic refresh while the dashboard remains visible.
- Preserving previously loaded recording pages when refreshing.

The last item is a small existing issue. Loading additional recordings and then switching tabs can cause the dashboard to refresh back to the first page.

## Accessibility

The use of actual labels, buttons and form controls is a good foundation.

I would check:

- Screen-reader announcements for connection status.
- Keyboard-only operation.
- Focus recovery following failed launches.
- Contrast and zoom.
- Accessible recording controls.
- Terminal usability on smaller displays.

A terminal application will naturally favor desktops. I would prioritize desktop keyboard usability over attempting to make every terminal workflow mobile-friendly.

———

# 8. YAML import versus administration screens

I disagree with one major direction in your TODO.md.

I would keep YAML import even after adding administration screens.

The current YAML model has substantial operational value.

It allows:

- Version-controlled infrastructure configuration.
- Peer review.
- Reproducible deployments.
- Environment replication.
- Recovery from configuration mistakes.
- Automated testing of tool definitions.
- Reviewing exactly what commands administrators are introducing.

These are particularly valuable for software that controls which executables users may run.

The current separation of database privileges is also a strong architectural feature. Giving the web gateway write access to tool definitions changes its trust model substantially.

### My preferred design

                  Configuration service
                          │
             ┌────────────┴────────────┐
             │                         │
         YAML import              Admin UI
             │                         │
             └────────────┬────────────┘
                          │
                 Shared validation
                          │
                 Versioned changes
                          │
                       Database

The database remains the runtime source of truth.

YAML becomes an import/export and deployment format.

The administration interface becomes another client of the same validation and configuration service.

I would support administrator permissions independently.

| Permission | Purpose |
|---|---|
| Manage users | Enable, disable and assign existing roles |
| Manage permissions | Grant access to existing tools |
| Manage tools | Define executable behavior |
| Approve tools | Approve privileged changes |
| View recordings | Inspect recorded sessions |
| Manage terminals | Terminate active sessions |
| View audit | Inspect historical changes |

Someone who can reset user access should not automatically be able to define arbitrary executable behavior.

## Improve the importer now

There are two smaller issues worth addressing even if you retain the current workflow temporarily.

An empty YAML object can be interpreted as an empty configuration, disabling users and tools and removing permissions.

I would add:

terminalia import tools.yaml --dry-run
terminalia export tools.yaml

And produce a meaningful change summary before applying major removals.

Also, ImportCommand.java currently reports that nothing changed on every transaction failure. An uncertain commit outcome does not justify that guarantee. Handle that exception separately and report that verification is required.

———

# 9. Testing strategy

The existing tests are unusually substantial for a one-day project.

The integration tests already cover several areas that frequently get neglected, including disconnection, replacement, backpressure and disabled users.

The main missing category is failure-oriented and concurrent testing.

I would add these tests in roughly this order.

| Priority | Test |
|---|---|
| P0 | More simultaneous backend starts than executor workers |
| P0 | Database outage during terminal startup |
| P0 | Termination during STARTING |
| P0 | Recording filesystem full during final flush |
| P0 | Sensitive values split across delayed output |
| P0 | Short sensitive parameters |
| P1 | Database loss during terminal completion |
| P1 | Process descendants surviving primary-process exit |
| P1 | Gateway shutdown during SSH connection establishment |
| P1 | Multiple simultaneous attachments |
| P1 | Crash during recording followed by restart |
| P1 | Recording retention during gateway downtime |
| P1 | Large paste into an application that ignores input |
| P2 | Browser reconnect with a full-screen terminal application |
| P2 | Large recording playback and repeated seeking |
| P2 | Real sudo and rootless Podman integration |
| P2 | Galera failover and consistency |

I would also introduce a repeatable browser test suite using Playwright or an equivalent browser automation framework.

The existing servesThePages() integration test verifies page delivery. Actual JavaScript execution and user interaction need separate coverage.

———

# 10. Practicality and deployment

## Is this worth pursuing?

Yes.

I think the strongest initial positioning is:

> A self-hosted gateway that gives authenticated users controlled, recorded access to existing command-line tools through their browser.

That is specific, understandable and useful.

I would resist expanding into a general-purpose infrastructure management platform too early.

## The single-gateway limitation is acceptable

Your TODO mentions potentially supporting multiple gateways.

I would leave that alone for now.

A single reasonably provisioned gateway supporting tens of concurrent interactive terminals is already useful for many internal organizations.

Horizontal scaling brings considerable additional complexity:

- Session ownership.
- Routing affinity.
- Distributed admission control.
- Process ownership and recovery.
- Recording storage coordination.
- Gateway failure detection.
- Cross-instance administrative termination.

Until you have an actual customer or deployment that needs this, the current single-instance design is a perfectly reasonable constraint.

## The MySQL dependency

MySQL/MariaDB makes sense for your existing ecosystem and expertise.

For smaller independent deployments, requiring a database server, a certificate infrastructure, a JDK, OS accounts and a separate transaction project makes the initial installation relatively involved.

The best immediate improvement is packaging.

I would aim for a development experience along these lines:

git clone ...
./gradlew build
./scripts/dev-setup.sh
./scripts/dev-run.sh

A production deployment should have a documented systemd service, database initialization procedure, configuration examples, backup procedure and health checks.

## Observability is missing

Before running Terminalia as a service, I would want metrics covering:

- Active and starting terminals.
- Terminals by backend.
- Launch duration and failure rate.
- Executor queue depth.
- Database pool utilization.
- Recording throughput and failures.
- Recording storage usage.
- Failed audit writes.
- Failed process cleanup.
- WebSocket disconnects and reconnects.
- Termination reasons.

A system like this can appear healthy at the HTTP level while being unable to start or correctly terminate tools.

Readiness checks should reflect its actual operational capabilities.

———

# 11. What I would do next

I would reorder the current TODO fairly substantially.

## Phase 1 — Correctness and reliability

- [ ] Eliminate executor starvation and synchronous future dependencies.
- [ ] Implement cancellation during startup.
- [ ] Resolve masking inconsistencies.
- [ ] Introduce explicit recording states.
- [ ] Handle failed recording finalization.
- [ ] Reconcile failed terminal persistence.
- [ ] Bound input by bytes.
- [ ] Add recording storage limits.
- [ ] Add corresponding regression tests.

## Phase 2 — Prove real-world execution

- [ ] Configure and test dedicated local accounts.
- [ ] Test actual rootless Podman.
- [ ] Verify process-tree cleanup.
- [ ] Deploy one genuinely useful operational tool.
- [ ] Exercise that tool with real users.
- [ ] Test simultaneous launches and sustained output.
- [ ] Add basic metrics and operational logging.

## Phase 3 — Improve the product

- [ ] Show termination reasons.
- [ ] Improve constrained parameter forms.
- [ ] Add timeout warnings.
- [ ] Improve replay performance.
- [ ] Add recording search.
- [ ] Include Gradle wrapper and reproducible dependency setup.
- [ ] Add configuration export and dry-run import.
- [ ] Automate browser testing.

## Phase 4 — Administration

- [ ] Add administration API.
- [ ] Separate administrative privileges.
- [ ] Share validation between YAML and UI.
- [ ] Record configuration revisions and before/after changes.
- [ ] Consider approval workflows for executable definitions.
- [ ] Add administration screens.

## Phase 5 — Production hardening

- [ ] Certificate revocation.
- [ ] Recording key rotation.
- [ ] Backup and recovery exercises.
- [ ] Formal security review.
- [ ] Load testing.
- [ ] Galera testing if required by the intended deployment.

———

# Final verdict

For something you and Opus put together yesterday, this is an unusually complete first version.

The strongest parts are the domain model, the permission semantics, the backend abstractions and the consistency between the implementation and design document.

The weakest parts are the interactions between asynchronous operations, failure recovery, process lifetime and the resource assumptions surrounding recordings.

Those are solvable problems. I don't see a reason to discard the architecture or rewrite the application.

My biggest recommendation is to deploy one real, restricted operational tool before building the administration interface.

Get a couple of people to use it for actual work. Watch how they start sessions, lose connections, discover permitted parameters, finish tasks and revisit recordings. That experience will tell you much more about the product's next steps than another round of speculative features.

I would keep developing Terminalia. It has a credible purpose, and the foundation is worth building on.