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
- [ ] Test Podman for real once it's installed: launch, resize, end, cleanup after a crash, and that nothing is pulled
- [ ] Tell a lost connection to a tool, such as SSH, from the normal end of its output. Both can look the same now, so
      such a recording can be marked complete
- [ ] Add the first real tool

## Browser

- [ ] The new tab stays blank while a tool is starting: show what it waits for there, with a Cancel button
- [ ] Refresh the list with one timer for all starting tools, and not while a refresh is still running

## Database

- [ ] Test on a Galera cluster: conflicts, a member failing, reads right after writes
- [ ] Test on MySQL and Percona: only MariaDB is tested so far
- [ ] Separate database accounts with only the rights each needs
- [ ] Decide whether there will be several gateways. They need users routed to the gateway that has their terminal,
      limits counted across gateways, and a startup cleanup that leaves other gateways' terminals alone

## Before production

- [ ] Certificate revocation: CRL or OCSP. Disabling a user already works
- [ ] Short-lived SSH certificates instead of one long-lived key per remote account
- [ ] Expired recordings while their disk isn't mounted: the missing file counts as deleted and the database row goes, so
      the file stays forever once the disk is back. Check that the storage is there first, and look for files without a row
- [ ] Load test
- [ ] Security review
