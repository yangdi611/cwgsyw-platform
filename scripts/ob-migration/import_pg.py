#!/usr/bin/env python3
"""
Emergency lossless rollback importer: loads an OceanBase CE snapshot (from export_ob.py)
into a fresh PostgreSQL 16 database pre-initialized with V1-V68 Flyway + Flowable schema.
Converts TINYINT(1) -> BOOLEAN, JSON -> JSONB, HEX -> BYTEA, and aligns all SERIAL sequences.

Usage:
  python3 scripts/ob-migration/import_pg.py \
    --pg-container ob-spike-pg16 --pg-user platform_user --pg-db cwgsyw_rollback_verify \
    --in-dir /tmp/ob2pg-dump
"""

import argparse
import json
import os
import subprocess
from collections import defaultdict


def run_psql(container: str, user: str, db: str, sql: str) -> str:
    cmd = ["docker", "exec", "-i", container, "psql", "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-Atq"]
    res = subprocess.run(cmd, input=sql.encode("utf-8"), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if res.returncode != 0:
        raise RuntimeError(f"psql failed: {res.stderr.decode('utf-8', errors='replace').strip()[:1000]}")
    return res.stdout.decode("utf-8")


def get_pg_schema(container: str, user: str, db: str):
    raw = run_psql(
        container,
        user,
        db,
        """
        SELECT COALESCE(json_agg(t), '[]'::json) FROM (
            SELECT table_name, column_name, data_type, column_default
            FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
            ORDER BY table_name, ordinal_position
        ) t;
        """,
    )
    info = defaultdict(lambda: {"cols": {}, "serial_col": None})
    for r in json.loads(raw.strip() or "[]"):
        t = r["table_name"].lower()
        c = r["column_name"].lower()
        info[t]["cols"][c] = r["data_type"]
        if r["column_default"] and "nextval(" in r["column_default"]:
            info[t]["serial_col"] = c
    return info


def pg_literal(val, pg_type: str) -> str:
    if val is None:
        return "NULL"
    if pg_type == "boolean":
        if isinstance(val, bool):
            return "TRUE" if val else "FALSE"
        return "TRUE" if str(val) in ("1", "true", "True", "t") else "FALSE"
    if pg_type == "bytea":
        return f"decode('{val}', 'hex')"
    if pg_type == "jsonb":
        s = val if isinstance(val, str) else json.dumps(val, ensure_ascii=False, separators=(",", ":"))
        esc = s.replace("'", "''")
        return f"'{esc}'::jsonb"
    if pg_type == "uuid":
        esc = str(val).replace("'", "''")
        return f"'{esc}'::uuid"
    if pg_type in ("bigint", "integer", "smallint", "numeric"):
        return str(val)
    esc = str(val).replace("'", "''")
    return f"'{esc}'"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg-container", required=True)
    ap.add_argument("--pg-user", default="platform_user")
    ap.add_argument("--pg-db", required=True)
    ap.add_argument("--in-dir", required=True)
    ap.add_argument("--batch-size", type=int, default=200)
    args = ap.parse_args()

    with open(os.path.join(args.in_dir, "manifest.json"), encoding="utf-8") as f:
        manifest = json.load(f)

    pg_info = get_pg_schema(args.pg_container, args.pg_user, args.pg_db)
    target_tables = [t for t in sorted(manifest["tables"].keys()) if t.lower() in pg_info]

    stmts = ["BEGIN;", "SET LOCAL session_replication_role = 'replica';"]
    if target_tables:
        trunc = ", ".join(f'"{t}"' for t in target_tables)
        stmts.append(f"TRUNCATE TABLE {trunc} CASCADE;")

    imported_rows = 0
    for tbl in target_tables:
        t_pg = pg_info[tbl.lower()]
        meta = manifest["tables"][tbl]
        cols = [c["name"] for c in meta["columns"] if c["name"].lower() in t_pg["cols"]]
        col_list = ", ".join(f'"{c}"' for c in cols)
        jsonl_path = os.path.join(args.in_dir, f"{tbl}.jsonl")
        with open(jsonl_path, encoding="utf-8") as f:
            rows = [json.loads(ln) for ln in f if ln.strip()]

        for i in range(0, len(rows), args.batch_size):
            batch = rows[i : i + args.batch_size]
            tuples = []
            for r in batch:
                vals = [pg_literal(r.get(c), t_pg["cols"][c.lower()]) for c in cols]
                tuples.append("(" + ", ".join(vals) + ")")
            stmts.append(f'INSERT INTO "{tbl}" ({col_list}) VALUES\n' + ",\n".join(tuples) + ";")
        imported_rows += len(rows)

        sc = t_pg["serial_col"]
        if sc:
            stmts.append(
                f"SELECT setval(pg_get_serial_sequence('\"{tbl}\"', '{sc}'), "
                f"COALESCE((SELECT MAX(\"{sc}\") FROM \"{tbl}\"), 1), "
                f"(SELECT MAX(\"{sc}\") IS NOT NULL FROM \"{tbl}\"));"
            )

    stmts.append("SET LOCAL session_replication_role = 'origin';")
    stmts.append("COMMIT;")

    run_psql(args.pg_container, args.pg_user, args.pg_db, "\n".join(stmts))
    print(f"IMPORT_PG_OK tables={len(target_tables)} total_rows={imported_rows}")


if __name__ == "__main__":
    main()
