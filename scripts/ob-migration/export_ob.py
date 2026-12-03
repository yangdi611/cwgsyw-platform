#!/usr/bin/env python3
"""
Emergency lossless rollback exporter: exports all business + Flowable tables from
OceanBase CE (MySQL mode), automatically excluding VIRTUAL/STORED GENERATED columns
and preserving LONGBLOB/VARBINARY via HEX encoding.

Usage:
  python3 scripts/ob-migration/export_ob.py \
    --ob-container ob-spike-ce --ob-user root@cwgsyw --ob-password "" --ob-db cwgsyw_platform \
    --out-dir /tmp/ob2pg-dump
"""

import argparse
import hashlib
import json
import os
import subprocess
from collections import defaultdict


_CLIENT_CACHE = {}


def detect_ob_client(container: str) -> str:
    if container not in _CLIENT_CACHE:
        res = subprocess.run(
            ["docker", "exec", container, "sh", "-c", "command -v obclient >/dev/null 2>&1 && echo obclient || echo mysql"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        )
        _CLIENT_CACHE[container] = res.stdout.decode("utf-8").strip() or "mysql"
    return _CLIENT_CACHE[container]


def run_ob(container: str, user: str, password: str, db: str, sql: str) -> str:
    client = detect_ob_client(container)
    cmd = ["docker", "exec", "-i"]
    if password:
        cmd.extend(["-e", f"MYSQL_PWD={password}"])
    cmd.extend([container, client, "-h127.0.0.1", "-P2881", f"-u{user}",
                "-D", db, "--default-character-set=utf8mb4", "-N", "-s", "-r"])
    res = subprocess.run(cmd, input=sql.encode("utf-8"), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if res.returncode != 0:
        raise RuntimeError(f"{client} failed: {res.stderr.decode('utf-8', errors='replace').strip()[:1000]}")
    return res.stdout.decode("utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ob-container", required=True)
    ap.add_argument("--ob-user", default="root")
    ap.add_argument("--ob-password", default="")
    ap.add_argument("--ob-db", default="cwgsyw_platform")
    ap.add_argument("--out-dir", required=True)
    args = ap.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)

    meta_out = run_ob(
        args.ob_container,
        args.ob_user,
        args.ob_password,
        args.ob_db,
        """
        SELECT table_name, column_name, data_type, extra
        FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND LOWER(table_name) NOT IN ('flyway_schema_history', 'app_advisory_lock')
        ORDER BY table_name, ordinal_position;
        """,
    )
    cols_by_table = defaultdict(list)
    for line in meta_out.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) < 3:
            continue
        t, c, dt = parts[0].lower(), parts[1].lower(), parts[2].lower()
        extra = parts[3].upper() if len(parts) > 3 else ""
        if "VIRTUAL GENERATED" in extra or "STORED GENERATED" in extra:
            continue
        cols_by_table[t].append({"name": c, "ob_type": dt, "auto_inc": "AUTO_INCREMENT" in extra})

    manifest = {"source": "oceanbase", "database": args.ob_db, "tables": {}}
    total_rows = 0

    for tbl in sorted(cols_by_table.keys()):
        cols = cols_by_table[tbl]
        auto_col = next((c["name"] for c in cols if c["auto_inc"]), None)
        json_pairs = []
        for c in cols:
            cn = c["name"]
            dt = c["ob_type"]
            if dt in ("blob", "longblob", "mediumblob", "varbinary", "binary"):
                expr = f"HEX(`{cn}`)"
            elif dt in ("datetime", "timestamp"):
                expr = f"DATE_FORMAT(`{cn}`, '%Y-%m-%d %H:%i:%s.%f')"
            else:
                expr = f"`{cn}`"
            json_pairs.append(f"'{cn}', {expr}")

        sql = f"SELECT JSON_OBJECT({', '.join(json_pairs)}) FROM `{tbl}`;"
        raw = run_ob(args.ob_container, args.ob_user, args.ob_password, args.ob_db, sql)
        lines = [ln for ln in raw.splitlines() if ln.strip()]

        jsonl_path = os.path.join(args.out_dir, f"{tbl}.jsonl")
        h = hashlib.sha256()
        max_id = None
        with open(jsonl_path, "w", encoding="utf-8") as f:
            for ln in lines:
                obj = json.loads(ln)
                canon = json.dumps(obj, ensure_ascii=False, separators=(",", ":"))
                f.write(canon + "\n")
                h.update((canon + "\n").encode("utf-8"))
                if auto_col and obj.get(auto_col) is not None:
                    iv = int(obj[auto_col])
                    max_id = iv if max_id is None else max(max_id, iv)

        manifest["tables"][tbl] = {
            "rows": len(lines),
            "sha256": h.hexdigest(),
            "serial_col": auto_col,
            "max_id": max_id,
            "columns": [{"name": c["name"], "ob_type": c["ob_type"]} for c in cols],
        }
        total_rows += len(lines)

    with open(os.path.join(args.out_dir, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)

    print(f"EXPORT_OB_OK tables={len(manifest['tables'])} total_rows={total_rows} out={args.out_dir}")


if __name__ == "__main__":
    main()
