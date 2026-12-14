#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Runs PostgreSQL's regression scripts through real psql against a real PostgreSQL (the oracle) and against Lethe, one new session per script, the database
carried over from script to script in schedule order, as pg_regress does. Output goes to bench/pg-regress/<tag>/out/<run>/{oracle,lethe}/<script>.out; analyze.py
compares it.

SECURITY: Lethe has no authentication (`trust`). Every server here runs in a container on a private container network with NO published ports, and nothing in this
script binds anything on the host. Do not change that.

Usage: tools/regress/run.py [--tag REL_16_STABLE] [--oracle-image postgres:16] [--limit N] [--no-build]
Needs: Docker, JDK 21 and Maven (offline, to compile the Lethe modules), the suite fetched by tools/regress/fetch.py."""
import argparse, datetime, json, pathlib, re, subprocess, sys, threading, time, uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
ap = argparse.ArgumentParser()
ap.add_argument("--tag", default="REL_16_STABLE"); ap.add_argument("--oracle-image", default="postgres:16"); ap.add_argument("--limit", type=int, default=0)
ap.add_argument("--no-build", action="store_true"); ap.add_argument("--timeout", type=int, default=300)
args = ap.parse_args()
suite = ROOT / "bench" / "pg-regress" / args.tag
if not (suite / "order.txt").exists(): sys.exit("fetch the suite first: tools/regress/fetch.py " + args.tag)
run_id = datetime.datetime.now().strftime("%Y%m%d-%H%M%S"); out = suite / "out" / run_id
for side in ("oracle", "lethe"): (out / side).mkdir(parents=True)
uid = uuid.uuid4().hex[:8]; net = f"lethe-regress-{uid}"; names = {k: f"lethe-regress-{k}-{uid}" for k in ("oracle", "lethe", "client")}
def sh(*cmd, check=True, **kw): return subprocess.run(cmd, check=check, capture_output=True, text=True, errors="surrogateescape", **kw)   # some scripts print bytes that are not UTF-8: keep them

# 1. the scripts, with server-side COPY FROM file rewritten to client-side \copy (works against both servers); some scripts are not UTF-8, so bytes are preserved
sqlx = suite / "sqlx"; sqlx.mkdir(exist_ok=True)
for f in (suite / "sql").glob("*.sql"):
    t = f.read_bytes().decode("latin-1")
    t = re.sub(r"(?im)^copy\s+(.+?)\s+from\s+(:'\w+')(.*?);[ \t]*$", lambda m: "\\copy " + m.group(1) + " from " + m.group(2) + m.group(3), t)
    (sqlx / f.name).write_bytes(t.encode("latin-1"))

# 2. the Lethe classpath: compile the modules, then the third-party jars plus the module class directories
cp_file = suite / "lethe-classpath.txt"
if not args.no_build:
    # one invocation: the reactor resolves the sibling modules from target/classes (lethe-server, built last, writes the file last)
    sh("mvn", "-o", "-B", "-q", "compile", "dependency:build-classpath", "-pl", "lethe-server", "-am", "-Dmdep.excludeGroupIds=com.sunbeamforce", f"-Dmdep.outputFile={cp_file}", cwd=ROOT)
classpath = cp_file.read_text().strip() + ":" + ":".join(str(ROOT / m / "target" / "classes") for m in ("lethe-server", "lethe-engine", "lethe-sql"))
bind_dir = suite / "bind"; bind_dir.mkdir(exist_ok=True)
sh("javac", "-cp", classpath, "-d", str(bind_dir), str(pathlib.Path(__file__).with_name("Bind.java")))
m2 = pathlib.Path.home() / ".m2" / "repository"

def cleanup():
    for n in names.values(): sh("docker", "rm", "-f", n, check=False)
    sh("docker", "network", "rm", net, check=False)

try:
    sh("docker", "network", "create", net)
    major = args.oracle_image.split(":")[1].split("-")[0]
    sh("docker", "run", "-d", "--name", names["oracle"], "--network", net, "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "-e", "POSTGRES_INITDB_ARGS=--no-locale -E UTF8", args.oracle_image)
    sh("docker", "run", "-d", "--name", names["lethe"], "--network", net, "-v", f"{m2}:{m2}:ro", "-v", f"{ROOT}:{ROOT}:ro",
       "eclipse-temurin:21-jre", "java", "-Xmx2g", "-Dlethe.collation=C", "-cp", f"{classpath}:{bind_dir}", "Bind", "55433")
    sh("docker", "run", "-d", "--name", names["client"], "--network", net, "-v", f"{suite}:/regress:ro", args.oracle_image, "sleep", "86400")
    def psql(host, port, user, db, *more, timeout=None):
        return sh("docker", "exec", "-e", "PGTZ=PST8PDT", "-e", "PGDATESTYLE=Postgres, MDY", "-e", "PG_ABS_SRCDIR=/regress", "-e", "PG_LIBDIR=/nonexistent", "-e", "PG_DLSUFFIX=.so",
                  names["client"], *(["timeout", str(timeout)] if timeout else []), "psql", "-X", "-h", host, "-p", port, "-U", user, "-d", db, *more, check=False)
    for _ in range(60):   # wait until both servers answer
        a = psql(names["oracle"], "5432", "postgres", "postgres", "-Atc", "select 1"); b = psql(names["lethe"], "55433", "lethe", "lethe", "-Atc", "select 1")
        if a.stdout.strip() == "1" and b.stdout.strip() == "1": break
        time.sleep(2)
    else: sys.exit("the servers did not come up")
    psql(names["oracle"], "5432", "postgres", "postgres", "-c", "create database regression")
    versions = {"oracle": psql(names["oracle"], "5432", "postgres", "regression", "-Atc", "select version()").stdout.strip(),
                "lethe": psql(names["lethe"], "55433", "lethe", "regression", "-Atc", "select version()").stdout.strip()}
    order = (suite / "order.txt").read_text().split()
    if args.limit: order = order[:args.limit]
    meta = {"tag": args.tag, "run": run_id, "versions": versions, "lethe_commit": sh("git", "rev-parse", "--short", "HEAD", cwd=ROOT).stdout.strip(), "files": {}}
    def side(name, host, port, user):
        for n in order:
            t = time.time()
            r = psql(host, port, user, "regression", "-q", "-a", "-v", "VERBOSITY=sqlstate", "-v", "SHOW_CONTEXT=never", "-v", "HIDE_TABLEAM=on", "-v", "HIDE_TOAST_COMPRESSION=on",
                     "-f", f"/regress/sqlx/{n}.sql", timeout=args.timeout)
            (out / name / f"{n}.out").write_text(r.stdout + "\n--STDERR--\n" + r.stderr, errors="surrogateescape")
            meta["files"].setdefault(n, {})[name] = {"rc": r.returncode, "seconds": round(time.time() - t, 1)}
            print(f"{name} {n} rc={r.returncode} {time.time() - t:.1f}s", flush=True)
    th = [threading.Thread(target=side, args=("oracle", names["oracle"], "5432", "postgres")), threading.Thread(target=side, args=("lethe", names["lethe"], "55433", "lethe"))]
    [t.start() for t in th]; [t.join() for t in th]
    (out / "run.json").write_text(json.dumps(meta, indent=1))
    print("done:", out)
finally:
    cleanup()
