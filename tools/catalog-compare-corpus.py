#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Writes the corpus that compares the built-in rows of the catalog relations with the real server, column by column (plan M10 W4).

For each relation and each column of the registry: the row count and a hash of the column's text over the rows with fixed oids (below 10000, or the named collations).
Run through the usual differential test (`SyntheticCasesAgainstLetheTest`); a difference names the relation and the column.
Usage: tools/catalog-compare-corpus.py [relation ...]    writes lethe-bench/corpus/synthetic/catalog-registry.sql
"""
import os, re, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REG = os.path.join(ROOT, "lethe-engine", "src", "main", "kotlin", "com", "sunbeamforce", "lethe", "engine", "registry")

# relation -> (filter, ordering key)
SPEC = {
    "pg_proc": ("oid < 10000", "oid"), "pg_type": ("oid < 10000", "oid"), "pg_operator": ("oid < 10000", "oid"), "pg_cast": ("oid < 10000", "oid"),
    "pg_aggregate": ("aggfnoid::oid < 10000", "aggfnoid::oid"), "pg_language": ("oid < 10000", "oid"), "pg_am": ("oid < 10000", "oid"),
    "pg_collation": ("collname in ('default', 'C', 'POSIX', 'ucs_basic')", "oid"), "pg_description": ("objoid < 10000", "objoid, classoid, objsubid"),
    "pg_class": ("oid < 16384", "oid"), "pg_attribute": ("attrelid < 16384", "attrelid, attnum"), "pg_index": ("indexrelid < 16384", "indexrelid"),
}

def columns(rel):
    name = "".join(p.capitalize() for p in rel.split("_")) + "Data.kt"
    text = open(os.path.join(REG, name), encoding="utf-8").read()
    m = re.search(r"override val columns = listOf\((.*?)\)\n", text)
    return re.findall(r'"([^"]+)"', m.group(1))

def main():
    rels = sys.argv[1:] or list(SPEC)
    out = ["-- sqlstate: exact"]
    for rel in rels:
        filt, key = SPEC[rel]
        out.append("select count(*) from %s where %s;" % (rel, filt))
        for c in columns(rel):
            out.append("select '%s.%s', md5(coalesce(string_agg(coalesce(\"%s\"::text, '<null>'), '|' order by %s), '')) from %s where %s;" % (rel, c, c, key, rel, filt))
    path = os.path.join(ROOT, "lethe-bench", "corpus", "synthetic", "catalog-registry.sql")
    open(path, "w").write("\n".join(out) + "\n")
    print("wrote %s: %d statements" % (path, len(out) - 1))

main()
