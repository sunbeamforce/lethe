#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Fetches PostgreSQL's regression test inputs (the SQL scripts, the schedule and the data files; test inputs, not server code) into bench/pg-regress/<tag>/,
which is git-ignored: the suite itself is never part of this repository, only numbers derived from it are published.
Usage: tools/regress/fetch.py [REL_16_STABLE]"""
import json, pathlib, sys, urllib.request

tag = sys.argv[1] if len(sys.argv) > 1 else "REL_16_STABLE"
root = pathlib.Path(__file__).resolve().parents[2] / "bench" / "pg-regress" / tag
base = f"https://raw.githubusercontent.com/postgres/postgres/{tag}/src/test/regress"
def get(url): return urllib.request.urlopen(url, timeout=60).read()
(root / "sql").mkdir(parents=True, exist_ok=True); (root / "data").mkdir(exist_ok=True)
schedule = get(f"{base}/parallel_schedule").decode()
(root / "parallel_schedule").write_text(schedule)
order = [n for l in schedule.splitlines() if l.startswith("test:") for n in l.split()[1:]]
(root / "order.txt").write_text("\n".join(order) + "\n")
for n in order:
    (root / "sql" / f"{n}.sql").write_bytes(get(f"{base}/sql/{n}.sql"))
listing = json.loads(get(f"https://api.github.com/repos/postgres/postgres/contents/src/test/regress/data?ref={tag}"))
for f in listing: (root / "data" / f["name"]).write_bytes(get(f["download_url"]))
print(f"fetched {len(order)} scripts and {len(listing)} data files into {root}")
