# Terminalia

A web gateway to command-line tools. Users sign in with a client certificate, see the tools they have permission to run, and use them in a browser terminal. Sessions are recorded for replay.

How it works and why: [docs/DESIGN.md](docs/DESIGN.md). The API: [api/openapi.yaml](api/openapi.yaml).

## Build

Needs JDK 17, Gradle 8.14 and `flower-mysql-transactions`, either as a submodule here or in a Poplavok checkout beside this repository.

```sh
gradle build
```

The Spring interfaces are generated from `api/openapi.yaml` into `build/` on every build.

`GatewayIT` tests the whole gateway against a real database, and is skipped without one. It replaces that database's users and tools, so give it one of its own:

```sh
TERMINALIA_MYSQL_HOST=127.0.0.1 gradle test   # also _DATABASE, _USER, _PASSWORD: terminalia by default
```

## Try it

Needs an empty MySQL or MariaDB database. The tools here run as your own account, which is for development only: such a tool can read the gateway's keys.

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

In your browser, import `dev/alice.p12` (password `terminalia`) as your certificate and `dev/server-ca.crt` as an authority. Then open <https://localhost:8443>. Remove both when you're done.

## Tools and permissions

Users, roles, tools and permissions are defined in one YAML file; [examples/tools.yaml](examples/tools.yaml) shows everything it can hold. Importing it makes the database match: users and tools that aren't in the file are disabled.

Passwords and tokens that tools need go in files in `TERMINALIA_SECRETS_DIRECTORY`, and tools refer to them as `{secret:name}`. Terminalia shows `****` where a tool prints one, but can't catch every case, so give secrets only to tools you trust not to reveal them: see [Secrets](docs/DESIGN.md#secrets).

## Settings

All settings, with their defaults, are in [TerminaliaProperties](src/main/java/com/terminalia/TerminaliaProperties.java). In production:

- Give the import its own database account. The gateway's needs no write access to `users`, `roles`, `user_roles`, `tools` or `tool_permissions`, and only `SELECT` and `INSERT` on `audit_events`.
- Leave `TERMINALIA_LOCAL_ALLOWGATEWAYACCOUNT` off, and allow the tools' accounts in `sudoers`.
- On a Galera cluster, list its members in `TERMINALIA_DATABASE_HOSTS` and set `TERMINALIA_DATABASE_GALERA=true`.
- Run one gateway per database: terminals live in its memory.
