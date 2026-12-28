#!/usr/bin/env bash
# Prepares an installation on Kubernetes: creates the namespace and, in it, the Secrets with the keys and
# passwords that the Helm chart (docker/helm) needs. Existing Secrets are never changed.
#
# Usage: ./scripts/install-kubernetes.sh <domain> [<namespace>]
#   <domain>     name under which users open the platform, for example data.example.com
#   <namespace>  default: dataturntable
#
# Uses the current context of kubectl. See docs/operations/kubernetes.md.
set -euo pipefail

DOMAIN="${1:-}"
NAMESPACE="${2:-dataturntable}"
[[ "${DOMAIN}" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] || { sed -n '5,8p' "$0" >&2; exit 1; }
for tool in kubectl openssl; do command -v "${tool}" >/dev/null || { echo "${tool} is required" >&2; exit 1; }; done

umask 077
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
k() { kubectl --namespace "${NAMESPACE}" "$@"; }
# Files instead of arguments, which other users of this computer could read.
secret() { openssl rand -hex 24 | tr -d '\n' > "${work}/$1"; }
missing() { [[ -z "$(k get secret "$1" --ignore-not-found --output name)" ]]; }

[[ -n "$(kubectl get namespace "${NAMESPACE}" --ignore-not-found --output name)" ]] || kubectl create namespace "${NAMESPACE}"

if missing dataturntable-keys; then
  openssl rand -base64 32 > "${work}/connector-config.key"
  openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out "${work}/signing.pem"
  openssl pkey -in "${work}/signing.pem" -pubout -out "${work}/public.pem"
  k create secret generic dataturntable-keys --from-file="${work}/connector-config.key" \
    --from-file="${work}/signing.pem" --from-file="${work}/public.pem"
fi
if missing dataturntable-secrets; then
  secret grafana-password; secret grafana-secret-key; secret mqtt-admin-password
  openssl rand -hex 6 | tr -d '\n' > "${work}/setup-code"
  k create secret generic dataturntable-secrets --from-file="${work}/grafana-password" \
    --from-file="${work}/grafana-secret-key" --from-file="${work}/mqtt-admin-password" --from-file="${work}/setup-code"
fi
for account in app:dataturntable pipeline:pipeline_data monitoring:monitoring dashboard:dashboard; do
  name="${account%%:*}-db-credentials"
  if missing "${name}"; then
    printf '%s' "${account#*:}" > "${work}/username"
    secret password
    k create secret generic "${name}" --type=kubernetes.io/basic-auth \
      --from-file="${work}/username" --from-file="${work}/password"
  fi
done

cat <<TEXT

The Secrets are in the namespace ${NAMESPACE}. Keep a copy of them in a safe place, apart from the backups:
without them neither the databases nor the stored credentials can be read.
  kubectl -n ${NAMESPACE} get secret dataturntable-keys dataturntable-secrets app-db-credentials \\
    pipeline-db-credentials monitoring-db-credentials dashboard-db-credentials -o yaml > <safe place>

Install:
  helm upgrade --install dataturntable docker/helm --namespace ${NAMESPACE} --set domain=${DOMAIN} --values <your values>
TEXT
