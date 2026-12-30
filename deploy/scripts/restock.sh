#!/usr/bin/env bash
set -euo pipefail

# Scheduled demo restock so public demo inventory does not stay sold out.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
if [[ -f "${DEPLOY_DIR}/.env" ]]; then
  set -a
  source "${DEPLOY_DIR}/.env"
  set +a
fi

echo "[restock] Topping up low-stock demo SKUs to at least 25 available units"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  psql -U "${POSTGRES_USER:-fulfillment}" -d "${POSTGRES_DB:-fulfillment}" -v ON_ERROR_STOP=1 \
  -c "UPDATE inventory SET on_hand = reserved + 25, updated_at = NOW() WHERE (on_hand - reserved) < 10;"
echo "[restock] Done."
