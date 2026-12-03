#!/usr/bin/env python3
"""
Export all business + Flowable tables from PostgreSQL 16 into a deterministic,
byte-preserving snapshot directory (manifest.json + <table>.jsonl).

Usage:
  python3 scripts/ob-migration/export_pg.py \
    --pg-container ob-spike-pg16 --pg-user platform_user --pg-db cwgsyw_platform \
    --out-dir /tmp/pg2ob-dump
"""

import argparse
import hashlib
import json
import os
import subprocess
from collections import defaultdict


def run_psql(container: str, user: str, db: str, sql: str) -> str:
    cmd = ["docker", "exec", container, "psql", "-U", user, "-d", db, "-Atq", "-c", sql]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if res.returncode != 0:
        raise RuntimeError(f"psql failed: {res.stderr.decode('utf-8', errors='replace').strip()}")
    return res.stdout.decode("utf-8")


def psql_json(container: str, user: str, db: str, sql: str):
    out = run_psql(container, user, db, f"SELECT COALESCE(json_agg(t), '[]'::json) FROM ({sql}) t;")
    return json.loads(out.strip() or "[]")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg-container", required=True)
    ap.add_argument("--pg-user", default="platform_user")
    ap.add_argument("--pg-db", default="cwgsyw_platform")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--include-flowable", action="store_true", default=True)
    args = ap.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)

    tables = [
        r["table_name"]
        for r in psql_json(
            args.pg_container,
            args.pg_user,
            args.pg_db,
            """
            SELECT tablename AS table_name
            FROM pg_tables
            WHERE schemaname = 'public'
              AND tablename <> 'flyway_schema_history'
            ORDER BY tablename
            """,
        )
    ]

    cols_rows = psql_json(
        args.pg_container,
        args.pg_user,
        args.pg_db,
        """
        SELECT table_name, column_name, ordinal_position, data_type, udt_name, column_default
        FROM information_schema.columns
        WHERE table_schema = 'public'
        ORDER BY table_name, ordinal_position
        """,
    )
    cols_by_table = defaultdict(list)
    for c in cols_rows:
        cols_by_table[c["table_name"]].append(c)

    manifest = {"source": "postgresql", "database": args.pg_db, "tables": {}}
    total_rows = 0

    for tbl in tables:
        cols = cols_by_table[tbl]
        if not cols:
            continue
        select_exprs = []
        serial_col = None
        for c in cols:
            cn = c["column_name"]
            if c["column_default"] and "nextval(" in c["column_default"]:
                serial_col = cn
            if c["data_type"] == "bytea":
                select_exprs.append(f'encode("{cn}", \'hex\') AS "{cn}"')
            elif c["data_type"] == "timestamp without time zone":
                select_exprs.append(f'to_char("{cn}", \'YYYY-MM-DD HH24:MI:SS.US\') AS "{cn}"')
            else:
                select_exprs.append(f'"{cn}"')

        select_sql = f'SELECT row_to_json(t)::text FROM (SELECT {", ".join(select_exprs)} FROM "{tbl}") t'
        raw = run_psql(args.pg_container, args.pg_user, args.pg_db, select_sql)
        lines = [ln for ln in raw.splitlines() if ln.strip()]

        jsonl_path = os.path.join(args.out_dir, f"{tbl}.jsonl")
        h = hashlib.sha256()
        max_id = None
        with open(jsonl_path, "w", encoding="utf-8") as f:
            for ln in lines:
                f.write(ln + "\n")
                h.update((ln + "\n").encode("utf-8"))
                if serial_col:
                    obj = json.loads(ln)
                    v = obj.get(serial_col)
                    if v is not None:
                        iv = int(v)
                        max_id = iv if max_id is None else max(max_id, iv)

        manifest["tables"][tbl] = {
            "rows": len(lines),
            "sha256": h.hexdigest(),
            "serial_col": serial_col,
            "max_id": max_id,
            "columns": [
                {"name": c["column_name"], "pg_type": c["data_type"]}
                for c in cols
            ],
        }
        total_rows += len(lines)

    manifest_path = os.path.join(args.out_dir, "manifest.json")
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)

    print(f"EXPORT_PG_OK tables={len(manifest['tables'])} total_rows={total_rows} out={args.out_dir}")


if __name__ == "__main__":
    main()
