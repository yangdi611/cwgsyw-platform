#!/usr/bin/env python3
"""
Deterministic generator: introspects a pristine PostgreSQL 16 database (after Flyway V1-V113)
and produces OceanBase CE 4.3.5 LTS (MySQL mode) Flyway baseline scripts:
  - backend/src/main/resources/db/migration-ob/V1__init_ob_baseline.sql
  - backend/src/main/resources/db/migration-ob/V2__init_ob_seed.sql

Handles all 481d1ee48 schema features:
  - 98 business tables + app_advisory_lock table
  - uuid -> CHAR(36)
  - 70 jsonb columns -> JSON NULL (OB CE 4.3.5.6 forbids JSON DEFAULT)
  - 47 partial unique indexes -> VIRTUAL generated columns + UNIQUE KEY
    including expression-key partial unique indexes:
      * V69 uq_role_assignment_active: COALESCE(scope_id, 0)
      * V78 uq_sys_group_tenant_name_active: btrim(name) -> TRIM(name)
  - MySQL/OB reserved column names backtick-quoted (`option`, `usage`, etc.)

Usage:
  python3 scripts/ob-migration/generate_ob_baseline.py \
    --pg-container ob-mig-pg16 --pg-user platform_user --pg-db cwgsyw_v113
"""

import argparse
import json
import os
import re
import subprocess
from collections import defaultdict, deque


def psql_json(container: str, user: str, db: str, sql: str):
    wrapped = f"SELECT COALESCE(json_agg(t), '[]'::json) FROM ({sql}) t;"
    cmd = ["docker", "exec", container, "psql", "-U", user, "-d", db, "-Atq", "-c", wrapped]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    return json.loads(res.stdout.decode("utf-8").strip() or "[]")


def topo_sort_tables(tables, fks):
    deps = {t: set() for t in tables}
    rdeps = defaultdict(set)
    for fk in fks:
        src, dst = fk["table_name"], fk["ref_table"]
        if src in deps and dst in deps and src != dst:
            deps[src].add(dst)
            rdeps[dst].add(src)
    q = deque(sorted(t for t, d in deps.items() if not d))
    order = []
    while q:
        t = q.popleft()
        order.append(t)
        for child in sorted(rdeps[t]):
            deps[child].discard(t)
            if not deps[child]:
                q.append(child)
    for t in sorted(tables):
        if t not in order:
            order.append(t)
    return order


def map_pg_type(col):
    dt = col["data_type"]
    max_len = col["character_maximum_length"]
    num_prec = col["numeric_precision"]
    num_scale = col["numeric_scale"]
    if dt == "bigint":
        return "BIGINT"
    if dt == "integer":
        return "INT"
    if dt == "smallint":
        return "SMALLINT"
    if dt == "boolean":
        return "TINYINT(1)"
    if dt == "character varying":
        return f"VARCHAR({max_len or 255})"
    if dt == "text":
        return "LONGTEXT"
    if dt == "jsonb":
        return "JSON"
    if dt == "uuid":
        return "CHAR(36)"
    if dt == "date":
        return "DATE"
    if dt == "timestamp without time zone":
        return "DATETIME(6)"
    if dt == "numeric":
        if num_prec and num_scale is not None:
            return f"DECIMAL({num_prec},{num_scale})"
        return "DECIMAL(18,4)"
    raise ValueError(f"Unsupported PG type: {col}")


def map_default(col, ob_type):
    d = col["column_default"]
    if not d:
        return ""
    if "nextval(" in d:
        return "AUTO_INCREMENT"
    # OB CE 4.3.5.6 forbids DEFAULT on JSON / TEXT / BLOB columns (ERROR 1101)
    if ob_type in ("JSON", "LONGTEXT", "TEXT"):
        return ""
    dl = d.strip()
    if dl.lower() in ("now()", "current_timestamp"):
        return "DEFAULT CURRENT_TIMESTAMP(6)" if ob_type == "DATETIME(6)" else "DEFAULT CURRENT_TIMESTAMP"
    if ob_type == "TINYINT(1)":
        if dl.lower().startswith("true"):
            return "DEFAULT 1"
        if dl.lower().startswith("false"):
            return "DEFAULT 0"
    m = re.match(r"^'((?:[^']|'')*)'::", dl)
    if m:
        return f"DEFAULT '{m.group(1)}'"
    m = re.match(r"^(-?\d+(?:\.\d+)?)(?:::[a-zA-Z0-9_ ]+)?$", dl)
    if m:
        return f"DEFAULT {m.group(1)}"
    if dl.upper() == "CURRENT_DATE":
        return ""
    return ""


def translate_where_predicate(pred: str, bool_cols: set) -> str:
    """Convert PG partial index WHERE expression (from pg_get_expr) to MySQL/OB SQL."""
    s = pred.strip()
    # Strip PG type casts such as ::text or ::character varying
    s = re.sub(r"::(?:character\s+varying|text|varchar|bigint|integer|int|smallint|boolean|uuid)\b", "", s, flags=re.I)
    # Normalize boolean expressions
    s = re.sub(r"\bNOT\s+is_deleted\b", "is_deleted = 0", s, flags=re.I)
    s = re.sub(r"\bis_deleted\s*=\s*false\b", "is_deleted = 0", s, flags=re.I)
    s = re.sub(r"\bis_deleted\s*=\s*true\b", "is_deleted = 1", s, flags=re.I)
    for bcol in bool_cols:
        if bcol == "is_deleted":
            continue
        s = re.sub(rf"\bNOT\s+{re.escape(bcol)}\b", f"`{bcol}` = 0", s, flags=re.I)
        s = re.sub(rf"\b{re.escape(bcol)}\s*=\s*false\b", f"`{bcol}` = 0", s, flags=re.I)
        s = re.sub(rf"\b{re.escape(bcol)}\s*=\s*true\b", f"`{bcol}` = 1", s, flags=re.I)
        # Standalone boolean column reference like "(is_primary AND ...)"
        s = re.sub(rf"(?<![a-zA-Z0-9_`]){re.escape(bcol)}(?=\s+(?:AND|OR)\b|\s*\))", f"`{bcol}` = 1", s, flags=re.I)
    return s


def parse_index_key_items(index_def: str):
    """Extract top-level comma-separated key expressions inside USING btree (...)."""
    m = re.search(r"USING\s+btree\s*\(", index_def, flags=re.I)
    if not m:
        return []
    start = m.end()
    depth = 1
    buf = []
    items = []
    for ch in index_def[start:]:
        if ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            if depth == 0:
                items.append("".join(buf).strip())
                break
            buf.append(ch)
        elif ch == "," and depth == 1:
            items.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
    return items


def sql_literal(val, pg_type):
    if val is None:
        return "NULL"
    if pg_type == "boolean":
        return "1" if val else "0"
    if pg_type in ("bigint", "integer", "smallint", "numeric"):
        return str(val)
    if pg_type == "jsonb":
        s = json.dumps(val, ensure_ascii=False, separators=(",", ":"))
        escaped = s.replace("\\", "\\\\").replace("'", "''")
        return f"'{escaped}'"
    s = str(val).replace("\\", "\\\\").replace("'", "''").replace("\n", "\\n").replace("\r", "\\r")
    return f"'{s}'"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pg-container", default="ob-mig-pg16")
    ap.add_argument("--pg-user", default="platform_user")
    ap.add_argument("--pg-db", default="cwgsyw_v113")
    ap.add_argument("--out-dir", default="backend/src/main/resources/db/migration-ob")
    args = ap.parse_args()

    tables_rows = psql_json(args.pg_container, args.pg_user, args.pg_db, """
        SELECT tablename AS table_name
        FROM pg_tables
        WHERE schemaname = 'public'
          AND tablename <> 'flyway_schema_history'
          AND tablename NOT LIKE 'act_%'
          AND tablename NOT LIKE 'flw_%'
        ORDER BY tablename
    """)
    tables = [r["table_name"] for r in tables_rows]

    cols_rows = psql_json(args.pg_container, args.pg_user, args.pg_db, """
        SELECT table_name, column_name, ordinal_position, data_type,
               character_maximum_length, numeric_precision, numeric_scale,
               is_nullable, column_default
        FROM information_schema.columns
        WHERE table_schema = 'public'
        ORDER BY table_name, ordinal_position
    """)
    cols_by_table = defaultdict(list)
    for c in cols_rows:
        if c["table_name"] in tables:
            cols_by_table[c["table_name"]].append(c)

    pks_rows = psql_json(args.pg_container, args.pg_user, args.pg_db, """
        SELECT tc.table_name, kcu.column_name, kcu.ordinal_position
        FROM information_schema.table_constraints tc
        JOIN information_schema.key_column_usage kcu
          ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
        WHERE tc.table_schema = 'public' AND tc.constraint_type = 'PRIMARY KEY'
        ORDER BY tc.table_name, kcu.ordinal_position
    """)
    pks_by_table = defaultdict(list)
    for r in pks_rows:
        pks_by_table[r["table_name"]].append(r["column_name"])

    fks_rows = psql_json(args.pg_container, args.pg_user, args.pg_db, """
        SELECT
          tc.table_name,
          tc.constraint_name,
          kcu.column_name,
          ccu.table_name AS ref_table,
          ccu.column_name AS ref_column,
          rc.delete_rule,
          rc.update_rule
        FROM information_schema.table_constraints tc
        JOIN information_schema.key_column_usage kcu
          ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
        JOIN information_schema.constraint_column_usage ccu
          ON ccu.constraint_name = tc.constraint_name AND ccu.table_schema = tc.table_schema
        JOIN information_schema.referential_constraints rc
          ON rc.constraint_name = tc.constraint_name AND rc.constraint_schema = tc.table_schema
        WHERE tc.table_schema = 'public' AND tc.constraint_type = 'FOREIGN KEY'
        ORDER BY tc.table_name, tc.constraint_name, kcu.ordinal_position
    """)
    fks_by_table = defaultdict(list)
    for r in fks_rows:
        if r["table_name"] in tables and r["ref_table"] in tables:
            fks_by_table[r["table_name"]].append(r)

    idx_rows = psql_json(args.pg_container, args.pg_user, args.pg_db, """
        SELECT
          t.relname AS table_name,
          i.relname AS index_name,
          am.amname AS access_method,
          ix.indisunique AS is_unique,
          ix.indisprimary AS is_primary,
          pg_get_expr(ix.indpred, ix.indrelid) AS where_pred,
          ARRAY(
            SELECT a.attname
            FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord)
            LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
            ORDER BY k.ord
          ) AS col_names,
          pg_get_indexdef(ix.indexrelid) AS index_def
        FROM pg_index ix
        JOIN pg_class t ON t.oid = ix.indrelid
        JOIN pg_class i ON i.oid = ix.indexrelid
        JOIN pg_am am ON am.oid = i.relam
        JOIN pg_namespace n ON n.oid = t.relnamespace
        WHERE n.nspname = 'public'
          AND NOT ix.indisprimary
        ORDER BY t.relname, i.relname
    """)
    idx_by_table = defaultdict(list)
    for r in idx_rows:
        if r["table_name"] in tables:
            idx_by_table[r["table_name"]].append(r)

    ordered_tables = topo_sort_tables(tables, fks_rows)
    os.makedirs(args.out_dir, exist_ok=True)

    ddl_lines = [
        "-- Generated deterministically from pristine PostgreSQL 16 (Flyway V1-V113)",
        "-- Target: OceanBase CE 4.3.5 LTS (MySQL compatibility mode, lower_case_table_names=1)",
        "-- Notes:",
        "--   1. All JSONB columns are mapped to JSON NULL (OB CE 4.3.5.6 forbids DEFAULT on JSON).",
        "--   2. All UUID columns are mapped to CHAR(36).",
        "--   3. All 47 PostgreSQL partial unique indexes (including COALESCE/TRIM expression keys) are mapped to VIRTUAL generated columns + UNIQUE KEY.",
        "--   4. All 5 PostgreSQL GIN indexes are omitted; full-text/JSON filters use standard OB MySQL SQL.",
        "--   5. Includes app_advisory_lock table replacing pg_advisory_xact_lock.",
        "",
        "SET FOREIGN_KEY_CHECKS = 0;",
        "",
    ]

    partial_unique_meta = []

    for tbl in ordered_tables:
        cols = cols_by_table[tbl]
        col_types = {c["column_name"]: map_pg_type(c) for c in cols}
        bool_cols = {c["column_name"] for c in cols if c["data_type"] == "boolean"}
        col_defs = []

        for c in cols:
            cname = c["column_name"]
            ob_type = col_types[cname]
            default_clause = map_default(c, ob_type)
            if ob_type == "JSON":
                null_clause = "NULL"
            elif c["is_nullable"] == "NO":
                null_clause = "NOT NULL"
            else:
                null_clause = "NULL"
            parts = [f"`{cname}`", ob_type, null_clause]
            if default_clause:
                parts.append(default_clause)
            col_defs.append("  " + " ".join(parts))

        vcol_idx = 0
        extra_keys = []
        seen_unique_key_sigs = set()

        for ix in idx_by_table[tbl]:
            if ix["access_method"] != "btree":
                continue
            ix_cols = ix["col_names"] or []

            if ix["is_unique"] and ix["where_pred"]:
                cond = translate_where_predicate(ix["where_pred"], bool_cols)
                if any(c is None for c in ix_cols):
                    # Expression-key partial unique index (e.g. COALESCE(scope_id, 0) or btrim(name))
                    key_items = parse_index_key_items(ix["index_def"])
                    final_key_cols = []
                    for pos, (c_name, raw_expr) in enumerate(zip(ix_cols, key_items)):
                        if c_name is not None:
                            final_key_cols.append(f"`{c_name}`(255)" if col_types.get(c_name) == "LONGTEXT" else f"`{c_name}`")
                        else:
                            expr_norm = re.sub(r"::(?:character\s+varying|text|varchar|bigint|integer|int)\b", "", raw_expr, flags=re.I)
                            expr_norm = re.sub(r"\bbtrim\s*\(", "TRIM(", expr_norm, flags=re.I)
                            vcol_idx += 1
                            if "COALESCE" in expr_norm.upper() and "scope_id" in expr_norm:
                                vcol_name = "active_scope_id"
                                vcol_type = "BIGINT"
                            elif "TRIM(" in expr_norm.upper() and "name" in expr_norm:
                                vcol_name = "active_trimmed_name"
                                vcol_type = col_types.get("name", "VARCHAR(255)")
                            else:
                                vcol_name = f"active_expr_{vcol_idx}"
                                vcol_type = "VARCHAR(255)"
                            col_defs.append(
                                f"  `{vcol_name}` {vcol_type} GENERATED ALWAYS AS (CASE WHEN {cond} THEN {expr_norm} ELSE NULL END) VIRTUAL"
                            )
                            final_key_cols.append(f"`{vcol_name}`")
                    extra_keys.append(f"  UNIQUE KEY `{ix['index_name']}` ({', '.join(final_key_cols)})")
                    partial_unique_meta.append({
                        "table": tbl,
                        "index": ix["index_name"],
                        "cols": key_items,
                        "where": ix["where_pred"],
                    })
                else:
                    vcol_idx += 1
                    vcol_name = "active_flag" if vcol_idx == 1 else f"active_flag_{vcol_idx}"
                    col_defs.append(
                        f"  `{vcol_name}` TINYINT GENERATED ALWAYS AS (CASE WHEN {cond} THEN 1 ELSE NULL END) VIRTUAL"
                    )
                    key_cols = ", ".join(
                        f"`{c}`(255)" if col_types.get(c) == "LONGTEXT" else f"`{c}`"
                        for c in ix_cols
                    ) + f", `{vcol_name}`"
                    extra_keys.append(f"  UNIQUE KEY `{ix['index_name']}` ({key_cols})")
                    partial_unique_meta.append({
                        "table": tbl,
                        "index": ix["index_name"],
                        "cols": ix_cols,
                        "vcol": vcol_name,
                        "where": ix["where_pred"],
                    })
            elif any(c is None for c in ix_cols):
                # Non-unique expression index (e.g. lower/btrim) - skip; handled by collation/app
                continue
            elif ix["is_unique"]:
                sig = tuple(ix_cols)
                if sig not in seen_unique_key_sigs:
                    seen_unique_key_sigs.add(sig)
                    key_cols = ", ".join(
                        f"`{c}`(255)" if col_types.get(c) == "LONGTEXT" else f"`{c}`"
                        for c in ix_cols
                    )
                    extra_keys.append(f"  UNIQUE KEY `{ix['index_name']}` ({key_cols})")
            else:
                final_cols = list(ix_cols)
                if ix["where_pred"] and "is_deleted" in col_types and "is_deleted" not in final_cols:
                    final_cols.append("is_deleted")
                key_cols = ", ".join(
                    f"`{c}`(255)" if col_types.get(c) == "LONGTEXT" else f"`{c}`"
                    for c in final_cols
                )
                extra_keys.append(f"  KEY `{ix['index_name']}` ({key_cols})")

        pk_cols = pks_by_table[tbl]
        if pk_cols:
            pk_str = ", ".join(f"`{c}`" for c in pk_cols)
            col_defs.append(f"  PRIMARY KEY ({pk_str})")

        col_defs.extend(extra_keys)

        fk_groups = defaultdict(list)
        for fk in fks_by_table[tbl]:
            fk_groups[fk["constraint_name"]].append(fk)
        for cname, items in fk_groups.items():
            ref_tbl = items[0]["ref_table"]
            src_cols = ", ".join(f"`{x['column_name']}`" for x in items)
            dst_cols = ", ".join(f"`{x['ref_column']}`" for x in items)
            del_rule = items[0]["delete_rule"]
            on_del = f" ON DELETE {del_rule}" if del_rule in ("CASCADE", "SET NULL", "RESTRICT") else ""
            col_defs.append(
                f"  CONSTRAINT `{cname}` FOREIGN KEY ({src_cols}) REFERENCES `{ref_tbl}` ({dst_cols}){on_del}"
            )

        ddl_lines.append(f"CREATE TABLE `{tbl}` (")
        ddl_lines.append(",\n".join(col_defs))
        ddl_lines.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;")
        ddl_lines.append("")

    # Append transaction-scoped advisory lock table replacing pg_advisory_xact_lock
    ddl_lines.extend([
        "-- Transaction-scoped row lock table replacing PostgreSQL pg_advisory_xact_lock",
        "CREATE TABLE `app_advisory_lock` (",
        "  `lock_key` VARCHAR(191) NOT NULL,",
        "  PRIMARY KEY (`lock_key`)",
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;",
        "",
        "SET FOREIGN_KEY_CHECKS = 1;",
        "",
    ])

    v1_path = os.path.join(args.out_dir, "V1__init_ob_baseline.sql")
    with open(v1_path, "w", encoding="utf-8") as f:
        f.write("\n".join(ddl_lines))

    seed_lines = [
        "-- Generated deterministically from pristine PostgreSQL 16 (Flyway V1-V113 final seed state)",
        "-- Target: OceanBase CE 4.3.5 LTS (MySQL compatibility mode)",
        "",
        "SET FOREIGN_KEY_CHECKS = 0;",
        "",
    ]
    total_seed_rows = 0
    seeded_tables_count = 0

    for tbl in ordered_tables:
        cols = cols_by_table[tbl]
        col_names = [c["column_name"] for c in cols]
        pg_type_map = {c["column_name"]: c["data_type"] for c in cols}
        pk_cols = pks_by_table[tbl]
        order_clause = ", ".join(f'"{c}"' for c in pk_cols) if pk_cols else "1"
        rows = psql_json(
            args.pg_container, args.pg_user, args.pg_db,
            f'SELECT * FROM "{tbl}" ORDER BY {order_clause}'
        )
        if not rows:
            continue
        seeded_tables_count += 1
        total_seed_rows += len(rows)
        seed_lines.append(f"-- Seed table `{tbl}` ({len(rows)} rows)")
        col_list = ", ".join(f"`{c}`" for c in col_names)
        for r in rows:
            vals = ", ".join(sql_literal(r.get(c), pg_type_map[c]) for c in col_names)
            seed_lines.append(f"INSERT IGNORE INTO `{tbl}` ({col_list}) VALUES ({vals});")

        auto_cols = [c["column_name"] for c in cols if c["column_default"] and "nextval(" in c["column_default"]]
        if auto_cols:
            ac = auto_cols[0]
            max_id = max((int(r[ac]) for r in rows if r.get(ac) is not None), default=0)
            seed_lines.append(f"ALTER TABLE `{tbl}` AUTO_INCREMENT = {max_id + 1};")
        seed_lines.append("")

    seed_lines.append("SET FOREIGN_KEY_CHECKS = 1;")
    seed_lines.append("")

    v2_path = os.path.join(args.out_dir, "V2__init_ob_seed.sql")
    with open(v2_path, "w", encoding="utf-8") as f:
        f.write("\n".join(seed_lines))

    print(f"Generated {v1_path}: {len(ordered_tables)} business tables + app_advisory_lock, {len(partial_unique_meta)} partial unique indexes")
    print(f"Generated {v2_path}: {seeded_tables_count} seeded tables, {total_seed_rows} total rows")


if __name__ == "__main__":
    main()
