#!/usr/bin/env bash
# Restores a backup of the platform when the control API cannot do it itself, for example because
# it does not start. Otherwise use System > Backups, which keeps the current databases.
#
# Usage: ./scripts/backup/restore.sh <backup-dir>
#
# <backup-dir> holds platform.dump, pipeline-data.dump and manifest.json. From the Compose volume:
#   docker cp dataturntable-control-api:/data/backups/<id> .
# This DELETES the current contents of both databases. Stop the backend services first, start the
# release named in manifest.json ("version") afterwards. See docs/operations/backup-restore.md.
set -euo pipefail

BACKUP_DIR="${1:?Usage: restore.sh <backup-dir>}"
MANIFEST="${BACKUP_DIR}/manifest.json"
[[ -f "${MANIFEST}" ]] || { echo "ERROR: ${MANIFEST} is missing: not a complete backup" >&2; exit 1; }

# value <database> <jq filter>
value() { jq -r --arg database "$1" ".files[] | select(.database == \$database) | $2" "${MANIFEST}"; }

for database in platform pipeline-data; do
  echo "$(value "${database}" .sha256)  ${BACKUP_DIR}/${database}.dump" | sha256sum -c -
done

restore() {
  local label="$1" container="$2" name="$3" user="$4"
  sql() { docker exec -i "${container}" psql -q -v ON_ERROR_STOP=1 -U "${user}" -d "$1"; }
  echo "==> Restoring ${name} in ${container}"
  # Roles own the tables of the tenants but are not part of a dump.
  value "${label}" '.roles[]' | while read -r role; do
    [[ "${role}" =~ ^[A-Za-z0-9_-]+$ ]] || { echo "ERROR: unexpected role name" >&2; exit 1; }
    echo "SELECT 'CREATE ROLE \"${role}\" NOLOGIN' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '${role}') \gexec"
  done | sql postgres
  sql postgres <<SQL
DROP DATABASE IF EXISTS "${name}" WITH (FORCE);
CREATE DATABASE "${name}" TEMPLATE template0;
SQL
  # TimescaleDB must not work on the tables while they are loaded.
  echo 'CREATE EXTENSION IF NOT EXISTS timescaledb; SELECT timescaledb_pre_restore();' | sql "${name}" >/dev/null
  docker exec -i "${container}" pg_restore -U "${user}" -d "${name}" --exit-on-error < "${BACKUP_DIR}/${label}.dump"
  echo 'SELECT timescaledb_post_restore(); ANALYZE;' | sql "${name}" >/dev/null
}

restore platform "${PRIMARY_DB_CONTAINER:-dataturntable-postgres}" "${PRIMARY_DB_NAME:-dataturntable}" "${PRIMARY_DB_USER:-dataturntable}"
restore pipeline-data "${PIPELINE_DB_CONTAINER:-dataturntable-pipeline-postgres}" "${PIPELINE_DB_NAME:-pipeline_data}" "${PIPELINE_DB_USER:-pipeline_data}"
echo "==> Done. Start the backend services and check the tenants and the latest data."
