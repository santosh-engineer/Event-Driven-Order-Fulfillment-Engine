#!/usr/bin/env bash
set -euo pipefail

# Restores a pg_dump custom-format archive into the target PostgreSQL container
# and verifies table presence and Flyway migration history.
# Usage: ./restore.sh /path/to/fulfillment_YYYYMMDDTHHMMSSZ.dump [target_db]

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <backup.dump> [target_db]" >&2
  exit 1
fi

DUMP_FILE="$1"
if [[ ! -s "${DUMP_FILE}" ]]; then
  echo "[restore] ERROR: Dump file does not exist or is empty: ${DUMP_FILE}" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
if [[ -f "${DEPLOY_DIR}/.env" ]]; then
  set -a
  source "${DEPLOY_DIR}/.env"
  set +a
fi

PG_USER="${POSTGRES_USER:-fulfillment}"
TARGET_DB="${2:-${POSTGRES_DB:-fulfillment}}"

echo "[restore] Restoring ${DUMP_FILE} into database ${TARGET_DB}"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  psql -U "${PG_USER}" -d postgres -v ON_ERROR_STOP=1 \
  -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '${TARGET_DB}' AND pid <> pg_backend_pid();" \
  -c "DROP DATABASE IF EXISTS \"${TARGET_DB}\";" \
  -c "CREATE DATABASE \"${TARGET_DB}\" OWNER \"${PG_USER}\";"

docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  pg_restore -U "${PG_USER}" -d "${TARGET_DB}" --no-owner --exit-on-error < "${DUMP_FILE}"

echo "[restore] Verifying restored tables and Flyway history"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  psql -U "${PG_USER}" -d "${TARGET_DB}" -v ON_ERROR_STOP=1 -c "\dt" \
  -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;" \
  -c "SELECT 'orders' AS table_name, COUNT(*) FROM orders UNION ALL SELECT 'inventory', COUNT(*) FROM inventory UNION ALL SELECT 'order_event_logs', COUNT(*) FROM order_event_logs;"

echo "[restore] Restore verified successfully."
