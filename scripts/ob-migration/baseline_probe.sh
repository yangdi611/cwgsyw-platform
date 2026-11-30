#!/usr/bin/env bash
set -euo pipefail

# Measure P50/P95 query latency for the 7 core queries on PostgreSQL 16 or OceanBase CE (481d1ee48 baseline).
# Usage:
#   ./scripts/ob-migration/baseline_probe.sh --engine pg --container ob-mig-pg16 --user platform_user --db cwgsyw_v113 --iterations 50
#   ./scripts/ob-migration/baseline_probe.sh --engine ob --container ob-mig-ce --user root@cwgsyw --password "" --db cwgsyw_ob_live --iterations 50

ENGINE=""
CONTAINER=""
USER_NAME=""
PASSWORD=""
DB_NAME="cwgsyw_platform"
ITERATIONS=50
TENANT_ID="default"
POOL_ID=1
RACK_ID=2
LAYOUT_ID=1

while [[ $# -gt 0 ]]; do
  case "$1" in
    --engine) ENGINE="$2"; shift 2 ;;
    --container) CONTAINER="$2"; shift 2 ;;
    --user) USER_NAME="$2"; shift 2 ;;
    --password) PASSWORD="$2"; shift 2 ;;
    --db) DB_NAME="$2"; shift 2 ;;
    --iterations) ITERATIONS="$2"; shift 2 ;;
    --tenant-id) TENANT_ID="$2"; shift 2 ;;
    --pool-id) POOL_ID="$2"; shift 2 ;;
    --rack-id) RACK_ID="$2"; shift 2 ;;
    --layout-id) LAYOUT_ID="$2"; shift 2 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

if [[ "$ENGINE" != "pg" && "$ENGINE" != "ob" ]]; then
  echo "Error: --engine must be pg or ob" >&2
  exit 2
fi
if [[ -z "$CONTAINER" || -z "$USER_NAME" ]]; then
  echo "Error: --container and --user are required" >&2
  exit 2
fi

python3 - "$ENGINE" "$CONTAINER" "$USER_NAME" "$PASSWORD" "$DB_NAME" "$ITERATIONS" "$TENANT_ID" "$POOL_ID" "$RACK_ID" "$LAYOUT_ID" <<'PY'
import math, subprocess, sys, time

engine, container, user, password, db, iterations, tenant_id, pool_id, rack_id, layout_id = sys.argv[1:11]
iterations = int(iterations)

if engine == "pg":
    queries = {
        "q1_cmdb_attrs_search": f"""
            SELECT id, model_id, name FROM ci_instance
            WHERE tenant_id = '{tenant_id}' AND NOT is_deleted AND attrs::text ILIKE '%10.20.%'
            ORDER BY id DESC LIMIT 20;
        """,
        "q2_resource_pool_workers": f"""
            SELECT
              COUNT(*) FILTER (WHERE COALESCE(h.attrs->>'node_role','worker') = 'worker') AS worker_count,
              COUNT(*) FILTER (WHERE COALESCE(h.attrs->>'node_role','worker') = 'worker'
                                 AND COALESCE(h.attrs->>'scheduling_state','schedulable') = 'schedulable') AS schedulable_worker_count,
              COALESCE(SUM((h.attrs->>'cpu_cores')::int) FILTER (WHERE COALESCE(h.attrs->>'node_role','worker') = 'worker'), 0) AS worker_cpu_cores,
              COALESCE(SUM((h.attrs->>'mem_gb')::int) FILTER (WHERE COALESCE(h.attrs->>'node_role','worker') = 'worker'), 0) AS worker_memory_gb
            FROM ci_instance_rel r
            JOIN ci_association_def d ON d.def_id = r.def_id AND NOT d.is_deleted
            JOIN ci_instance h ON h.id = r.src_id AND NOT h.is_deleted
            WHERE r.dst_id = {pool_id} AND r.tenant_id = '{tenant_id}' AND NOT r.is_deleted
              AND d.def_id = 'host_belong_resource_pool';
        """,
        "q3_rack_members": f"""
            SELECT i.id, i.model_id, i.name, i.status, m.color, m.display_name,
                   NULLIF(i.attrs->>'u_start','')::int AS uStart,
                   NULLIF(i.attrs->>'u_end','')::int AS uEnd,
                   i.attrs->>'asset_no' AS assetNo,
                   i.attrs->>'inner_ip' AS innerIp,
                   i.attrs->>'sn' AS sn
            FROM ci_instance_rel r
            JOIN ci_instance i ON i.id = r.dst_id AND NOT i.is_deleted
            JOIN ci_model m ON m.tenant_id = r.tenant_id AND m.model_id = i.model_id AND NOT m.is_deleted
            WHERE r.src_id = {rack_id} AND r.tenant_id = '{tenant_id}' AND NOT r.is_deleted
              AND r.def_id LIKE 'rack_contains_%'
            ORDER BY uStart NULLS LAST, i.name;
        """,
        "q4_wiki_search": f"""
            SELECT id, space_id, title,
                   CASE WHEN title ILIKE '%oceanbase%' THEN title
                        ELSE substring(content, greatest(1, position('oceanbase' in content)-50), 100) END AS highlight,
                   updated_at
            FROM wiki_page
            WHERE tenant_id = '{tenant_id}' AND is_deleted = FALSE AND status = 'published'
              AND (title ILIKE '%oceanbase%' OR content ILIKE '%oceanbase%')
            ORDER BY updated_at DESC LIMIT 20 OFFSET 0;
        """,
        "q5_audit_log_page": f"""
            SELECT * FROM audit_log
            WHERE tenant_id = '{tenant_id}'
              AND ('cmdb'::varchar IS NULL OR module = 'cmdb'::varchar)
              AND created_at >= '2026-01-01'::timestamp
              AND created_at < ('2026-12-31'::date + INTERVAL '1 day')::timestamp
            ORDER BY created_at DESC LIMIT 20 OFFSET 0;
        """,
        "q6_spatial_runtime_rows": f"""
            SELECT b.element_id AS "elementId", ci.id AS "ciInstanceId", ci.name AS "ciName", ci.model_id AS "ciModelId", ci.status AS "ciStatus",
                   COALESCE(alerts.active_alert_count, 0) AS "activeAlertCount", alerts.highest_severity AS "highestSeverity",
                   COALESCE((ci.attrs->>'rack_height_u')::int, 42) AS "heightU",
                   COALESCE(members.used_u, 0) AS "usedU", COALESCE(members.device_count, 0) AS "deviceCount"
            FROM ci_spatial_layout layout
            JOIN ci_spatial_binding b ON b.layout_version_id = layout.published_version_id AND b.tenant_id = layout.tenant_id
            LEFT JOIN ci_instance ci ON ci.id = b.ci_instance_id AND ci.tenant_id = b.tenant_id AND NOT ci.is_deleted
            LEFT JOIN LATERAL (
                SELECT COUNT(*) FILTER (WHERE alert.status = 'firing') AS active_alert_count,
                       (ARRAY_AGG(alert.severity ORDER BY CASE alert.severity WHEN 'critical' THEN 1 WHEN 'warning' THEN 2 ELSE 3 END))[1] AS highest_severity
                FROM cmdb_alert alert
                WHERE alert.tenant_id = b.tenant_id AND alert.ci_instance_id = b.ci_instance_id AND NOT alert.is_deleted AND alert.status = 'firing'
            ) alerts ON true
            LEFT JOIN LATERAL (
                SELECT COUNT(*) AS device_count,
                       COALESCE(SUM(GREATEST(0, LEAST(COALESCE((ci.attrs->>'rack_height_u')::int, 42), NULLIF(member.attrs->>'u_end','')::int)
                            - GREATEST(1, NULLIF(member.attrs->>'u_start','')::int) + 1)), 0) AS used_u
                FROM ci_instance_rel rel
                JOIN ci_instance member ON member.id = rel.dst_id AND member.tenant_id = rel.tenant_id AND NOT member.is_deleted
                WHERE rel.tenant_id = b.tenant_id AND NOT rel.is_deleted AND rel.src_id = b.ci_instance_id AND rel.def_id LIKE 'rack_contains_%'
            ) members ON b.element_type = 'RACK_SLOT'
            WHERE layout.id = {layout_id} AND layout.tenant_id = '{tenant_id}' AND NOT layout.is_deleted
              AND layout.published_version_id IS NOT NULL;
        """,
        "q7_group_inventory_audit": """
            SELECT trigger.tgname AS trigger_name, source.relname AS table_name, function.proname AS function_name
            FROM pg_trigger trigger
            JOIN pg_class source ON source.oid = trigger.tgrelid
            JOIN pg_proc function ON function.oid = trigger.tgfoid
            WHERE NOT trigger.tgisinternal
              AND trigger.tgname LIKE 'trg_%_active_group%';
        """,
    }
else:
    queries = {
        "q1_cmdb_attrs_search": f"""
            SELECT id, model_id, name FROM ci_instance
            WHERE tenant_id = '{tenant_id}' AND is_deleted = 0 AND LOWER(CAST(attrs AS CHAR)) LIKE '%10.20.%'
            ORDER BY id DESC LIMIT 20;
        """,
        "q2_resource_pool_workers": f"""
            SELECT
              SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker' THEN 1 ELSE 0 END) AS worker_count,
              SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                        AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.scheduling_state')), 'schedulable') = 'schedulable' THEN 1 ELSE 0 END) AS schedulable_worker_count,
              COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                        THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.cpu_cores')) AS SIGNED) ELSE 0 END), 0) AS worker_cpu_cores,
              COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                        THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.mem_gb')) AS SIGNED) ELSE 0 END), 0) AS worker_memory_gb
            FROM ci_instance_rel r
            JOIN ci_association_def d ON d.def_id = r.def_id AND d.is_deleted = 0
            JOIN ci_instance h ON h.id = r.src_id AND h.is_deleted = 0
            WHERE r.dst_id = {pool_id} AND r.tenant_id = '{tenant_id}' AND r.is_deleted = 0
              AND d.def_id = 'host_belong_resource_pool';
        """,
        "q3_rack_members": f"""
            SELECT i.id, i.model_id, i.name, i.status, m.color, m.display_name,
                   CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.u_start')), '') AS SIGNED) AS uStart,
                   CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.u_end')), '') AS SIGNED) AS uEnd,
                   JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.asset_no')) AS assetNo,
                   JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.inner_ip')) AS innerIp,
                   JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.sn')) AS sn
            FROM ci_instance_rel r
            JOIN ci_instance i ON i.id = r.dst_id AND i.is_deleted = 0
            JOIN ci_model m ON m.tenant_id = r.tenant_id AND m.model_id = i.model_id AND m.is_deleted = 0
            WHERE r.src_id = {rack_id} AND r.tenant_id = '{tenant_id}' AND r.is_deleted = 0
              AND r.def_id LIKE 'rack_contains_%'
            ORDER BY (uStart IS NULL) ASC, uStart ASC, i.name;
        """,
        "q4_wiki_search": f"""
            SELECT id, space_id, title,
                   CASE WHEN LOWER(title) LIKE '%oceanbase%' THEN title
                        ELSE SUBSTRING(content, GREATEST(1, LOCATE('oceanbase', LOWER(content)) - 50), 100) END AS highlight,
                   updated_at
            FROM wiki_page
            WHERE tenant_id = '{tenant_id}' AND is_deleted = 0 AND status = 'published'
              AND (LOWER(title) LIKE '%oceanbase%' OR LOWER(content) LIKE '%oceanbase%')
            ORDER BY updated_at DESC LIMIT 20 OFFSET 0;
        """,
        "q5_audit_log_page": f"""
            SELECT * FROM audit_log
            WHERE tenant_id = '{tenant_id}'
              AND module = 'cmdb'
              AND created_at >= STR_TO_DATE('2026-01-01', '%Y-%m-%d')
              AND created_at < DATE_ADD(STR_TO_DATE('2026-12-31', '%Y-%m-%d'), INTERVAL 1 DAY)
            ORDER BY created_at DESC LIMIT 20 OFFSET 0;
        """,
        "q6_spatial_runtime_rows": f"""
            SELECT b.element_id AS elementId, ci.id AS ciInstanceId, ci.name AS ciName, ci.model_id AS ciModelId, ci.status AS ciStatus,
                   COALESCE(alerts.active_alert_count, 0) AS activeAlertCount,
                   CASE alerts.min_severity_rank WHEN 1 THEN 'critical' WHEN 2 THEN 'warning' WHEN 3 THEN 'info' ELSE NULL END AS highestSeverity,
                   COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(ci.attrs, '$.rack_height_u')), '') AS SIGNED), 42) AS heightU,
                   COALESCE(members.used_u, 0) AS usedU, COALESCE(members.device_count, 0) AS deviceCount
            FROM ci_spatial_layout layout
            JOIN ci_spatial_binding b ON b.layout_version_id = layout.published_version_id AND b.tenant_id = layout.tenant_id
            LEFT JOIN ci_instance ci ON ci.id = b.ci_instance_id AND ci.tenant_id = b.tenant_id AND ci.is_deleted = 0
            LEFT JOIN (
                SELECT alert.tenant_id, alert.ci_instance_id,
                       COUNT(*) AS active_alert_count,
                       MIN(CASE alert.severity WHEN 'critical' THEN 1 WHEN 'warning' THEN 2 ELSE 3 END) AS min_severity_rank
                FROM cmdb_alert alert
                WHERE alert.is_deleted = 0 AND alert.status = 'firing'
                GROUP BY alert.tenant_id, alert.ci_instance_id
            ) alerts ON alerts.tenant_id = b.tenant_id AND alerts.ci_instance_id = b.ci_instance_id
            LEFT JOIN (
                SELECT rel.tenant_id, rel.src_id,
                       COUNT(*) AS device_count,
                       COALESCE(SUM(GREATEST(0,
                           LEAST(COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(rack.attrs, '$.rack_height_u')), '') AS SIGNED), 42),
                                 COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_end')), '') AS SIGNED),
                                          COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(rack.attrs, '$.rack_height_u')), '') AS SIGNED), 42)))
                           - GREATEST(1, COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_start')), '') AS SIGNED), 1)) + 1)), 0) AS used_u
                FROM ci_instance_rel rel
                JOIN ci_instance rack ON rack.id = rel.src_id AND rack.tenant_id = rel.tenant_id AND rack.is_deleted = 0
                JOIN ci_instance member ON member.id = rel.dst_id AND member.tenant_id = rel.tenant_id AND member.is_deleted = 0
                WHERE rel.is_deleted = 0 AND rel.def_id LIKE 'rack_contains_%'
                GROUP BY rel.tenant_id, rel.src_id
            ) members ON b.element_type = 'RACK_SLOT' AND members.tenant_id = b.tenant_id AND members.src_id = b.ci_instance_id
            WHERE layout.id = {layout_id} AND layout.tenant_id = '{tenant_id}' AND layout.is_deleted = 0
              AND layout.published_version_id IS NOT NULL;
        """,
        "q7_group_inventory_audit": """
            SELECT TRIGGER_NAME AS trigger_name, EVENT_OBJECT_TABLE AS table_name, EVENT_MANIPULATION AS event_name
            FROM information_schema.TRIGGERS
            WHERE TRIGGER_SCHEMA = DATABASE()
              AND TRIGGER_NAME LIKE 'trg_%_active_group%';
        """,
    }

def pct(values, p):
    s = sorted(values)
    idx = max(0, min(len(s) - 1, math.ceil(len(s) * p / 100.0) - 1))
    return s[idx]

print(f"engine={engine} iterations={iterations} db={db}")
print(f"{'query':26s} {'min_ms':>8s} {'p50_ms':>8s} {'p95_ms':>8s} {'max_ms':>8s}")

if engine == "pg":
    for name, sql in queries.items():
        one_line = " ".join(sql.split())
        script = "\\timing on\n" + (one_line + "\n") * (iterations + 5)
        cmd = ["docker", "exec", "-i", container, "psql", "-U", user, "-d", db, "-Atq"]
        res = subprocess.run(cmd, input=script, capture_output=True, text=True)
        if res.returncode != 0:
            raise RuntimeError(f"{name} failed: {res.stderr}")
        times = []
        for line in (res.stdout + "\n" + res.stderr).splitlines():
            if line.startswith("Time: ") and " ms" in line:
                times.append(float(line.split()[1]))
        times = times[5:]
        print(f"{name:26s} {min(times):8.2f} {pct(times,50):8.2f} {pct(times,95):8.2f} {max(times):8.2f}")
else:
    client = subprocess.check_output(
        ["docker", "exec", container, "sh", "-c", "command -v obclient >/dev/null 2>&1 && echo obclient || echo mysql"],
        text=True,
    ).strip() or "mysql"
    for name, sql in queries.items():
        one_line = " ".join(sql.split())
        cmd = ["docker", "exec", "-i"]
        if password:
            cmd.extend(["-e", f"MYSQL_PWD={password}"])
        cmd.extend([container, client, "-h127.0.0.1", "-P2881", f"-u{user}",
                    "-D", db, "--default-character-set=utf8mb4", "--unbuffered", "-N", "-s", "-r"])
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        times = []
        for i in range(iterations + 5):
            t0 = time.perf_counter()
            p.stdin.write(one_line + "\nSELECT '__END__';\n")
            p.stdin.flush()
            while True:
                line = p.stdout.readline()
                if not line:
                    err = p.stderr.read()
                    raise RuntimeError(f"{name} obclient EOF: {err.strip()}")
                if line.strip() == "__END__":
                    break
            dt = (time.perf_counter() - t0) * 1000.0
            if i >= 5:
                times.append(dt)
        p.stdin.close()
        p.wait()
        print(f"{name:26s} {min(times):8.2f} {pct(times,50):8.2f} {pct(times,95):8.2f} {max(times):8.2f}")
PY
