#!/usr/bin/env bash
set -Eeuo pipefail

# Automated, self-healing PostgreSQL 16 -> OceanBase seekdb cutover script.
# Designed to run either manually on the server or automatically once from
# .github/workflows/deploy.yml via GitHub Actions Secrets.
#
# Guarantees:
# 1. Pre-flight + image pre-pull finish BEFORE stopping live nginx/backend.
# 2. ./data/postgres is NEVER modified or deleted (preserved untouched for 7 days).
# 3. Exclusive lock prevents overlapping cutover runs; .env updates use atomic replace.
# 4. PostgreSQL is stopped before seekdb + JVM cold-boot so PG, seekdb, and JVM are
#    never resident in RAM simultaneously on 2-4 GB hosts; PG is started briefly only
#    for read-only parity comparison while OB backend JVM is stopped.
# 5. Any ERR/INT/TERM/HUP during the cutover window triggers automatic Tier-1 rollback
#    to PG 16 using --pull never (no registry dependency during rollback).
# 6. Traffic only switches to seekdb after verify_parity.py outputs
#    VERIFY_PARITY_100_PERCENT_PASS across all 160 tables.

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT_DIR"

MARKER_FILE="./data/.ob_seekdb_cutover_completed"
LOCK_FILE="./data/.ob_seekdb_cutover.lock"
TS="$(date +%Y%m%d-%H%M%S)"
DUMP_DIR="/tmp/pg2ob-${TS}"
CUTOVER_ACTIVE=0

log() {
  printf '[ob-cutover %s] %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"
}

wait_container_healthy() {
  local cid="$1"
  local label="$2"
  local timeout_sec="$3"
  local elapsed=0
  while (( elapsed < timeout_sec )); do
    local status
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || echo "missing")"
    if [[ "$status" == "healthy" ]]; then
      log "${label} is healthy (${elapsed}s)"
      return 0
    fi
    if [[ "$status" == "exited" || "$status" == "dead" || "$status" == "missing" ]]; then
      log "ERROR: ${label} entered terminal state: ${status}" >&2
      docker logs --tail 80 "$cid" >&2 || true
      return 1
    fi
    sleep 3
    elapsed=$((elapsed + 3))
  done
  log "ERROR: Timed out waiting for ${label} to become healthy after ${timeout_sec}s" >&2
  docker logs --tail 80 "$cid" >&2 || true
  return 1
}

rollback_to_pg() {
  local reason="${1:-unknown}"
  trap - ERR INT TERM HUP
  set +e
  if [[ "$CUTOVER_ACTIVE" -ne 1 ]]; then
    exit 1
  fi
  CUTOVER_ACTIVE=0
  log "!!! CUTOVER ABORTED (${reason}) — executing automatic Tier-1 rollback to PostgreSQL 16 !!!"
  docker compose -f docker-compose.prod.ob.yml stop nginx frontend backend oceanbase >/dev/null 2>&1 || true
  docker compose -f docker-compose.prod.ob.yml rm -f oceanbase >/dev/null 2>&1 || true
  if [[ -d "./data/seekdb" ]]; then
    mv "./data/seekdb" "./data/seekdb_failed_${TS}" 2>/dev/null || true
  fi

  local rollback_ok=1
  if ! docker compose -f docker-compose.prod.yml up -d --no-build --pull never postgres redis minio backend frontend nginx; then
    log "ERROR: docker compose up failed during PG rollback" >&2
    rollback_ok=0
  else
    local pg_be
    pg_be="$(docker compose -f docker-compose.prod.yml ps -q backend 2>/dev/null || true)"
    if [[ -z "$pg_be" ]] || ! wait_container_healthy "$pg_be" "PG rollback backend" 120; then
      log "ERROR: PG rollback backend did not become healthy" >&2
      rollback_ok=0
    fi
  fi

  rm -rf "${DUMP_DIR}" 2>/dev/null || true
  if [[ "$rollback_ok" -eq 1 ]]; then
    log "AUTO_ROLLBACK_TO_PG_DONE (./data/postgres preserved untouched)"
  else
    log "AUTO_ROLLBACK_TO_PG_FAILED (manual intervention required; ./data/postgres preserved untouched)" >&2
  fi
  exit 1
}

mkdir -p ./data
if command -v flock >/dev/null 2>&1; then
  exec 9>"$LOCK_FILE"
  if ! flock -n 9; then
    log "ERROR: Another cutover process holds ${LOCK_FILE}; aborting duplicate run" >&2
    exit 1
  fi
fi

if [[ -f "$MARKER_FILE" ]]; then
  log "Cutover marker ${MARKER_FILE} already exists — nothing to do."
  exit 0
fi

log "=== Phase 0: Pre-flight checks (zero downtime) ==="
[[ -f ".env" ]] || { log "ERROR: .env file not found in ${ROOT_DIR}" >&2; exit 1; }
[[ -d "./data/postgres" ]] || { log "ERROR: ./data/postgres not found; refusing cutover" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { log "ERROR: python3 is required for migration scripts" >&2; exit 1; }

if [[ -d "./data/seekdb" ]] && [[ -n "$(ls -A ./data/seekdb 2>/dev/null || true)" ]]; then
  log "ERROR: ./data/seekdb already exists and is non-empty without ${MARKER_FILE}; inspect manually before retrying" >&2
  exit 1
fi

bash scripts/ob-migration/cutover_preflight.sh

log "Ensuring OB_* variables exist in .env atomically (preserving all existing POSTGRES_* keys)..."
python3 - <<'PY'
import os, secrets, shutil, tempfile

env_path = ".env"
with open(env_path, "r", encoding="utf-8") as f:
    raw = f.read()

lines = raw.splitlines()
kv = {}
for ln in lines:
    s = ln.strip()
    if not s or s.startswith("#") or "=" not in s:
        continue
    k, v = s.split("=", 1)
    kv[k.strip()] = v.strip().strip('"').strip("'")

defaults = [
    ("OB_DB", "cwgsyw_platform"),
    ("OB_USER", "root"),
    ("OB_PASSWORD", secrets.token_hex(24)),
    ("OB_MEMORY_LIMIT", "2G"),
    ("OB_DATAFILE_SIZE", "2G"),
    ("OB_DATAFILE_MAXSIZE", "20G"),
    ("OB_LOG_DISK_SIZE", "2G"),
]

added = []
new_lines = list(lines)
for k, val in defaults:
    if k not in kv or kv[k] == "":
        replaced = False
        for i, ln in enumerate(new_lines):
            if ln.strip().startswith(f"{k}="):
                new_lines[i] = f"{k}={val}"
                replaced = True
                break
        if not replaced:
            new_lines.append(f"{k}={val}")
        added.append(k)

if added:
    fd, tmp_path = tempfile.mkstemp(prefix=".env.ob-cutover.", dir=".")
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as tf:
            tf.write("\n".join(new_lines) + "\n")
            tf.flush()
            os.fsync(tf.fileno())
        shutil.copymode(env_path, tmp_path)
        os.replace(tmp_path, env_path)
    except Exception:
        if os.path.exists(tmp_path):
            os.unlink(tmp_path)
        raise
    print("ENV_ADDED_KEYS=" + ",".join(added))
else:
    print("ENV_OB_KEYS_ALREADY_SET")
PY

set -a
# Load only required keys safely without shell-evaluating arbitrary characters in .env
eval "$(python3 - <<'PY'
import shlex

want = {"POSTGRES_USER", "POSTGRES_DB", "OB_DB", "OB_USER", "OB_PASSWORD", "REDIS_PASSWORD"}
vals = {}
with open(".env", "r", encoding="utf-8") as f:
    for raw in f:
        s = raw.strip()
        if not s or s.startswith("#") or "=" not in s:
            continue
        k, v = s.split("=", 1)
        k = k.strip()
        if k in want:
            v = v.strip()
            if len(v) >= 2 and ((v[0] == v[-1] == '"') or (v[0] == v[-1] == "'")):
                v = v[1:-1]
            vals[k] = v
for k, v in vals.items():
    print(f"{k}={shlex.quote(v)}")
PY
)"
set +a

: "${POSTGRES_USER:?POSTGRES_USER missing in .env}"
: "${POSTGRES_DB:?POSTGRES_DB missing in .env}"
: "${OB_PASSWORD:?OB_PASSWORD missing in .env}"

PG_CID="$(docker compose -f docker-compose.prod.yml ps -q --status running postgres)"
if [[ -z "$PG_CID" ]]; then
  log "ERROR: PostgreSQL container is not running under docker-compose.prod.yml" >&2
  exit 1
fi
docker exec "$PG_CID" pg_isready -U "${POSTGRES_USER}" -d "${POSTGRES_DB}"

log "Disk check:"
df -h .
du -sh ./data/postgres || true

log "Pre-pulling OceanBase seekdb, backend, and frontend images while live PG stays up..."
docker compose -f docker-compose.prod.ob.yml pull oceanbase backend frontend

mkdir -p ./data/seekdb

log "=== Phase 1: Entering maintenance window (auto-rollback armed for ERR/INT/TERM/HUP) ==="
CUTOVER_ACTIVE=1
trap 'rollback_to_pg "ERR at line ${LINENO}"' ERR
trap 'rollback_to_pg "SIGNAL INT"' INT
trap 'rollback_to_pg "SIGNAL TERM"' TERM
trap 'rollback_to_pg "SIGNAL HUP"' HUP

log "1/9 Stopping nginx and PG backend to freeze writes..."
docker compose -f docker-compose.prod.yml stop nginx backend

log "2/9 Exporting full PostgreSQL 16 snapshot to ${DUMP_DIR}..."
python3 scripts/ob-migration/export_pg.py \
  --pg-container "${PG_CID}" \
  --pg-user "${POSTGRES_USER}" \
  --pg-db "${POSTGRES_DB}" \
  --out-dir "${DUMP_DIR}"

log "3/9 Temporarily stopping PG container before starting seekdb + JVM cold-boot (avoids dual-DB + JVM RAM overlap)..."
docker compose -f docker-compose.prod.yml stop postgres

log "4/9 Starting OceanBase seekdb container..."
docker compose -f docker-compose.prod.ob.yml up -d --pull never oceanbase
OB_CID="$(docker compose -f docker-compose.prod.ob.yml ps -q oceanbase)"
[[ -n "$OB_CID" ]] || { log "ERROR: oceanbase container ID empty" >&2; false; }
wait_container_healthy "$OB_CID" "OceanBase seekdb" 180

log "5/9 Cold-booting OB backend to initialize 162 tables, 40 triggers, and 2 procedures..."
docker compose -f docker-compose.prod.ob.yml up -d --no-build --pull never backend
BE_CID="$(docker compose -f docker-compose.prod.ob.yml ps -q backend)"
[[ -n "$BE_CID" ]] || { log "ERROR: OB backend container ID empty" >&2; false; }
wait_container_healthy "$BE_CID" "OB schema-init backend" 240

log "6/9 Stopping OB backend before loading historical PG snapshot..."
docker compose -f docker-compose.prod.ob.yml stop backend

log "7/9 Importing PG snapshot into OceanBase seekdb and rebuilding triggers..."
python3 scripts/ob-migration/import_ob.py \
  --ob-container "${OB_CID}" \
  --ob-user "${OB_USER:-root}" \
  --ob-password "${OB_PASSWORD}" \
  --ob-db "${OB_DB:-cwgsyw_platform}" \
  --in-dir "${DUMP_DIR}" \
  --triggers-sql backend/src/main/resources/db/migration-ob/V3__init_ob_triggers.sql

log "8/9 Briefly starting PG container (while JVM is stopped) for 160-table parity verification (pg2ob gate)..."
docker compose -f docker-compose.prod.yml up -d --pull never postgres
PG_CID="$(docker compose -f docker-compose.prod.yml ps -q postgres)"
wait_container_healthy "$PG_CID" "PG parity read-only check" 60

PARITY_OUT="$(python3 scripts/ob-migration/verify_parity.py \
  --direction pg2ob \
  --pg-container "${PG_CID}" \
  --pg-user "${POSTGRES_USER}" \
  --pg-db "${POSTGRES_DB}" \
  --ob-container "${OB_CID}" \
  --ob-user "${OB_USER:-root}" \
  --ob-password "${OB_PASSWORD}" \
  --ob-db "${OB_DB:-cwgsyw_platform}")"
echo "${PARITY_OUT}"
echo "${PARITY_OUT}" | grep -q "VERIFY_PARITY_100_PERCENT_PASS"

log "9/9 Parity 100% passed — sealing PG container (keeping ./data/postgres untouched for 7 days) and switching traffic to seekdb..."
docker compose -f docker-compose.prod.yml stop postgres

docker compose -f docker-compose.prod.ob.yml up -d --pull never redis minio
docker compose -f docker-compose.prod.ob.yml up -d --no-build --pull never backend frontend nginx
BE_CID="$(docker compose -f docker-compose.prod.ob.yml ps -q backend)"
wait_container_healthy "$BE_CID" "OB live backend" 180

HEALTH_BODY="$(docker compose -f docker-compose.prod.ob.yml exec -T backend wget -qO- http://localhost:8080/actuator/health)"
echo "BACKEND_HEALTH=${HEALTH_BODY}"
echo "${HEALTH_BODY}" | grep -q '"UP"'

# Write marker atomically BEFORE disarming rollback trap so a write failure cannot leave state ambiguous
MARKER_TMP="${MARKER_FILE}.tmp.${TS}"
cat > "$MARKER_TMP" <<EOF
cutover_completed_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)
git_sha=$(git rev-parse HEAD 2>/dev/null || echo unknown)
ob_image=oceanbase/seekdb:1.4.0-100000172026082615
pg_cold_backup_retained=./data/postgres
EOF
mv "$MARKER_TMP" "$MARKER_FILE"

trap - ERR INT TERM HUP
CUTOVER_ACTIVE=0

# Flush stale PG-era sessions only after OB backend is confirmed UP and marker is persisted
if [[ -n "${REDIS_PASSWORD:-}" ]]; then
  if ! docker compose -f docker-compose.prod.ob.yml exec -T redis redis-cli -a "${REDIS_PASSWORD}" --no-auth-warning FLUSHDB >/dev/null; then
    log "WARNING: Redis FLUSHDB failed after cutover; stale sessions may require manual flush" >&2
  fi
fi

rm -rf "${DUMP_DIR}"

log "=== Cutover verification summary ==="
docker compose -f docker-compose.prod.ob.yml ps
docker stats --no-stream --format 'table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}\t{{.MemPerc}}' "$OB_CID" "$BE_CID" || true
du -sh ./data/postgres ./data/seekdb || true
log "CUTOVER_TO_SEEKDB_100_PERCENT_SUCCESS"
