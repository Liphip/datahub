# Installation with Docker Compose (DEP-01)

One server, reached over HTTPS, with its own passwords. The development stack (`docker-compose.dev.yml` alone) uses
known passwords and no encryption: do not use it for real data.

There is no redundancy. When the server is down, so is the platform (NFR-R8).

## Before you start

- A Linux server with Docker and Compose 2.24.4 or newer, `openssl`, and ports 80 and 443 free. Sizes were not measured;
  the whole stack with monitoring was run on 4 cores and 15 GB of memory.
- A name for the server, for example `data.example.com`, that the users' computers can resolve.
- Whoever can control Docker on the server controls everything in it. The platform needs access to Docker to run modules.

## Install

```bash
./scripts/install.sh data.example.com            # certificates of an own authority
cd docker && docker compose up -d --build
```

The script generates the keys and passwords, writes `docker/.env` and shows a setup code. Open `https://data.example.com/setup`,
create the first administrator and enter the code. Without it, whoever opened the address first would become administrator.

**Copy `docker/.env` and `secrets/keys/` to a safe place, apart from the backups.** Without `connector-config.key` a restored
installation cannot read its stored credentials.

Then: switch on daily backups under System, and send them [somewhere else than this server](backup-restore.md#set-up).

### Certificates

| Second argument of the script (`DT_TLS`) | Result |
| --- | --- |
| `internal` (default) | Caddy creates its own authority. Browsers warn until its certificate is trusted: `docker cp dataturntable-caddy:/data/caddy/pki/authorities/local/root.crt .` |
| `you@example.com` | Let's Encrypt, renewed automatically. The server must be reachable from the internet on ports 80 and 443. **Not tested here** |
| `"/certs/cert.pem /certs/key.pem"` | Your own files in `docker/certs/`. After replacing them: `docker compose restart caddy` |

## Settings

- `docker/.env`: address, certificates, passwords, identity provider (`DATATURNTABLE_OIDC_ENABLED`, `_ISSUER`, `_CLIENT_ID`,
  `_CLIENT_SECRET`), backup destination (`DATATURNTABLE_BACKUP_S3_*`). The callback for the identity provider is
  `https://<domain>/api/internal/v1/auth/oidc/login`.
- `docker/platform.env`: every other setting of the [configuration reference](../development/configuration-reference.md), one per
  line, for example `SMTP_HOST=mail.example.com` or `DATATURNTABLE_CONNECTORS_ALLOWED_NETWORKS=10.20.0.0/16`.

Apply both with `docker compose up -d`. The databases and Grafana take their passwords only when they are first created; changing
them in `docker/.env` later locks the platform out.

| Directory | Use |
| --- | --- |
| `DT_FILES_DIR` (default: a volume) | Files of FILE connectors, for example a mounted network share |
| `docker/jdbc-drivers/` | Drivers of JDBC engines that are not bundled. Restart `pipeline-executor` and `control-api` afterwards |

## MQTT

- `wss://<domain>/mqtt`: MQTT over WebSocket with the certificate of the platform.
- Port 1883 is not encrypted and listens on the server itself only. For devices in a trusted network set `DT_MQTT_ADDRESS` to the
  address of the server there. MQTT with TLS on port 8883 is not set up.

## Update

See [backup and upgrade](backup-restore.md#upgrade).

## From a development stack to an installation

Back up under System, copy the backup out, install as above on empty volumes, put `connector-config.key` of the old stack into
`secrets/keys/` before the first start, and [restore](backup-restore.md#restore). The restored Grafana has its old password then
(this last step was not tried):

```bash
docker exec dataturntable-dashboard-grafana grafana cli admin reset-admin-password "$(grep '^DT_GRAFANA_PASSWORD=' .env | cut -d= -f2)"
```
