# Backup, restore and upgrade (OPS-02, OPS-03, NFR-R11)

A backup holds three PostgreSQL databases: the platform database (tenants, users, pipelines, connectors, secrets,
metadata objects, audit events), the pipeline data, and the dashboards that users built in Grafana. Backups are managed in the UI under **System**, by
system administrators.

## Set up

The control API writes backups to one of two destinations:

| Destination | Setting |
| --- | --- |
| Directory | `DATATURNTABLE_BACKUP_DIR`. Docker Compose uses the volume `backups` by default |
| Storage with the S3 interface | `DATATURNTABLE_BACKUP_S3_BUCKET` and the other `DATATURNTABLE_BACKUP_S3_*` settings, with `DATATURNTABLE_BACKUP_DIR` set to empty. One dump can have at most 5 GiB there |

**The Compose volume is on the same machine as the databases.** It protects against mistakes, not against losing the
machine. Use S3 storage elsewhere, or copy the volume elsewhere.

Then switch on the daily backup under System. Only scheduled backups are removed when there are more than the number to
keep; manual ones stay until they are deleted. A failed or missed scheduled backup is a platform health alert (ALT-13).

**Keep a copy of the encryption key somewhere else.** Stored credentials are encrypted with it and it is not in the backup:
with Docker Compose `secrets/keys/connector-config.key` (development stack: `secrets/dev-keys/`), otherwise `CONNECTOR_CONFIG_KEY`.
Without it a restored installation cannot use them.

## Restore

System > Backups > Restore, and type the id of the backup. The platform

1. checks the checksums,
2. loads the dumps into new databases next to the current ones, creating missing tenant roles,
3. exchanges the databases when all are complete. Requests fail for one or two seconds.

If anything fails before step 3, nothing has changed. The replaced databases stay on the server as
`<name>_before_<time>` and accept no connections. Remove them once the restored data is checked, because they need as much
space as before:

```sql
DROP DATABASE "dataturntable_before_20261228t174622z";
```

To go back to one instead, stop the backend services, rename the databases and allow connections again
(`ALTER DATABASE … WITH ALLOW_CONNECTIONS true`).

**On a new server:** install the same release with the same `docker/.env` and keys, give it the same destination, create
the first administrator, and restore. The accounts are those of the backup afterwards.

**When the control API does not start:** `scripts/backup/restore.sh <backup-dir>` does the same from the shell of the
Compose host. It replaces the databases without keeping them.

After every restore, check the number of tenants, users and pipelines and the time of the latest readings.

## Upgrade

Upgrades run on the server, not in the UI: with Docker Compose the control API would have to replace itself, and nothing
would be left to bring the old version back if that fails.

1. System > Back up now.
2. Get the new release, then `cd docker && docker compose up -d --build` (development stack: with `-f docker-compose.dev.yml`). Database migrations run at
   the start of the control API.
3. Check under System that every component is running, and its version.

**Going back:** start the previous release and restore the backup from step 1. A release only restores backups with its own
database structure; an older backup is restored with its release and upgraded from there.

## What is not in a backup

- Records on their way: in Kafka, in the ingest spool and in the queue of the MQTT broker (`mosquitto-data`). Stop the
  sources and let the pipelines finish first if a backup must contain everything.
- The monitoring Grafana. Its dashboards come with the release; changes made there by hand are lost.
- `docker/.env` and the keys.
- Dashboards, in backups made before 2026-12-28 and on Kubernetes (`DATATURNTABLE_BACKUP_DASHBOARDS_*` is not set there).
  Restoring such a backup leaves the current dashboards as they are.
- Everything since the last backup. There is no continuous archiving (point-in-time recovery).

## What was tested

| Topology | State |
| --- | --- |
| Docker Compose | Backup, restore while running, and the shell script on 2026-12-28, with TimescaleDB. `BackupRestoreTest` repeats it on PostgreSQL in CI, including lost tenant roles and a damaged file. Only with small databases |
| Kubernetes, single node (`docker/k8s`) | Prepared for S3 storage (keys `backup-s3-*` of the secret `dataturntable-secrets`), **never run on a cluster** |
| Kubernetes, HA (`docker/k8s-ha`) | The database accounts there may not create databases, so the restore does not work. Use the backups of CloudNativePG; not set up |

## Deleted tenants

Deleting a tenant removes its configuration, run history and the accounts that belong to no other tenant at once, and its
pipeline data about ten minutes later. It is still in older backups: delete manual backups made before, and keep scheduled ones
for 30 days at most when a deletion must be complete by then. The audit trail keeps the names of users and actions until its
retention ends (`DATATURNTABLE_RETENTION_AUDIT_EVENTS_DAYS`).
