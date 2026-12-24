#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Measures what a real PostgreSQL prints for EXPLAIN of two-table joins while one quantity varies (plan M7c, stage H1).

Everything here is measured output of a server started from an image; no planner source is read. Each series writes
tools/explain-fit/data/<series>.csv with one row per measured point: the parameters and the top join node's name, startup cost,
total cost and row estimate. Tables stay under 30,000 rows (above that the server samples its statistics) and parallel plans are off.

Usage: tools/explain-fit/measure.py [--image postgres:16] SERIES...   (series: anti-outer, anti-inner, ...; no argument lists them)
Needs: Docker."""
import argparse, csv, json, pathlib, re, subprocess, sys, time, uuid

DATA = pathlib.Path(__file__).resolve().parent / "data"
NAME = "lethe-fit-" + uuid.uuid4().hex[:6]


def sh(*cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


def start(image):
    sh("docker", "run", "-d", "--name", NAME, "-e", "POSTGRES_PASSWORD=x", image)
    for _ in range(60):
        if "accepting" in sh("docker", "exec", NAME, "pg_isready").stdout:
            time.sleep(2)
            return
        time.sleep(1)
    sys.exit("the server did not start")


def stop():
    sh("docker", "rm", "-f", NAME)


def psql(sql):
    r = sh("docker", "exec", "-i", NAME, "psql", "-X", "-q", "-At", "-U", "postgres", "-v", "ON_ERROR_STOP=1", input=sql)
    if r.returncode != 0:
        raise RuntimeError(r.stderr + sql)
    return r.stdout


def plan(sql):
    """The first join node of the plan: (name, startup, total, rows, width) and the whole text."""
    text = psql("set max_parallel_workers_per_gather = 0;\nexplain " + sql + ";")
    for line in text.splitlines():
        m = re.search(r"(\w[\w ]*?)\s+\(cost=([\d.]+)\.\.([\d.]+) rows=(\d+) width=(\d+)\)", line)
        if m and ("Join" in m[1] or "Nested Loop" in m[1]):
            return (m[1].strip(), float(m[2]), float(m[3]), int(m[4]), int(m[5])), text
    return None, text


def tables(inner_rows, inner_nd, outer_rows, outer_nd, outer_null=0.0):
    """An inner table of [inner_rows] rows with [inner_nd] distinct keys and an outer table with [outer_rows] rows and [outer_nd] distinct keys."""
    nulls = f"case when random() < {outer_null} then null else g % {outer_nd} end" if outer_null else f"g % {outer_nd}"
    return (
        "drop table if exists inn; drop table if exists o;\n"
        f"create table inn (id int, ref int); insert into inn select g, g % {inner_nd} from generate_series(1, {inner_rows}) g; analyze inn;\n"
        f"create table o (id int, k int); insert into o select g, {nulls} from generate_series(1, {outer_rows}) g; analyze o;\n"
    )


ANTI = "select * from o where not exists (select 1 from inn where inn.ref = o.k)"
SEMI = "select * from o where exists (select 1 from inn where inn.ref = o.k)"
INNER = "select * from o join inn on o.k = inn.ref"
LEFT = "select * from o left join inn on o.k = inn.ref"


def series_grid(name, query, inner_rows, inner_nds, outer_sizes, outer_nds=(None,)):
    rows = []
    for ir in inner_rows:
        for ind in inner_nds:
            nd = min(ind, ir)
            for o in outer_sizes:
                for outer_nd in outer_nds:
                    psql(tables(ir, nd, o, outer_nd or nd))
                    node, _ = plan(query)
                    listing = psql("select relname, relpages from pg_class where relname in ('o','inn') order by 1").split()
                    pages = {x.split("|")[0]: int(x.split("|")[1]) for x in listing}
                    rows.append({
                        "series": name, "inner_rows": ir, "inner_nd": nd, "outer_rows": o, "outer_nd": outer_nd or nd,
                        "outer_pages": pages.get("o", ""), "inner_pages": pages.get("inn", ""),
                        "node": node[0] if node else "", "startup": node[1] if node else "", "total": node[2] if node else "",
                        "rows": node[3] if node else "", "width": node[4] if node else "",
                    })
    return rows


SERIES = {
    # the integer term of the Hash Anti Join total: vary the outer size on one line for several inner sizes
    "anti-outer": lambda: series_grid("anti-outer", ANTI, [200, 400, 900, 1600], [50], list(range(25, 1500, 25))),
    "anti-inner": lambda: series_grid("anti-inner", ANTI, list(range(100, 2000, 100)), [50], [300, 600, 900]),
    # unmatched outer keys: the output rows and what the join costs beyond the two scans
    "anti-nd": lambda: series_grid("anti-nd", ANTI, [900], [90], list(range(100, 1300, 100)), [90, 100, 120, 150, 200, 300, 600]),
    "semi-nd": lambda: series_grid("semi-nd", SEMI, [900], [90], list(range(100, 1300, 100)), [90, 100, 120, 150, 200, 300, 600]),
    "inner-outer": lambda: series_grid("inner-outer", INNER, [200, 900], [50], list(range(25, 1500, 50))),
}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--image", default="postgres:16")
    ap.add_argument("names", nargs="*")
    args = ap.parse_args()
    if not args.names:
        print("\n".join(sorted(SERIES)))
        return
    DATA.mkdir(exist_ok=True)
    start(args.image)
    try:
        for n in args.names:
            rows = SERIES[n]()
            with open(DATA / f"{n}.csv", "w", newline="") as f:
                w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
                w.writeheader()
                w.writerows(rows)
            print(f"{n}: {len(rows)} points")
    finally:
        stop()


if __name__ == "__main__":
    main()
