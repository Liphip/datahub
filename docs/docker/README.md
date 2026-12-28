# Containers and Deployment

Supported targets: a single node with Docker Compose, and Kubernetes (single-instance
infrastructure or the high-availability overlay). Docker Swarm is not supported (DEP-08). Status
per target: requirements specification, Appendix A (DEP-01, DEP-02, NFR-R1 – NFR-R11).

| Target | What it is | Redundancy |
|---|---|---|
| Docker Compose, installation (plus `docker/docker-compose.release.yml`) | Small single-node installations: HTTPS, generated passwords, no development services. See [installation](../operations/installation.md). | None, as below. |
| Docker Compose, development (`docker/docker-compose.dev.yml`) | Development and evaluation, with known passwords. Same service split as Kubernetes. | None: one broker, one database. Ingest survives a Kafka outage through the local spool, but not the loss of the node (NFR-R8). |
| Kubernetes (`docker/helm`) | Runtime roles as Deployments/StatefulSet; PostgreSQL, Kafka and Mosquitto as single instances. | Stateless roles scale and restart; infrastructure is single-instance. |
| Kubernetes with `highAvailability.enabled` | The infrastructure runs on CloudNativePG, Strimzi Kafka (RF 3, min ISR 2) and a RabbitMQ MQTT cluster. | Designed for no loss of acknowledged records when a node fails; not tried on a cluster. |

## Images

| Image | Built from | Content |
|---|---|---|
| `dataturntable/backend` | `backend/Dockerfile` | Quarkus application; the role is chosen with `DATATURNTABLE_RUNTIME_ROLE` |
| `dataturntable/frontend` | `docker/frontend.Dockerfile` | React build served by nginx |
| `dataturntable/docs` | `docker/docs.Dockerfile` (context: repository root) | Documentation site: `docs-site/` plus the `docs/` tree copied in at build time |
| Third-party | pinned tags in the Compose file and manifests | `timescale/timescaledb:2.30.1-pg18`, `apache/kafka:4.3.1`, `eclipse-mosquitto:2.0.22`, `nginx`, Prometheus, Loki, Alloy, Grafana, exporters |

Licences of every bundled image: [licenses.md](../development/licenses.md).

## Docker Compose

The multi-role stack is used for local development and testing:

```bash
./scripts/dev/generate-dev-keys.sh
docker compose -f docker/docker-compose.dev.yml up -d
docker compose -f docker/docker-compose.dev.yml ps          # wait for healthy
```

Services: `postgresql` (metadata), `pipeline-postgresql` (tenant data), `monitoring-postgresql`,
`dashboard-postgresql`, `kafka`, `mosquitto`, the four backend roles (`control-api`,
`public-api`, `ingest-edge`, `pipeline-executor`), `frontend`, `nginx` (gateway on port 80),
`docs`, and the monitoring stack (`prometheus`, `loki`, `alloy`, `grafana`, `dashboard-grafana`,
exporters, `cadvisor`). URLs and ports: [setup guide](../development/setup.md#full-stack-with-docker-compose).

The backend roles mount `../secrets/dev-keys` at `/keys`. Compose resolves relative bind paths
against the project directory (`docker/`), hence the `../`.

Troubleshooting:

```bash
docker compose -f docker/docker-compose.dev.yml logs -f control-api   # one service
docker compose -f docker/docker-compose.dev.yml up -d --build         # rebuild
docker compose -f docker/docker-compose.dev.yml down -v               # reset all data
```

## Kubernetes

One Helm chart, `docker/helm`: [installation on Kubernetes](../operations/kubernetes.md). It replaced the Kustomize files on
2026-12-28. The files both kinds of installation share (gateway, Mosquitto, Grafana, Loki, log processing) are in `docker/helm/files`,
because Helm reads only files inside a chart; Compose mounts them from there.
