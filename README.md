# Terminalia

A web gateway to command-line tools. Users sign in with a client certificate, see the tools they have permission to run, and use them in a browser terminal. Sessions are recorded for replay.

How it works and why: [docs/DESIGN.md](docs/DESIGN.md). The API: [api/openapi.yaml](api/openapi.yaml).

## Build

Needs JDK 17 and Gradle 8.14. `flower-mysql-transactions` is a submodule.

```sh
git submodule update --init
gradle build
```

The Spring interfaces are generated from `api/openapi.yaml` into `build/` on every build.

`GatewayIT` tests the whole gateway against a real database, and is skipped without one. It replaces that database's users and tools, so give it one of its own:

```sh
TERMINALIA_MYSQL_HOST=127.0.0.1 gradle test   # also _DATABASE, _USER, _PASSWORD: terminalia by default
```

Some of these tests create a database of their own, such as `terminalia_empty_...`, or an account, and are skipped if the account may not. `UpgradeIT` upgrades databases of the previous version that it makes, `terminalia_upgrade_...`, with the same settings.

Two need a second node of the same Galera cluster, and are skipped without `TERMINALIA_MYSQL_HOST_2`.

`PagesTest` tests the pages in Firefox, without a gateway, and is skipped if there's no `firefox`.

One test needs a cgroup of its own, and is skipped otherwise: put `systemd-run --user --scope -p Delegate=yes` before `gradle --no-daemon test`.

## Try it

Needs an empty MySQL (8.0.21 or later) or MariaDB (10.2.6 or later) database. One of the previous version is refused until `upgrade` has brought it up to date: see [Upgrading](#upgrading). The tools here run as your own account, which is for development only: such a tool can read the gateway's keys.

```sh
scripts/dev-setup.sh        # certificates, keys and example tools, in dev/

export TERMINALIA_DATABASE_PASSWORD=...            # also _HOSTS, _NAME, _USER
export TERMINALIA_DATABASE_CREATESCHEMA=true
export TERMINALIA_LOCAL_ALLOWGATEWAYACCOUNT=true
export TERMINALIA_SECRETS_DIRECTORY=dev/secrets
export TERMINALIA_RECORDINGS_KEY=$(cat dev/recordings.key)

java -jar build/libs/Terminalia-0.1.0.jar import dev/tools.yaml
java -jar build/libs/Terminalia-0.1.0.jar
```

To get the configuration back as a file that `import` takes unchanged, with its revision: `java -jar build/libs/Terminalia-0.1.0.jar export tools.yaml`. Exports are of format 2, which has `format: 2` first. Only you can read the file. It has whatever credentials are written into definitions, so look at it before putting it in Git.

In your browser, import `dev/alice.p12` (password `terminalia`) as your certificate and `dev/server-ca.crt` as an authority. Then open <https://localhost:8443>. Remove both when you're done.

## Tools and roles

Users, roles, zones and tools are defined in one YAML file; [examples/tools.yaml](examples/tools.yaml) shows everything it can hold. Importing the file makes the database match: users that aren't in the file are disabled, zones, systems and tools are retired, and roles are deleted. If the connection to the database is lost at the last moment, the command can't tell whether the import took effect. It then says so and exits with code 3. Retrying an unchanged configuration writes nothing. While unversioned imports are allowed, retrying an unversioned file can undo changes made since the first attempt.

`import tools.yaml --preview` says what importing the file would change, and writes nothing, not even the tables of an empty database. It names what's added, changed, moved, retired or back, people disabled and roles deleted, who gains or loses admin rights, exceptions that are removed and what's inherited instead, which roles may launch a tool now or no longer, and how many recordings of others someone may now replay or download (up to "more than 1000"). The import prints the same. The preview exits with 1 if the import would refuse the file. It checks the schema's version, not that every table the import writes is there: if one is missing, the import fails and changes nothing.

A file exported with its `revision` can only be imported while that's still the configuration's revision, number and ID: otherwise something has changed since, which the file would undo. Export again, carry your changes over, preview, and import. A file without a revision is taken until the configuration is first changed in the browser. A new installation takes any file, and starts at revision 1.

Files of format 1, without a `format` line, are still taken: their launch settings and limits are written as launch rules and variants, as the upgrade writes those of a database, and refused if that would change who may launch what. The preview lists every variant made or used again. A tool such a file leaves out is retired, and keeps its launch rules as they are. Format 2 has the launch rules themselves, on zones, systems and tools, and variants: tools of their own that run what their base runs, with narrower parameters.

Define teams' areas under `zones`, with `systems` in them if you like, and give tools their `zone` and `system`: the start page then has a tab for each zone. All tools must be recorded, unless their zone has `recordingOptional: true`. Roles allow launches for a whole zone or system, or for single tools: see [Access control](docs/DESIGN.md#access-control).

Users can replay their own recordings, unless their zone has `ownReplay: false`. Roles can also allow downloads, which are files that aren't encrypted and don't expire, and access to other users' recordings: see [Rights to recordings](docs/DESIGN.md#rights-to-recordings).

Arguments can be constant, optional, flags or options with a value, and users can be shown the command: see [Arguments](docs/DESIGN.md#arguments).

Passwords and tokens that tools need go in files in `TERMINALIA_SECRETS_DIRECTORY`, and tools refer to them as `{secret:name}`. Terminalia shows `****` where a tool prints one, but can't catch every case, so give secrets only to tools you trust not to reveal them: see [Secrets](docs/DESIGN.md#secrets).

## Upgrading

A database of the previous version (8) is brought to this one (9) by `upgrade`, with the same settings as the gateway. It writes the launch settings and limits of roles as launch rules and variants, and refuses to write anything unless everyone may then launch exactly what they could, with the same limits. `upgrade --preview` prints the steps below, and what it would write, and changes nothing.

1. Stop every gateway, and turn off automatic restarts, for example with `systemctl disable --now`.
2. Stop any scheduled imports.
3. Take an export and a database backup.
4. Install the new JAR.
5. Run `upgrade --preview`, then `upgrade`, with an account that can create, alter and drop tables in the database.
6. Grant the gateway's account its privileges on the renamed table, start the new gateway, and turn restarts back on.

```sh
java -jar build/libs/Terminalia-0.1.0.jar upgrade --preview
java -jar build/libs/Terminalia-0.1.0.jar upgrade
```

- It needs MySQL 8, or MariaDB 10.6.1 or later, which change tables atomically, and refuses older servers: on those, export, and import into a new database of this version.
- It refuses while a gateway holds the database. Gateways, imports and exports of the previous version are kept out from its first step on, and gateways of this version until it has finished.
- `gateway_claims` becomes `gateway_leases`. On MySQL, privileges granted on the table itself don't follow it: grant the gateway's account `INSERT`, `UPDATE` and `DELETE` on `gateway_leases`, and, for the Admin pages, `DELETE` on `launch_role_rules`. The preview names the grants it can see on `gateway_claims`, or says that it can't see any.
- If it's interrupted, run it again: it continues where it stopped. Until it has written the launch rules, `upgrade --roll-back` undoes it instead, and can itself be run again if interrupted. Once they're written there's no going back but the backup, or importing the export into a new database of this version.
- It makes one revision of the configuration if the launch settings are written differently, and none if nothing changes, as for a database without launch settings. An export from before is then refused, as its revision is out of date, unless importing it would change nothing.
- It's verified on standalone MySQL 8.4.13 and MariaDB 11.4.5 servers, and on a two-node MariaDB 11.4.5 Galera cluster. On a cluster, run it against one member.

## Playing downloaded recordings

A recording downloaded as a web page plays in any browser. For one downloaded as a `.cast` file, choose *Open cast* on the start page. *Save player* in the tab that opens saves the player as a web page, `terminalia-player.html`, which plays such files without the gateway. So does [asciinema](https://docs.asciinema.org).

## Settings

Linux is the supported platform for production, with cgroups v2 and a kernel from 5.14 on. On other systems, ending everything a tool has started is best effort.

All settings, with their defaults, are in [TerminaliaProperties](src/main/java/com/terminalia/TerminaliaProperties.java). In production:

- Give the import its own database account. The gateway's needs `SELECT` on every table; `INSERT`, `UPDATE` and `DELETE` on `gateway_leases`, `terminals` and `recordings`; and `INSERT` on `recording_storage` and `audit_events`. To save people and roles in the Admin pages it also needs `INSERT`, `UPDATE` and `DELETE` on `users`, `user_roles` and `roles`, `DELETE` on `role_permissions` and `launch_role_rules`, which go with a removed role, `UPDATE` on `configuration`, and `INSERT` on `configuration_revisions` and `configuration_changes`. With `TERMINALIA_ADMIN_READONLY=true` it needs none of those, and nothing else is ever written by the gateway. On MySQL 8.0.21 the Admin pages also need `UPDATE`, `DELETE` or `LOCK TABLES` on `configuration`, as an export does.
- An export, and a preview, need only `SELECT` on `schema_version`, which they check first, and on `configuration`, `users`, `user_roles`, `roles`, `scopes`, `tools`, `tool_versions`, `role_permissions`, `launch_role_rules` and `launch_user_rules`; a preview also on `recordings` and `terminals`, to count recordings. On MySQL 8.0.21 they also need `UPDATE`, `DELETE` or `LOCK TABLES` on `configuration`, as their locking read there does; from 8.0.22 on, and on MariaDB, they don't.
- Name yourself in `TERMINALIA_IDENTITY_ADMIN`, as in your certificate, for the gateway and for the import. You can then always sign in as an admin, whatever has been imported. See [Admins](docs/DESIGN.md#admins).
- Admins find **Admin** beside their name. Its People page lists everyone, with each person's roles and what they may launch and replay, and why: which role, from which zone, system or tool, and with which limits. There admins add people and change their names, whether they're enabled, and their roles. Its Roles page lists each role with its members and what it allows. There admins add roles, change their descriptions and whether they make admins or manage all terminals, and remove them, with their memberships and all they allow; what a role allows still changes by import. Each save shows first what it does, asks to confirm someone becoming an admin, being disabled, which ends their terminals, seeing others' recordings, or a role being removed, with what each of its members loses, and is refused if something else has changed the configuration since. Once something is saved there, an import needs a file exported since: one without a revision is refused for good. Set `TERMINALIA_ADMIN_READONLY=true` for pages that only show, and a configuration that changes only by import.
- With systemd, set `Delegate=yes` in the gateway's unit, and `TERMINALIA_LOCAL_REQUIRECGROUPS=true`. Otherwise some of what a tool starts can keep running after its terminal has ended: see [Terminals](docs/DESIGN.md#terminal-lifecycle).
- Leave `TERMINALIA_LOCAL_ALLOWGATEWAYACCOUNT` off, and allow the tools' accounts in `sudoers`.
- On a Galera cluster, list its members in `TERMINALIA_DATABASE_HOSTS` and set `TERMINALIA_DATABASE_GALERA=true`.
- Run one gateway per database, as terminals live in its memory. A second one refuses to start. After a crash, the next start may wait up to 90 seconds to be sure that the old one is gone. A gateway that can't reach the database for about a minute ends its terminals and exits, so have systemd restart it (`Restart=on-failure`).
