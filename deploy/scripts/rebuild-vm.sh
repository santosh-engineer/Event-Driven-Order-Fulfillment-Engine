#!/usr/bin/env bash
set -euo pipefail

# Rebuilds a fresh Ubuntu LTS (ARM64) VM from the public GitHub repo and optional latest backup.
# Run as a user with sudo privileges:
#   curl -fsSL https://raw.githubusercontent.com/santosh-engineer/Event-Driven-Order-Fulfillment-Engine/main/deploy/scripts/rebuild-vm.sh | bash

REPO_URL="${REPO_URL:-https://github.com/santosh-engineer/Event-Driven-Order-Fulfillment-Engine.git}"
INSTALL_DIR="${INSTALL_DIR:-$HOME/fulfillment-engine}"

echo "[rebuild] Updating packages and installing prerequisites"
sudo apt-get update -y
sudo apt-get install -y ca-certificates curl git rclone ufw

if ! command -v docker >/dev/null 2>&1; then
  echo "[rebuild] Installing Docker Engine and Compose plugin"
  curl -fsSL https://get.docker.com | sudo sh
  sudo usermod -aG docker "$USER"
fi

echo "[rebuild] Configuring firewall (SSH, HTTP 80, HTTPS 443 only)"
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw --force enable

if [[ ! -d "${INSTALL_DIR}" ]]; then
  git clone "${REPO_URL}" "${INSTALL_DIR}"
else
  git -C "${INSTALL_DIR}" pull --ff-only
fi

cd "${INSTALL_DIR}/deploy"
chmod +x scripts/*.sh

if [[ ! -f .env ]]; then
  cp .env.prod.example .env
  echo "[rebuild] Created ${INSTALL_DIR}/deploy/.env — fill in secrets and re-run:"
  echo "  docker compose -f ${INSTALL_DIR}/deploy/compose.prod.yml up -d"
  exit 0
fi

set -a
source .env
set +a

docker compose -f compose.prod.yml pull
docker compose -f compose.prod.yml up -d postgres redis

if [[ -n "${RCLONE_REMOTE:-}" ]]; then
  LATEST="$(rclone lsf "${RCLONE_REMOTE}" --include 'fulfillment_*.dump' | sort | tail -n 1 || true)"
  if [[ -n "${LATEST}" ]]; then
    mkdir -p backups
    echo "[rebuild] Downloading latest backup: ${LATEST}"
    rclone copyto "${RCLONE_REMOTE}/${LATEST}" "backups/${LATEST}"
    echo "[rebuild] Waiting for PostgreSQL health before restore..."
    sleep 10
    ./scripts/restore.sh "backups/${LATEST}"
  fi
fi

docker compose -f compose.prod.yml up -d app caddy

# Install unattended nightly cron jobs (backup 02:00 UTC, cleanup 03:00 UTC, restock 04:00 UTC)
(crontab -l 2>/dev/null | grep -v "${INSTALL_DIR}/deploy/scripts/" || true; \
  echo "0 2 * * * ${INSTALL_DIR}/deploy/scripts/backup.sh >> ${INSTALL_DIR}/deploy/backup.log 2>&1"; \
  echo "0 3 * * * ${INSTALL_DIR}/deploy/scripts/cleanup.sh >> ${INSTALL_DIR}/deploy/cleanup.log 2>&1"; \
  echo "0 4 * * * ${INSTALL_DIR}/deploy/scripts/restock.sh >> ${INSTALL_DIR}/deploy/restock.log 2>&1" \
) | crontab -

echo "[rebuild] Complete! Visit https://${DUCKDNS_DOMAIN}"
