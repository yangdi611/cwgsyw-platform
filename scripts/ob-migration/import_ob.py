#!/usr/bin/env python3
"""
Idempotent importer: loads a PostgreSQL snapshot (from export_pg.py) into OceanBase CE (MySQL mode).
Truncates each target table before loading, skips VIRTUAL GENERATED columns, converts PG types
(boolean, jsonb, bytea, timestamp), and aligns AUTO_INCREMENT to MAX(id) + 1.

Usage:
  python3 scripts/ob-migration/import_ob.py \
    --ob-container ob-spike-ce --ob-user root@cwgsyw --ob-password "" --ob-db cwgsyw_platform \
    --in-dir /tmp/pg2ob-dump
"""

import argparse
import json
import os
import subprocess


_CLIENT_CACHE = {}


def detect_ob_client(container: str) -> str:
    if container not in _CLIENT_CACHE:
        res = subprocess.run(
            ["docker", "exec", container, "sh", "-c", "command -v obclient >/dev/null 2>&1 && echo obclient || echo mysql"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        )
        _CLIENT_CACHE[container] = res.stdout.decode("utf-8").strip() or "mysql"
    return _CLIENT_CACHE[container]


def run_ob(container: str, user: str, password: str, db: str, sql: str):
    client = detect_ob_client(container)
    cmd = ["docker", "exec", "-i"]
    if password:
        cmd.extend(["-e", f"MYSQL_PWD={password}"])
    cmd.extend([container, client, "-h127.0.0.1", "-P2881", f"-u{user}",
                "-D", db, "--default-character-set=utf8mb4"])
    res = subprocess.run(cmd, input=sql.encode("utf-8"), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if res.returncode != 0:
        raise RuntimeError(f"{client} failed: {res.stderr.decode('utf-8', errors='replace').strip()[:1000]}")
    return res.stdout.decode("utf-8")


def get_ob_table_info(container: str, user: str, password: str, db: str):
    out = run_ob(
        container,
        user,
        password,
        db,
        """
        SELECT table_name, column_name, data_type, extra
        FROM information_schema.columns
        WHERE table_schema = DATABASE()
        ORDER BY table_name, ordinal_position;
        """,
    )
    info = {}
    for line in out.splitlines()[1:]:
        parts = line.split("\t")
        if len(parts) < 4:
            continue
        t, c, dt, extra = parts[0].lower(), parts[1].lower(), parts[2].lower(), parts[3].upper()
        info.setdefault(t, {"cols": {}, "auto_inc": None})
        if "VIRTUAL GENERATED" in extra or "STORED GENERATED" in extra:
            continue
        info[t]["cols"][c] = dt
        if "AUTO_INCREMENT" in extra:
            info[t]["auto_inc"] = c
    return info


def ob_literal(val, pg_type: str, ob_type: str) -> str:
    if val is None:
        return "NULL"
    if pg_type == "boolean" or ob_type == "tinyint":
        if isinstance(val, bool):
            return "1" if val else "0"
        return str(val)
    if pg_type == "bytea" or ob_type in ("blob", "longblob", "mediumblob", "varbinary", "binary"):
        return f"UNHEX('{val}')"
    if pg_type == "jsonb" or ob_type == "json":
        s = val if isinstance(val, str) else json.dumps(val, ensure_ascii=False, separators=(",", ":"))
        esc = s.replace("\\", "\\\\").replace("'", "''")
        return f"'{esc}'"
    if pg_type in ("bigint", "integer", "smallint", "numeric"):
        return str(val)
    s = str(val).replace("\\", "\\\\").replace("'", "''").replace("\n", "\\n").replace("\r", "\\r")
    return f"'{s}'"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ob-container", required=True)
    ap.add_argument("--ob-user", default="root")
    ap.add_argument("--ob-password", default="")
    ap.add_argument("--ob-db", default="cwgsyw_platform")
    ap.add_argument("--in-dir", required=True)
    ap.add_argument("--batch-size", type=int, default=200)
    ap.add_argument("--triggers-sql", default="backend/src/main/resources/db/migration-ob/V3__init_ob_triggers.sql")
    args = ap.parse_args()

    with open(os.path.join(args.in_dir, "manifest.json"), encoding="utf-8") as f:
        manifest = json.load(f)

    ob_info = get_ob_table_info(args.ob_container, args.ob_user, args.ob_password, args.ob_db)

    # Temporarily drop OB triggers during bulk load so historical/soft-deleted rows import cleanly
    existing_trgs = run_ob(
        args.ob_container, args.ob_user, args.ob_password, args.ob_db,
        "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE();"
    ).splitlines()[1:]
    drop_stmts = [f"DROP TRIGGER IF EXISTS `{t.strip()}`;" for t in existing_trgs if t.strip()]
    if drop_stmts:
        run_ob(args.ob_container, args.ob_user, args.ob_password, args.ob_db, "\n".join(drop_stmts))

    imported_tables = 0
    imported_rows = 0

    for tbl, meta in manifest["tables"].items():
        tl = tbl.lower()
        if tl not in ob_info or tl == "app_advisory_lock":
            continue
        t_ob = ob_info[tl]
        col_defs = [c for c in meta["columns"] if c["name"].lower() in t_ob["cols"]]
        col_names = [c["name"] for c in col_defs]
        col_list = ", ".join(f"`{c}`" for c in col_names)

        jsonl_path = os.path.join(args.in_dir, f"{tbl}.jsonl")
        with open(jsonl_path, encoding="utf-8") as f:
            raw_rows = [json.loads(line) for line in f if line.strip()]

        stmts = ["SET FOREIGN_KEY_CHECKS = 0;", f"TRUNCATE TABLE `{tl}`;"]
        for i in range(0, len(raw_rows), args.batch_size):
            batch = raw_rows[i : i + args.batch_size]
            value_tuples = []
            for row in batch:
                vals = [
                    ob_literal(row.get(c["name"]), c["pg_type"], t_ob["cols"][c["name"].lower()])
                    for c in col_defs
                ]
                value_tuples.append("(" + ", ".join(vals) + ")")
            stmts.append(f"INSERT INTO `{tl}` ({col_list}) VALUES\n" + ",\n".join(value_tuples) + ";")

        if t_ob["auto_inc"] and meta.get("max_id") is not None:
            stmts.append(f"ALTER TABLE `{tl}` AUTO_INCREMENT = {int(meta['max_id']) + 1};")
        stmts.append("SET FOREIGN_KEY_CHECKS = 1;")

        run_ob(args.ob_container, args.ob_user, args.ob_password, args.ob_db, "\n".join(stmts))
        imported_tables += 1
        imported_rows += len(raw_rows)

    if args.triggers_sql and os.path.exists(args.triggers_sql):
        with open(args.triggers_sql, encoding="utf-8") as f:
            run_ob(args.ob_container, args.ob_user, args.ob_password, args.ob_db, f.read())

    print(f"IMPORT_OB_OK tables={imported_tables} total_rows={imported_rows}")


if __name__ == "__main__":
    main()
