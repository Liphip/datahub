#!/usr/bin/env bash
# Prepares a Docker Compose installation for real use: generates the keys and passwords and writes
# docker/.env. Existing keys and an existing docker/.env are never changed.
#
# Usage: ./scripts/install.sh <domain> [<tls>]
#   <domain>  name under which users open the platform, for example data.example.com
#   <tls>     internal             certificates of an own authority (default); browsers warn until it is trusted
#             you@example.com      Let's Encrypt; the domain must be reachable from the internet on ports 80 and 443
#             "/certs/c.pem /certs/k.pem"  own certificate and key, placed in docker/certs/
#
# See docs/operations/installation.md.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

DOMAIN="${1:-}"
TLS="${2:-internal}"
[[ "${DOMAIN}" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] || { sed -n '5,10p' "$0" >&2; exit 1; }
[[ "${TLS}" == internal || "${TLS}" == *@* || "${TLS}" =~ ^/certs/[^\ ]+\ /certs/[^\ ]+$ ]] || { echo "Unknown value for <tls>: ${TLS}" >&2; exit 1; }
command -v openssl >/dev/null || { echo "openssl is required" >&2; exit 1; }
[[ ! -e docker/.env ]] || { echo "docker/.env exists already. Edit it, or remove it to start over with new passwords and empty volumes." >&2; exit 1; }

umask 077
mkdir -p secrets/keys docker/certs docker/jdbc-drivers
if [[ ! -s secrets/keys/connector-config.key ]]; then
  openssl rand -base64 32 > secrets/keys/connector-config.key
fi
if [[ ! -s secrets/keys/signing.pem ]]; then
  openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out secrets/keys/signing.pem
  openssl pkey -in secrets/keys/signing.pem -pubout -out secrets/keys/public.pem
fi

secret() { openssl rand -hex 24; }
SETUP_CODE="$(openssl rand -hex 6)"
cat > docker/.env <<ENV
# Written by scripts/install.sh. Holds passwords: keep a copy of this file and of secrets/keys/ in a safe
# place, apart from the backups. The databases take their passwords only when they are first created.
COMPOSE_FILE=docker-compose.dev.yml:docker-compose.release.yml
DT_DOMAIN=${DOMAIN}
DT_TLS=${TLS}
DT_KEYS_DIR=../secrets/keys

DT_DB_PASSWORD=$(secret)
DT_PIPELINE_DB_PASSWORD=$(secret)
DT_MONITORING_DB_PASSWORD=$(secret)
DT_DASHBOARD_DB_PASSWORD=$(secret)
DT_GRAFANA_PASSWORD=$(secret)
DT_GRAFANA_SECRET_KEY=$(secret)
MQTT_ADMIN_PASSWORD=$(secret)

# Asked for when the first administrator is created.
DATATURNTABLE_SETUP_CODE=${SETUP_CODE}

# Address on which the MQTT broker listens without encryption, for devices in a trusted network.
#DT_MQTT_ADDRESS=127.0.0.1
ENV

cat <<TEXT
Wrote docker/.env and secrets/keys/. Keep copies of both in a safe place, apart from the backups.

Start:        cd docker && docker compose up -d --build
Then open:    https://${DOMAIN}/setup
Setup code:   ${SETUP_CODE}
TEXT
