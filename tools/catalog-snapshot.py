#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""The catalog registry generator (plan M10 W4, ADR 0027).

Reads the built-in rows of the system catalogs that `CatalogDumpTest` wrote from real PostgreSQL 16, 17, 18 and 19 (lethe-conformance/target/catalog-dump/<major>/<relation>.tsv)
and writes them as Kotlin source under lethe-engine/src/main/kotlin/com/sunbeamforce/lethe/engine/registry/: one object per relation, its rows as compact text lines in string
constants of at most 60,000 bytes (the JVM limit for one constant is 65,535). A row that is the same in several majors is one line that names them.

Usage: tools/catalog-snapshot.py [--dump DIR] [--out DIR] [--check]
  --check   generate into memory and compare with the committed files (exit 1 on a difference), like tools/wasm/build-wasm.sh --check.
The generated files are committed and maintained by hand from then on; this tool is how they are first made and how drift against a real server is found.
"""
import os, sys, hashlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAJORS = [16, 17, 18, 19]
SEP = "¦"                       # a broken bar separates the fields of a line
CHUNK = 60000                        # bytes of text in one string constant
PACKAGE = "com.sunbeamforce.lethe.engine.registry"
RELATIONS = ["pg_proc", "pg_operator", "pg_cast", "pg_aggregate", "pg_language", "pg_am", "pg_opclass", "pg_opfamily", "pg_amop", "pg_amproc", "pg_collation", "pg_ts_config",
             "pg_ts_config_map", "pg_ts_dict", "pg_ts_parser", "pg_ts_template", "pg_conversion", "pg_type", "pg_description", "pg_class", "pg_attribute", "pg_index", "pg_database", "pg_rewrite", "pg_constraint", "pg_extension", "pg_depend", "pg_event_trigger", "pg_foreign_data_wrapper", "pg_foreign_server", "pg_foreign_table", "pg_publication", "pg_publication_namespace", "pg_publication_rel", "pg_range", "pg_shdescription", "pg_subscription", "pg_subscription_rel", "pg_tablespace", "pg_user_mapping", "pg_init_privs", "pg_seclabel", "pg_shseclabel", "pg_transform"]
# the collations every cluster has; the rest of pg_collation is the operating system's locales and differs per machine
BUILTIN_COLLATIONS = {"default", "C", "POSIX", "ucs_basic"}


def read(dump, major, rel):
    path = os.path.join(dump, str(major), rel + ".tsv")
    with open(path, encoding="utf-8") as f:
        lines = f.read().split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    cols = lines[0].split("\t")
    types = lines[1].split("\t")
    rows = [l.split("\t") for l in lines[2:]]
    return cols, types, rows


def keep(rel, cols, row):
    if rel == "pg_collation":
        d = dict(zip(cols, row))
        return d["collname"] in BUILTIN_COLLATIONS or d.get("collprovider") == "b"
    return True


def escape(v):
    """The field as it is written in a line. The dump already escapes backslash, tab, newline and carriage return and writes a NULL as \\N; a raw string needs `$` written as a template."""
    if SEP in v:
        raise SystemExit("a value contains the field separator: " + v[:60])
    return v.replace("$", "${'$'}")


def key_width(rel, cols):
    return {"pg_cast": 1, "pg_aggregate": 1, "pg_amop": 1, "pg_amproc": 1, "pg_ts_config_map": 3, "pg_description": 3}.get(rel, 1)


def generate(dump):
    files = {}
    summary = []
    for rel in RELATIONS:
        per = {m: read(dump, m, rel) for m in MAJORS}
        # the union of the columns, in the order of the first major that has each, with the majors that have it
        columns = []
        present = {}
        ctypes = {}
        for m in MAJORS:
            for c, t in zip(per[m][0], per[m][1]):
                if c not in present:
                    columns.append(c); present[c] = []; ctypes[c] = t
                present[c].append(m)
        merged = {}                          # full row (union columns) -> list of majors
        order = []
        for m in MAJORS:
            cols, _, rows = per[m]
            idx = {c: i for i, c in enumerate(cols)}
            for row in rows:
                if not keep(rel, cols, row):
                    continue
                full = tuple(row[idx[c]] if c in idx else "\\N" for c in columns)
                if full not in merged:
                    merged[full] = []; order.append(full)
                merged[full].append(m)
        # lines: the majors first, then the fields
        def ranges(ms):
            return ",".join(str(x) for x in ms)
        lines = [ranges(merged[full]) + SEP + SEP.join(escape(v) for v in full) for full in order]
        files[rel] = (columns, present, ctypes, lines)
        summary.append((rel, len(order), sum(len(l.encode("utf-8")) + 1 for l in lines)))
    return files, summary


def kotlin_name(rel):
    return "".join(p.capitalize() for p in rel.split("_"))


def render(rel, columns, present, ctypes, lines):
    name = kotlin_name(rel)
    chunks = []; cur = []; size = 0
    for l in lines:
        b = len(l.encode("utf-8")) + 1
        if size + b > CHUNK and cur:
            chunks.append(cur); cur = []; size = 0
        cur.append(l); size += b
    if cur:
        chunks.append(cur)
    out = []
    out.append("// SPDX-License-Identifier: Apache-2.0")
    out.append("// Copyright 2026 Sunbeamforce Limited")
    out.append("// Generated by tools/catalog-snapshot.py from real PostgreSQL 16 to 19; maintained by hand from now on (plan M10 W4, ADR 0027). Do not reformat: one row per line.")
    out.append("@file:Suppress(\"ktlint\")")
    out.append("package " + PACKAGE)
    out.append("")
    out.append("/** The built-in rows of `%s`: the columns (with the majors that have them) and the rows (the majors, then the fields; a bar-separated line per row). */" % rel)
    out.append("internal object %sData : RegistryRelation {" % name)
    out.append("    override val name = \"%s\"" % rel)
    out.append("    override val columns = listOf(" + ", ".join("\"%s\"" % c for c in columns) + ")")
    out.append("    override val columnTypes = listOf(" + ", ".join("\"%s\"" % ctypes[c].replace("\"", "\\\"") for c in columns) + ")")
    out.append("    override val columnMajors = listOf(" + ", ".join("\"%s\"" % ",".join(str(x) for x in present[c]) for c in columns) + ")")
    out.append("    override val chunks: List<String> get() = listOf(" + ", ".join("%sChunk%d.TEXT" % (name, i) for i in range(len(chunks))) + ")")
    out.append("}")
    for i, ch in enumerate(chunks):
        out.append("")
        out.append("private object %sChunk%d {" % (name, i))
        out.append("    const val TEXT = \"\"\"" + "\n".join(ch) + "\"\"\"")
        out.append("}")
    return "\n".join(out) + "\n"


def main():
    args = sys.argv[1:]
    dump = os.path.join(ROOT, "lethe-conformance", "target", "catalog-dump")
    out = os.path.join(ROOT, "lethe-engine", "src", "main", "kotlin", *PACKAGE.split("."))
    check = False
    i = 0
    while i < len(args):
        if args[i] == "--dump": dump = args[i + 1]; i += 1
        elif args[i] == "--out": out = args[i + 1]; i += 1
        elif args[i] == "--check": check = True
        i += 1
    files, summary = generate(dump)
    rendered = {kotlin_name(rel) + "Data.kt": render(rel, *files[rel]) for rel in RELATIONS}
    if check:
        bad = [n for n, text in rendered.items() if not os.path.exists(os.path.join(out, n)) or open(os.path.join(out, n), encoding="utf-8").read() != text]
        print("registry: %d files, %d differ" % (len(rendered), len(bad)))
        for n in bad: print("  differs: " + n)
        sys.exit(1 if bad else 0)
    os.makedirs(out, exist_ok=True)
    for n, text in rendered.items():
        with open(os.path.join(out, n), "w", encoding="utf-8") as f:
            f.write(text)
    total = 0
    for rel, rows, size in summary:
        total += size
        print("%-18s %6d rows %9d bytes of text" % (rel, rows, size))
    print("total %d bytes of text in %d files" % (total, len(rendered)))


if __name__ == "__main__":
    main()
