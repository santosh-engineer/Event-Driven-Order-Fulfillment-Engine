#!/usr/bin/env bash
set -euo pipefail

# Scheduled maintenance: prune old published outbox rows, trim acknowledged
# Redis stream entries, and remove unused Docker images.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
if [[ -f "${DEPLOY_DIR}/.env" ]]; then
  set -a
  source "${DEPLOY_DIR}/.env"
  set +a
fi

echo "[cleanup] Deleting published outbox_events older than 7 days"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  psql -U "${POSTGRES_USER:-fulfillment}" -d "${POSTGRES_DB:-fulfillment}" -v ON_ERROR_STOP=1 \
  -c "DELETE FROM outbox_events WHERE published_at IS NOT NULL AND published_at < NOW() - INTERVAL '7 days';"

echo "[cleanup] Trimming Redis stream fulfillment:jobs to ~1000 recent entries"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T redis \
  redis-cli XTRIM fulfillment:jobs MAXLEN ~ 1000 || true

echo "[cleanup] Pruning unused Docker images"
docker image prune -f
echo "[cleanup] Done."
