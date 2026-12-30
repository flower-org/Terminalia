# TODO

## Replace the YAML import with admin screens

Users, roles, tools and permissions will be managed in the browser and live only in the database.

- [ ] Admin API in `api/openapi.yaml`: users, roles, tools, permissions
- [ ] A role flag for administrators, checked on every admin request
- [ ] Admin screens: create, edit and disable, with the checks `ImportFile` does now
- [ ] A way to create the first administrator on an empty database, without YAML
- [ ] Write every change to the audit log: who, what, before and after
- [ ] Protect tool changes. The gateway will need write access to the tool tables, so whoever controls an administrator's
      account or the gateway can decide what runs. Decide on: a second administrator's approval, a separate database
      account for admin requests, or both
- [ ] Show the names of secrets a tool can use, never their values
- [ ] Move the tests and `scripts/dev-setup.sh` off YAML
- [ ] Remove `ImportCommand`, `ImportFile`, the `import` command, `examples/*.yaml` and the YAML dependency
- [ ] Update `README.md` and `docs/DESIGN.md`

`application.yml` and `api/openapi.yaml` stay: they're Spring's settings and the API's definition.

## Run tools safely

- [ ] Run tools under their own accounts with `sudo`, and test it: only the command it builds is tested so far
- [ ] Document the `sudoers` rules, including `SETENV` for secrets and `/bin/kill`
- [ ] Test that tools under other accounts stay in their cgroup with `sudo`, and are killed there. `pam_systemd` in sudo's
      PAM configuration may move them out
- [ ] A systemd unit for the gateway, with `Delegate=yes`. Decide what it ends when the gateway stops, and test a hard
      crash with several terminals, tools running and processes detached from them
- [ ] After a crash without systemd, what tools had started keeps running. Look for the gateway's old cgroups at startup,
      once it can be told for sure whose they are
- [ ] Show in the API and the browser if processes were left running, not only in the audit log
- [ ] Limit each tool's memory, processor time and number of processes with its cgroup
- [ ] Test Podman for real once it's installed: launch, resize, end, cleanup after a crash, that its cgroup
      doesn't disturb it, that no container is left however
      `podman run` ends, also if it dies, and that nothing is pulled
- [ ] Tell a lost connection to a tool, such as SSH, from the normal end of its output. Both can look the same now, so
      such a recording can be marked complete
- [ ] Add the first real tool

## Browser

- [ ] The new tab stays blank while a tool is starting: show what it waits for there, with a Cancel button
- [ ] Cancel a paste that's waiting: drop what the browser still has, and say that the rest may still run. Decide what
      Ctrl+C does then, which waits behind the paste now. If it overtook it, the rest could go to another program
- [ ] A lost connection can cut a paste in half, and the first part still reaches the tool. The page only warns
- [ ] Limit how much input can wait in the browser
- [ ] Say that the connection to an SSH tool's host was lost, instead of "exit code -1". Try it with a real host
- [ ] Warn before the idle and maximum time run out, and say how long they are, also once a terminal was ended
- [ ] Test the import's message for tables that can't be created
- [ ] The form shows a numeric list of choices, such as a variant's limit [10, 20], as a range from its lowest to its
      highest (`Controllers.parameter`): the browser lets you enter 15, which the server refuses. Keep the discrete
      choices, for example as a list to pick from
- [ ] Tell a tab that's already open if its terminal is ended from elsewhere: it only ignores input until it has ended
- [ ] Automated tests of a real browser with a real gateway, such as a large paste to a slow tool, and reconnecting.
      `PagesTest` has only the pages, with a simulated gateway
- [ ] Refresh the list with one timer for all starting tools, and not while a refresh is still running

## Database

- [ ] Two GatewayIT tests fail now and then, when the five-minute cleanup of terminals that were saved but never started
      runs at the same time: `savesFailedEndsBeforeStopping` (MariaDB 11.4.5) and
      `supervisesTerminalsWhileTheDiskStalls` (MySQL 8.4.13). Each passes alone. The cleanup marks the test's terminals
      `FAILED`, which it shouldn't. Fix it before the final release verification
- [ ] The comment on `idx_parent_tool_started` in the schema still speaks of what a role allows of a zone or system.
      Recordings now go by tool; check which recording indexes the list still needs

- [ ] Test on a Galera cluster: conflicts, a member failing, reads right after writes
- [ ] Test on MySQL and Percona: only MariaDB is tested so far
- [ ] Separate database accounts with only the rights each needs
- [ ] Decide whether there will be several gateways. They need users routed to the gateway that has their terminal,
      limits counted across gateways, and cleanups that leave other gateways' terminals alone: the one at startup, and
      the one every 5 minutes for terminals that were saved but never started

## When the database is away

- [ ] Let users and administrators end running terminals. The gateway can't check who they are without the database, so
      design how to keep that check. Limits and stopping the gateway already work without it
- [ ] Save audit entries again if that failed, as for a terminal's end: attach, detach, and requests to end a terminal
      only go to the log now. Give each its id once, so that trying again can't save it twice
- [ ] Refuse new launches if too many ends can't be saved, or for too long. If only those writes fail, for example for
      lack of a permission, they pile up in memory. Never drop any
- [ ] Retry fairly: those that failed least go first, so a steady stream of new failures could keep an old one waiting
- [ ] Monitoring: how many changes aren't saved, since when, and how often that failed. The log has it every 30 seconds

## Before production

- [ ] Stop within a fixed time. Tools are hung up and killed one after the other now, each of which can take up to 30
      seconds. Do it at the same time, a few at once, up to a deadline for all, and log what's left. systemd does the rest. Include
      terminals whose tool has ended, but whose last output is still being read: their end can be lost now
- [ ] Measure looking for processes on a host with thousands of them, when tools start and when many end at once
- [ ] Certificate revocation: CRL or OCSP. Disabling a user already works
- [ ] Short-lived SSH certificates instead of one long-lived key per remote account
- [ ] Expired recordings while their disk isn't mounted: the missing file counts as deleted and the database row goes, so
      the file stays forever once the disk is back. Check that the storage is there first, and look for files without a row
- [ ] Load test
- [ ] Security review
