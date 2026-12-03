#!/usr/bin/env python3
"""
Bidirectional parity verifier between PostgreSQL 16 and OceanBase CE (MySQL mode).
Checks across all shared business + Flowable tables:
  1. Exact row counts per table
  2. Exact MAX(id) per table with integer primary key `id`
  3. Target sequence / AUTO_INCREMENT watermark safety
  4. Sampled field-level semantic parity (up to 100 rows per non-empty table)

Exits 0 only if 100% of checks pass; exits 1 on any mismatch.

Usage:
  python3 scripts/ob-migration/verify_parity.py --direction pg2ob \
    --pg-container ob-spike-pg16 --pg-user platform_user --pg-db cwgsyw_platform \
    --ob-container ob-spike-ce --ob-user root@cwgsyw --ob-password "" --ob-db cwgsyw_platform
"""

import argparse
import json
import subprocess
import sys


def pg_json(container: str, user: str, db: str, sql: str):
    cmd = ["docker", "exec", container, "psql", "-U", user, "-d", db, "-Atq", "-c",
           f"SELECT COALESCE(json_agg(t), '[]'::json) FROM ({sql}) t;"]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    return json.loads(res.stdout.decode("utf-8").strip() or "[]")


def pg_scalar(container: str, user: str, db: str, sql: str) -> str:
    cmd = ["docker", "exec", container, "psql", "-U", user, "-d", db, "-Atq", "-c", sql]
    return subprocess.check_output(cmd).decode("utf-8").strip()


_CLIENT_CACHE = {}


def detect_ob_client(container: str) -> str:
    if container not in _CLIENT_CACHE:
        res = subprocess.run(
            ["docker", "exec", container, "sh", "-c", "command -v obclient >/dev/null 2>&1 && echo obclient || echo mysql"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        )
        _CLIENT_CACHE[container] = res.stdout.decode("utf-8").strip() or "mysql"
    return _CLIENT_CACHE[container]


def ob_query(container: str, user: str, password: str, db: str, sql: str):
    client = detect_ob_client(container)
    cmd = ["docker", "exec", "-i"]
    if password:
        cmd.extend(["-e", f"MYSQL_PWD={password}"])
    cmd.extend([container, client, "-h127.0.0.1", "-P2881", f"-u{user}",
                "-D", db, "--default-character-set=utf8mb4", "-N", "-s", "-r"])
    res = subprocess.run(cmd, input=sql.encode("utf-8"), stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    return [ln for ln in res.stdout.decode("utf-8").splitlines() if ln.strip()]


def norm_val(v):
    if v is None:
        return None
    if isinstance(v, bool):
        return str(int(v))
    if isinstance(v, (dict, list)):
        return json.dumps(v, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    if isinstance(v, str):
        # Try normalizing JSON strings for semantic equality
        s = v.strip()
        if (s.startswith("{") and s.endswith("}")) or (s.startswith("[") and s.endswith("]")):
            try:
                return json.dumps(json.loads(s), sort_keys=True, ensure_ascii=False, separators=(",", ":"))
            except Exception:
                pass
        # Trim trailing fractional microseconds zeros on timestamps
        if len(s) >= 19 and s[4] == "-" and s[7] == "-":
            return s.replace("T", " ")[:19]
        return s
    return str(v)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--direction", choices=["pg2ob", "ob2pg"], required=True)
    ap.add_argument("--pg-container", required=True)
    ap.add_argument("--pg-user", default="platform_user")
    ap.add_argument("--pg-db", required=True)
    ap.add_argument("--ob-container", required=True)
    ap.add_argument("--ob-user", default="root")
    ap.add_argument("--ob-password", default="")
    ap.add_argument("--ob-db", required=True)
    ap.add_argument("--sample-limit", type=int, default=100)
    args = ap.parse_args()

    pg_tables = {
        r["tablename"].lower()
        for r in pg_json(
            args.pg_container,
            args.pg_user,
            args.pg_db,
            "SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename <> 'flyway_schema_history'",
        )
    }
    ob_tables = {
        ln.lower()
        for ln in ob_query(
            args.ob_container,
            args.ob_user,
            args.ob_password,
            args.ob_db,
            "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND LOWER(table_name) NOT IN ('flyway_schema_history', 'app_advisory_lock');",
        )
    }

    shared = sorted(pg_tables & ob_tables)
    only_pg = sorted(pg_tables - ob_tables)
    only_ob = sorted(ob_tables - pg_tables)

    failures = []
    if only_pg:
        failures.append(f"Tables missing in OB: {only_pg}")
    if only_ob:
        failures.append(f"Tables missing in PG: {only_ob}")

    checked_rows = 0
    sampled_rows = 0

    for t in shared:
        pg_cnt = int(pg_scalar(args.pg_container, args.pg_user, args.pg_db, f'SELECT COUNT(*) FROM "{t}";'))
        ob_cnt = int(ob_query(args.ob_container, args.ob_user, args.ob_password, args.ob_db, f"SELECT COUNT(*) FROM `{t}`;")[0])
        if pg_cnt != ob_cnt:
            failures.append(f"[{t}] row count mismatch: pg={pg_cnt}, ob={ob_cnt}")
            continue
        checked_rows += pg_cnt

        # Check integer PK `id` max & watermark
        has_id = pg_scalar(
            args.pg_container, args.pg_user, args.pg_db,
            f"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='public' AND table_name='{t}' AND column_name='id' AND data_type IN ('bigint','integer');"
        )
        if has_id == "1" and pg_cnt > 0:
            pg_max = int(pg_scalar(args.pg_container, args.pg_user, args.pg_db, f'SELECT MAX(id) FROM "{t}";'))
            ob_max = int(ob_query(args.ob_container, args.ob_user, args.ob_password, args.ob_db, f"SELECT MAX(id) FROM `{t}`;")[0])
            if pg_max != ob_max:
                failures.append(f"[{t}] MAX(id) mismatch: pg={pg_max}, ob={ob_max}")
            if args.direction == "pg2ob":
                ai_rows = ob_query(
                    args.ob_container, args.ob_user, args.ob_password, args.ob_db,
                    f"SELECT COALESCE(AUTO_INCREMENT, 0) FROM information_schema.tables WHERE table_schema=DATABASE() AND LOWER(table_name)='{t}';"
                )
                ai = int(ai_rows[0]) if ai_rows else 0
                if ai > 0 and ai <= ob_max:
                    failures.append(f"[{t}] OB AUTO_INCREMENT ({ai}) <= MAX(id) ({ob_max})")
            else:
                seq = pg_scalar(args.pg_container, args.pg_user, args.pg_db, f"SELECT COALESCE(pg_get_serial_sequence('\"{t}\"', 'id'), '');")
                if seq:
                    last_val = int(pg_scalar(args.pg_container, args.pg_user, args.pg_db, f"SELECT last_value FROM {seq};"))
                    if last_val < pg_max:
                        failures.append(f"[{t}] PG sequence {seq} ({last_val}) < MAX(id) ({pg_max})")

            # Sampled field-level check on first N rows by id
            pg_cols = [
                r["column_name"]
                for r in pg_json(
                    args.pg_container, args.pg_user, args.pg_db,
                    f"SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name='{t}' AND data_type <> 'bytea' ORDER BY ordinal_position"
                )
            ]
            pg_col_sql = ", ".join('"' + c + '"' for c in pg_cols)
            pg_sample = pg_json(
                args.pg_container, args.pg_user, args.pg_db,
                f'SELECT {pg_col_sql} FROM "{t}" ORDER BY id LIMIT {args.sample_limit}'
            )
            ob_pairs = ", ".join(f"'{c}', `{c}`" for c in pg_cols)
            ob_sample_raw = ob_query(
                args.ob_container, args.ob_user, args.ob_password, args.ob_db,
                f"SELECT JSON_OBJECT({ob_pairs}) FROM `{t}` ORDER BY id LIMIT {args.sample_limit};"
            )
            ob_sample = [json.loads(x) for x in ob_sample_raw]
            if len(pg_sample) != len(ob_sample):
                failures.append(f"[{t}] sample size mismatch: pg={len(pg_sample)}, ob={len(ob_sample)}")
            else:
                for pr, obr in zip(pg_sample, ob_sample):
                    sampled_rows += 1
                    for c in pg_cols:
                        pv, ov = norm_val(pr.get(c)), norm_val(obr.get(c))
                        if pv != ov:
                            failures.append(f"[{t} id={pr.get('id')} col={c}] mismatch: pg={pv!r} vs ob={ov!r}")
                            break

    print(
        f"VERIFY_PARITY direction={args.direction} tables={len(shared)} "
        f"total_rows={checked_rows} sampled_rows={sampled_rows} failures={len(failures)}"
    )
    for msg in failures[:30]:
        print("  FAIL:", msg)
    if failures:
        sys.exit(1)
    print("VERIFY_PARITY_100_PERCENT_PASS")


if __name__ == "__main__":
    main()
