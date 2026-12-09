#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Bake-off driver (M0 WP4). Stage 1 (default): per candidate N cold starts, each in a fresh JVM timed from outside, then one warm 'ops' run.
Stage 2 (STAGE=2): memory per database, four parallel JVM forks (FORK_REPS repetitions), concurrency and locking.
Usage: [STAGE=2] run-bakeoff.py <output-file> [candidate-id ...]. Requires lethe-bench/target/classpath.txt (see docs/compat/bakeoff-method.md)."""
import os, subprocess, sys, time, statistics, json, platform

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
out = sys.argv[1]
ids = sys.argv[2:] or ["h2-pg-mode", "zonky-default", "zonky-tuned", "testcontainers-default", "testcontainers-tuned", "pglite4j"]
cp = os.path.join(root, "lethe-bench/target/classes") + ":" + open(os.path.join(root, "lethe-bench/target/classpath.txt")).read().strip()
java = os.path.join(os.environ["JAVA_HOME"], "bin/java")
COLD_RUNS = int(os.environ.get("COLD_RUNS", "20"))
STAGE = os.environ.get("STAGE", "1")
FORK_REPS = int(os.environ.get("FORK_REPS", "5"))
PARALLEL = int(os.environ.get("PARALLEL", "4"))

def sh(cmd):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True).stdout.strip()

def run(id, mode):
    t = time.perf_counter()
    p = subprocess.run([java, "-Xmx2g", "-cp", cp, "com.sunbeamforce.lethe.bench.BakeoffKt", id, mode], capture_output=True, text=True, cwd=root)
    wall = (time.perf_counter() - t) * 1000
    return wall, [l for l in p.stdout.splitlines() if l.startswith("RESULT")], p.returncode, p.stderr[-300:]

with open(out, "w") as f:
    def w(s=""): f.write(s + "\n"); f.flush()
    w(f"# bake-off session  {time.strftime('%Y-%m-%d %H:%M:%S %z')}")
    w(f"host: {platform.platform()} {platform.machine()}  java: {sh(java + ' -version 2>&1 | head -1')}")
    w(f"load average before: {sh('uptime')}")
    w(f"docker containers running before: {sh('docker ps -q | wc -l')}")
    w(f"candidates: {ids}  cold runs: {COLD_RUNS}")
    for id in ids:
        w(f"\n## {id}")
        if STAGE == "2":
            for mode in ("mem", "conc"):
                wall, res, rc, err = run(id, mode)
                if rc != 0: w(f"{mode} FAILED rc={rc} {err!r}")
                for l in res: w(l)
            walls = []
            for rep in range(FORK_REPS):
                t0 = time.perf_counter()
                procs = [subprocess.Popen([java, "-Xmx2g", "-cp", cp, "com.sunbeamforce.lethe.bench.BakeoffKt", id, "fork"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, cwd=root) for _ in range(PARALLEL)]
                outs = [p.communicate() for p in procs]
                group = (time.perf_counter() - t0) * 1000
                oks = [p.returncode == 0 for p in procs]
                per = [int(l.split("total_ms=")[1]) for o, _ in outs for l in o.splitlines() if l.startswith("RESULT fork")]
                w(f"FORK {id} rep={rep} parallel={PARALLEL} group_wall_ms={group:.0f} per_fork_ms={per} all_ok={all(oks)}")
                if all(oks): walls.append(group)
                else: w("  errors: " + " | ".join(e[-160:] for _, e in outs if e))
            if walls:
                s = sorted(walls); w(f"FORK-SUMMARY {id} parallel={PARALLEL} n={len(s)} group wall median={statistics.median(s):.0f}ms max={s[-1]:.0f}ms")
            continue
        walls, firsts = [], []
        for i in range(COLD_RUNS):
            wall, res, rc, err = run(id, "cold")
            if rc != 0 or not res:
                w(f"cold run {i} FAILED rc={rc} {err!r}"); continue
            walls.append(wall)
            fields = dict(kv.split("=") for kv in res[0].split()[3:])
            firsts.append(int(fields["total_ms"]))
            w(f"COLD {id} run={i} process_wall_ms={wall:.0f} in_jvm_total_ms={fields['total_ms']} start_ms={fields['start_ms']} first_query_ms={fields['first_query_ms']}")
        if walls:
            s = sorted(walls); j = sorted(firsts)
            w(f"COLD-SUMMARY {id} n={len(walls)} process_wall median={statistics.median(s):.0f}ms p95={s[min(len(s)-1, int(len(s)*0.95))]:.0f}ms | in-JVM start+first-query median={statistics.median(j):.0f}ms p95={j[min(len(j)-1, int(len(j)*0.95))]:.0f}ms")
        wall, res, rc, err = run(id, "ops")
        if rc != 0: w(f"ops FAILED rc={rc} {err!r}")
        for l in res: w(l)
    w(f"\nload average after: {sh('uptime')}")
    w(f"docker containers running after: {sh('docker ps -q | wc -l')}")
