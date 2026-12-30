#!/usr/bin/env bash
set -euo pipefail

# Nightly PostgreSQL backup with 7-day local retention and optional off-VM copy via rclone.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKUP_DIR="${BACKUP_DIR:-${DEPLOY_DIR}/backups}"
RETENTION_DAYS="${RETENTION_DAYS:-7}"

if [[ -f "${DEPLOY_DIR}/.env" ]]; then
  set -a
  source "${DEPLOY_DIR}/.env"
  set +a
fi

mkdir -p "${BACKUP_DIR}"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_FILE="${BACKUP_DIR}/fulfillment_${TIMESTAMP}.dump"

echo "[backup] Dumping database ${POSTGRES_DB:-fulfillment} to ${OUT_FILE}"
docker compose -f "${DEPLOY_DIR}/compose.prod.yml" exec -T postgres \
  pg_dump -U "${POSTGRES_USER:-fulfillment}" -d "${POSTGRES_DB:-fulfillment}" -Fc > "${OUT_FILE}"

# Basic sanity check: non-empty dump
if [[ ! -s "${OUT_FILE}" ]]; then
  echo "[backup] ERROR: Backup file is empty!" >&2
  rm -f "${OUT_FILE}"
  exit 1
fi

echo "[backup] Pruning local backups older than ${RETENTION_DAYS} days"
find "${BACKUP_DIR}" -name "fulfillment_*.dump" -type f -mtime +"${RETENTION_DAYS}" -delete

if [[ -n "${RCLONE_REMOTE:-}" ]]; then
  echo "[backup] Copying backup off-VM to ${RCLONE_REMOTE}"
  rclone copy "${OUT_FILE}" "${RCLONE_REMOTE}" --checksum
  echo "[backup] Pruning remote backups older than ${RETENTION_DAYS} days"
  rclone delete --min-age "${RETENTION_DAYS}d" "${RCLONE_REMOTE}"
else
  echo "[backup] RCLONE_REMOTE not set; skipping off-VM upload"
fi

echo "[backup] Done: ${OUT_FILE}"
