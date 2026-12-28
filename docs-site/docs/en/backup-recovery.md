# Backup and Recovery

## What is backed up

Everything durable lives in two PostgreSQL databases: the metadata database (tenants, users,
pipelines, connectors, secrets, metadata objects, audit events) and the pipeline data database
(readings and other tables pipelines write to). Nothing else needs a separate backup: there is no
file store (STR-08), and Kafka/Grafana state can be rebuilt.

System administrators create, schedule and restore backups under **System**. How to set up the destination, restore on a
new server and upgrade: see the *Backup and Restore* page in the developer section.

## Recovery drill

1. Install the same release on another machine, with the same encryption key (`connector-config.key`) and backup destination.
2. Restore the latest backup under **System**.
3. Log in and run one pipeline end to end.
4. Measure the restore time against your recovery time objective and record it.

## Status

Verified with Docker Compose. **Not** verified on Kubernetes.
