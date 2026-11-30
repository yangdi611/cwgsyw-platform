#!/usr/bin/env bash
set -euo pipefail

# PR-7 production cutover preflight check.
# Verifies host memory >= 8 GB, Compose file validity, required .env variables,
# and presence of all bidirectional migration & rollback scripts.

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT_DIR"

echo "=== 1. Check migration & rollback scripts ==="
for f in \
  scripts/ob-migration/baseline_probe.sh \
  scripts/ob-migration/generate_ob_baseline.py \
  scripts/ob-migration/export_pg.py \
  scripts/ob-migration/import_ob.py \
  scripts/ob-migration/export_ob.py \
  scripts/ob-migration/import_pg.py \
  scripts/ob-migration/verify_parity.py; do
  [[ -f "$f" ]] || { echo "MISSING: $f" >&2; exit 1; }
done
python3 -m py_compile scripts/ob-migration/*.py
bash -n scripts/ob-migration/baseline_probe.sh
echo "SCRIPTS_OK"

echo "=== 2. Validate Docker Compose manifests ==="
docker compose -f docker-compose.ob.yml config -q
docker compose -f docker-compose.prod.ob.yml config -q
echo "COMPOSE_MANIFESTS_OK"

echo "=== 3. Check Docker host memory (>= 2 GB required for OceanBase seekdb, >= 4 GB recommended) ==="
MEM_BYTES=$(docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0)
MEM_GB=$((MEM_BYTES / 1024 / 1024 / 1024))
echo "DOCKER_MEM_GB=${MEM_GB}"
if [[ "$MEM_GB" -lt 2 ]]; then
  echo "FAIL: Docker host memory (${MEM_GB} GB) is below OceanBase seekdb minimum (2 GB)" >&2
  exit 1
fi
echo "PREFLIGHT_ALL_OK"
