# Deployment Guide (Zero Cost, Unattended)

Primary target: **Oracle Cloud Always Free Ampere A1 (ARM64)** — Free Tier account only (do **not** upgrade to Pay As You Go).
Fallback target: **Render Free + Neon Free Postgres + Upstash Free Redis**.

---

## Option A — Oracle Cloud Always Free Ampere A1 (Recommended)

### Verified Free Limits
- **Compute:** Up to **2 OCPUs** and **12 GB RAM total** (1,500 OCPU-hours / 9,000 GB-hours/month).
- **Object Storage:** **20 GB total** + 50,000 API calls/month in your **Home Region**.
- **Images used:** All pinned images (`eclipse-temurin:25-jre-noble`, `postgres:18-alpine`, `redis:8-alpine`, `caddy:2.11-alpine`) publish native `linux/arm64` builds.

### Steps Only You Can Do
1. Create an **Oracle Cloud Free Tier** account (stay on Free Tier, note your **Home Region**).
2. Provision **1 Ubuntu LTS Ampere A1 VM** (`VM.Standard.A1.Flex`, 2 OCPUs, 12 GB RAM max — or 1 OCPU / 6 GB RAM).
   - Enable **SSH key-only login** (disable password SSH).
   - In the OCI Security List / NSG, allow ingress **only** on TCP `22` (ideally your IP), `80`, and `443`. Never open `5432`, `6379`, or `8080`.
3. Create a free hostname on **DuckDNS** (e.g., `fulfillment-demo.duckdns.org`) and point it to the VM's public IPv4.
4. *(For off-VM backups)* In your **Home Region**:
   - Create an Object Storage bucket (`fulfillment-backups`, Standard tier, Private).
   - Generate an **S3 Customer Secret Key** under *Profile → User Settings → Customer Secret Keys*.
   - Run `rclone config` on the VM to configure remote `oci-backup` pointing to:
     `https://<namespace>.compat.objectstorage.<region>.oraclecloud.com`
5. Ensure the GitHub repo packages (`ghcr.io/santosh-engineer/order-fulfillment-engine`) are set to **Public** so the VM can pull without storing registry tokens.

### Unattended Setup & Rebuild (Single Script)
SSH into the fresh VM and run:

```bash
curl -fsSL https://raw.githubusercontent.com/santosh-engineer/Event-Driven-Order-Fulfillment-Engine/main/deploy/scripts/rebuild-vm.sh | bash
```

Fill in `~/fulfillment-engine/deploy/.env` (from `.env.prod.example`) with strong random values for `POSTGRES_PASSWORD`, `ADMIN_PASSWORD`, `WEBHOOK_SECRET`, `DUCKDNS_DOMAIN`, and optional `RCLONE_REMOTE=oci-backup:fulfillment-backups`. Re-run the script to pull images, restore the latest backup (if present), start Caddy + app + Postgres + Redis, and register nightly cron jobs:
- `02:00 UTC` — `backup.sh` (`pg_dump -Fc`, keep 7 days, copy off-VM via `rclone`)
- `03:00 UTC` — `cleanup.sh` (prune old published outbox rows, `XTRIM` Redis stream, `docker image prune`)
- `04:00 UTC` — `restock.sh` (top up demo SKUs below 10 available units)

### Testing Backup & Restore
Always verify backups by restoring into a scratch database:

```bash
cd ~/fulfillment-engine/deploy
./scripts/backup.sh
./scripts/restore.sh backups/fulfillment_<TIMESTAMP>.dump fulfillment_restore_test
```

Verify the table list, `flyway_schema_history`, and row counts printed at the end, then drop the scratch DB (`DROP DATABASE fulfillment_restore_test;`).

---

## Option B — Fallback: Render + Neon + Upstash (Zero Cost)

Use this only if Oracle A1 capacity is unavailable in your region.

### Verified Free Tier Limits
| Service | Limit | Behavior |
| :--- | :--- | :--- |
| **Render Free Web Service** | 0.1 CPU, 512 MB RAM, 750 hrs/mo | Sleeps after **15 min idle** (~50s cold start). *Do NOT add keep-alive pings.* |
| **Neon Free Postgres** | 1 GB storage, 100 CU-hrs/mo, 5 GB egress | Scales to zero after 5 min idle (does **not** expire after 30 days, unlike Render Postgres). |
| **Upstash Free Redis** | 250 MB data, **500,000 cmds/mo**, 10 GB BW | Single free DB. |

### Configuration
1. Create a Neon Postgres project and copy its JDBC URL (`DATABASE_URL`).
2. Create an Upstash Redis database and copy its TLS URL (`REDIS_URL`, `rediss://...`).
3. Create a Render Free Web Service connected to this GitHub repo (uses the root `Dockerfile`, which already embeds the built React frontend!).
4. Set environment variables on Render:
   - `SPRING_PROFILES_ACTIVE=free-tier`
   - `DATABASE_URL`, `REDIS_URL`, `ADMIN_PASSWORD`, `WEBHOOK_SECRET`
5. Note: `application-free-tier.yml` tunes `OUTBOX_POLL_MS=60000`, `WORKER_POLL_MS=30000`, and `WORKER_STREAM_BLOCK_MS=25000` so Redis usage stays well under Upstash's **500,000 commands/month** limit. In the dashboard top bar, switch polling to **15s** or **Manual**.
