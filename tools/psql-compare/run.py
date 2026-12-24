#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Runs psql's own meta commands (\\d, \\df, \\dT, ...) against a real PostgreSQL and against Lethe and compares the text (plan M10 W4e, gate G6).

The fixture (lethe-bench/corpus/psql/fixture.sql) is applied to both, then each line of lethe-bench/corpus/psql/commands.txt is run as `psql -c '<command>'`. The client is the
psql of the oracle's image, so both servers meet the same psql. Output goes to bench/psql-compare/<run>/{oracle,lethe}/NNN.out and report.md names the commands that differ.

SECURITY: as in tools/regress/run.py: Lethe has no authentication, so every server runs in a container on a private network with NO published ports.

Usage: tools/psql-compare/run.py [--oracle-image postgres:17] [--only SUBSTRING] [--keep] [--online]
Needs: Docker, JDK 21 and Maven (offline, to compile the Lethe modules)."""
import argparse, datetime, difflib, pathlib, subprocess, sys, time, uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
ap = argparse.ArgumentParser()
ap.add_argument("--oracle-image", default="postgres:17"); ap.add_argument("--only", default=""); ap.add_argument("--set", default="psql", help="the directory under lethe-bench/corpus with fixture.sql and commands.txt"); ap.add_argument("--classify", action="store_true", help="count identical, refused (named 0A000) and silently different instead of failing on any difference"); ap.add_argument("--online", action="store_true", help="let Maven download (CI); the default builds offline"); ap.add_argument("--keep", action="store_true", help="leave the containers running (stop them with docker rm -f); prints their names")
ap.add_argument("--jvm-arg", action="append", default=[], help="an extra argument for the Lethe JVM, e.g. -Dlethe.explain.anti=true")
args = ap.parse_args()
corpus = ROOT / "lethe-bench" / "corpus" / args.set
run_id = datetime.datetime.now().strftime("%Y%m%d-%H%M%S"); base = ROOT / "bench" / "psql-compare" / run_id
for side in ("oracle", "lethe"): (base / side).mkdir(parents=True)
uid = uuid.uuid4().hex[:8]; net = f"lethe-psql-{uid}"; names = {k: f"lethe-psql-{k}-{uid}" for k in ("oracle", "lethe", "client")}
def sh(*cmd, check=True, **kw): return subprocess.run(cmd, check=check, capture_output=True, text=True, errors="surrogateescape", **kw)

cp_file = base / "lethe-classpath.txt"
sh("mvn", *([] if args.online else ["-o"]), "-B", "-q", "compile", "dependency:build-classpath", "-pl", "lethe-server", "-am", "-Dmdep.excludeGroupIds=com.sunbeamforce", f"-Dmdep.outputFile={cp_file}", cwd=ROOT)
classpath = cp_file.read_text().strip() + ":" + ":".join(str(ROOT / m / "target" / "classes") for m in ("lethe-server", "lethe-engine", "lethe-sql"))
bind_dir = base / "bind"; bind_dir.mkdir()
sh("javac", "-cp", classpath, "-d", str(bind_dir), str(ROOT / "tools" / "regress" / "Bind.java"))
m2 = pathlib.Path.home() / ".m2" / "repository"

def cleanup():
    for n in names.values(): sh("docker", "rm", "-f", n, check=False)
    sh("docker", "network", "rm", net, check=False)

try:
    sh("docker", "network", "create", net)
    sh("docker", "run", "-d", "--name", names["oracle"], "--network", net, "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "-e", "POSTGRES_INITDB_ARGS=--no-locale -E UTF8", args.oracle_image)
    sh("docker", "run", "-d", "--name", names["lethe"], "--network", net, "-v", f"{m2}:{m2}:ro", "-v", f"{ROOT}:{ROOT}:ro", "eclipse-temurin:21-jre",
       "java", "-Xmx2g", "-Dlethe.collation=C", *args.jvm_arg, f"-Dlethe.postgres.version={args.oracle_image.split(':')[1].split('-')[0]}", "-cp", f"{classpath}:{bind_dir}", "Bind", "55433")
    sh("docker", "run", "-d", "--name", names["client"], "--network", net, "-v", f"{corpus}:/corpus:ro", args.oracle_image, "sleep", "86400")
    def psql(host, port, *more):
        return sh("docker", "exec", "-e", "PGTZ=UTC", "-e", "PGCLIENTENCODING=UTF8", names["client"], "psql", "-X", "-h", host, "-p", port, "-U", "postgres", "-d", "regression", *more, check=False)
    sides = {"oracle": (names["oracle"], "5432"), "lethe": (names["lethe"], "55433")}
    for _ in range(60):
        a = sh("docker", "exec", names["client"], "psql", "-X", "-h", names["oracle"], "-U", "postgres", "-d", "postgres", "-Atc", "select 1", check=False)
        b = psql(names["lethe"], "55433", "-Atc", "select 1")
        if a.stdout.strip() == "1" and b.stdout.strip() == "1": break
        time.sleep(2)
    else: sys.exit("the servers did not come up")
    sh("docker", "exec", names["client"], "psql", "-X", "-h", names["oracle"], "-U", "postgres", "-d", "postgres", "-c", "create database regression")
    for side, (host, port) in sides.items():
        r = psql(host, port, "-q", "-v", "ON_ERROR_STOP=0", "-f", "/corpus/fixture.sql")
        (base / side / "000-fixture.out").write_text(r.stdout + "\n--STDERR--\n" + r.stderr)
    commands = [l.rstrip("\n") for l in (corpus / "commands.txt").read_text().splitlines() if l.strip() and not l.startswith("--")]
    differ = []; tally = {"identical": 0, "refused": 0, "different": 0}
    for i, cmd in enumerate(commands, 1):
        if args.only and args.only not in cmd: continue
        outs = {}
        for side, (host, port) in sides.items():
            r = psql(host, port, "-c", cmd)
            outs[side] = r.stdout + (("--STDERR--\n" + r.stderr) if r.stderr.strip() else "")
            (base / side / f"{i:03d}.out").write_text(outs[side])
        same = outs["oracle"] == outs["lethe"]
        refused = (not same) and args.classify and "not supported" in outs["lethe"] and "ERROR" not in outs["oracle"]
        tally["identical" if same else "refused" if refused else "different"] += 1
        print(("same   " if same else "refused " if refused else "DIFFER ") + cmd, flush=True)
        if not same and not refused: differ.append((i, cmd, outs))
    lines = [f"# psql comparison {run_id}", "", f"Oracle `{args.oracle_image}`; {len(commands)} commands; **{len(differ)} differ**.", ""]
    for i, cmd, outs in differ:
        lines += [f"## {i:03d} `{cmd}`", "", "```diff"] + list(difflib.unified_diff(outs["oracle"].splitlines(), outs["lethe"].splitlines(), "oracle", "lethe", lineterm="", n=2))[:60] + ["```", ""]
    (base / "report.md").write_text("\n".join(lines))
    print(f"{len(differ)} of {len(commands)} differ; report: {base / 'report.md'}")
    if args.classify: print("classified:", tally)
    exitcode = 1 if differ else 0
finally:
    if args.keep: print("kept:", " ".join(names.values()))
    else: cleanup()
sys.exit(exitcode if "exitcode" in globals() else 0)
