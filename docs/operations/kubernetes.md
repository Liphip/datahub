# Installation on Kubernetes

The Helm chart `docker/helm` installs the platform with everything it needs: databases, Kafka, MQTT broker, both Grafanas,
metrics and logs. One installation per namespace. For a single server, [Docker Compose](installation.md) is simpler.

**State (2026-12-28):** installed on a test cluster with one node (k3s 1.34), where pipelines, modules, package installs, both Grafanas,
metrics, logs and restarts worked. Not tried: several nodes, high availability, an ingress controller, autoscaling, backups, upgrades,
load. See [what was tested](#what-was-tested).

## You need

- Kubernetes 1.30 or later with a default storage class.
- **A network plugin that enforces NetworkPolicy** (Calico, Cilium, or the one in k3s). The code of your users runs in the cluster, and
  only such a policy keeps it away from the databases. Every module checks this before it starts and refuses to run otherwise.
- An ingress controller, whichever you like, and a certificate for the domain.
- The images of the platform in a registry the cluster can reach: `backend/Dockerfile`, `docker/frontend.Dockerfile`,
  `docker/docs.Dockerfile` and `docker/module-runtime.Dockerfile`. CI pushes backend and frontend to GHCR from `main`.
- About 4 CPU cores and 12 GB of memory for the smallest installation with one copy of everything.

## Install

1. Create the namespace and the Secrets with keys and passwords. **Keep a copy of them** (the script prints the command): without
   `dataturntable-keys` stored credentials cannot be decrypted, and the databases take their passwords only when first created.

   ```bash
   ./scripts/install-kubernetes.sh data.example.com
   ```

2. Write your values. All of them are described in `docker/helm/values.yaml`; this is what you usually need:

   ```yaml
   domain: data.example.com
   ingress:
     className: traefik
     tls: {clusterIssuer: letsencrypt}     # cert-manager; or put a certificate into the Secret dataturntable-tls
   images:
     backend: {repository: registry.example.com/dataturntable/backend, digest: "sha256:…"}
     frontend: {repository: registry.example.com/dataturntable/frontend, digest: "sha256:…"}
     docs: {repository: registry.example.com/dataturntable/docs, digest: "sha256:…"}
     moduleRuntime: {repository: registry.example.com/dataturntable/module-runtime, digest: "sha256:…"}
   ```

3. Install, wait until all pods are ready, and open `https://data.example.com/setup`. Helm prints how to read the setup code.

   ```bash
   helm upgrade --install dataturntable docker/helm --namespace dataturntable --values values.yaml
   ```

In the first minute the backends restart a few times until the databases accept connections.

**Settings** of the [configuration reference](../development/configuration-reference.md) go under `platform:` by the name of their
environment variable. Confidential ones, such as `DATATURNTABLE_OIDC_CLIENT_SECRET` or `DATATURNTABLE_BACKUP_S3_*`, belong in a Secret:

```bash
kubectl -n dataturntable create secret generic dataturntable-platform --from-env-file=platform.env
kubectl -n dataturntable rollout restart deployment,statefulset
```

## Modules

A module runs in a pod of its own without network, cluster rights, or a writable file system except `/tmp`. The executor talks to it
over its standard input and output, and keeps some pods ready (`modules.warmPods`). A pod that ran a module of one tenant never runs
one of another.

- **Packages** a module asks for are installed once by a separate pod, which may only reach the package index, and are then mounted
  read-only. With several nodes, `modules.packages` needs a storage class that supports `ReadWriteMany`; with the default
  `ReadWriteOnce` all modules with packages run on one node.
- **The number of processes** in a pod can only be limited for the whole node (`podPidsLimit` of the kubelet). Set it, for example to
  1024: without it one module can use up the processes of a node.
- `dataturntable.docker.allow-network` has no effect: modules never have a network here.
- The input and output of a module pass through the container logs of the node until the pod is deleted. They are not collected.

## High availability

`highAvailability.enabled: true` replaces the single databases, Kafka and Mosquitto by three copies each, run by operators that must be
installed first: [CloudNativePG](https://cloudnative-pg.io), [Strimzi](https://strimzi.io) (watching the namespace) and the
[RabbitMQ Cluster Operator](https://github.com/rabbitmq/cluster-operator). **Decide before the first installation**; nothing moves the data.

| Failure | Effect |
| --- | --- |
| PostgreSQL primary | A synchronous standby takes over, so no commit is lost. Ingest does not use the database and goes on; executors retry for up to 10 minutes |
| Kafka broker | Three copies, two must confirm. Ingest answers `503` only while fewer than two are in sync |
| RabbitMQ node | Queued messages of persistent sessions survive (quorum queues); clients reconnect |
| Executor | Its records go to the others. Finished runs are skipped, the interrupted one starts again |
| Ingest pod with MQTT connections | Another one takes over the connector |

This is the design. No failure was tried on a cluster. Known limits:

- The platform does not manage the users of RabbitMQ. Enter the account from the Secret `mqtt-default-user` in the connectors.
- The database accounts may not create databases, so restoring a backup of the platform does not work. Use the backups of CloudNativePG.
- The PostgreSQL image has no TimescaleDB, which the platform does not need so far.
- The aliases of the operators' services assume the cluster domain `cluster.local`.

## Upgrade, remove

Make a backup, push the new images, change the values and run the `helm upgrade` command again. `helm uninstall` keeps the volumes and
the Secrets; delete them yourself when the data may go.

## What was tested

| | |
| --- | --- |
| Test cluster, one node | Setup with code, ingest, runs with several modules, `query_fn`, an input of 700 KB, a module that fails, one that needs too much memory, package install, no way from a module to database, Kafka, cluster API or internet, refusal without NetworkPolicy, crash of the executor, restart of Kafka and Mosquitto, sign-in to both Grafanas, metrics, logs |
| Only accepted by the API server | High availability (against the schemas of CloudNativePG 1.31, Strimzi 1.4, RabbitMQ Cluster Operator 2.23), autoscaling, ingress, LoadBalancer for MQTT |
| Failed there because of the test machine | node-exporter (needs `/` as shared mount, as systemd sets it up) |
| Not tried | Everything else, in particular several nodes, a real ingress controller, backups to S3, upgrades, the released images (the test used the same code on simpler ones) |
