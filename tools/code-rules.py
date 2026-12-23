#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Coding rules for the Kotlin sources, enforced as a ratchet: a file may never have more violations of a rule than the baseline says, so old code is cleaned up when it is
touched and new code starts clean (docs/CODING-RULES.md).

Rules (production sources of lethe-*/src/main; tests only for `bang`):
  bang   no non-null assertion `!!`: handle the null (`?:` with an error that says what was missing, `requireNotNull`, `checkNotNull`, a `when`), or make the type non-null
  fqn    no fully qualified class name written inline (`com.sunbeamforce.lethe.x.Y(...)`): import it (a clash of two simple names is the one exception)
  long   no line longer than 160 characters (aim for 120): wrap calls, queries, fixtures
  print  no `System.err`, `System.out` or `println` left in production code: a debugging line is removed before the commit

Usage: tools/code-rules.py [--update] [--list]
  (no option)  compare with tools/code-rules-baseline.json; exit 1 when any file got worse; print what improved
  --list       also print every violation in the files that are worse than the baseline (what to fix)
  --update     write the baseline from the current tree; refused when it would raise any count (fix the code instead), except with --allow-increase
"""
import json, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
BASELINE = os.path.join(HERE, "code-rules-baseline.json")
RULES = ["bang", "fqn", "long", "print"]
MAIN_ONLY_PRINT_SKIP = ("lethe-bench", "lethe-conformance", "lethe-capture", "lethe-testkit")

def files():
    for mod in sorted(os.listdir(ROOT)):
        for kind in ("main", "test"):
            base = os.path.join(ROOT, mod, "src", kind)
            for dp, _, fs in os.walk(base):
                for f in fs:
                    if f.endswith(".kt"): yield mod, kind, os.path.join(dp, f)

STRING = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])\'')

def code_lines(text):
    """The lines of a source file with strings and comments blanked, so that a rule looks at code only (the line numbers stay)."""
    text = STRING.sub(lambda m: re.sub(r"[^\n]", " ", m.group(0)), text)
    text = re.sub(r"/\*[\s\S]*?\*/", lambda m: re.sub(r"[^\n]", " ", m.group(0)), text)
    return [re.sub(r"//.*$", "", l) for l in text.split("\n")]

def violations(mod, kind, path):
    raw = open(path, encoding="utf-8").read(); lines = raw.split("\n"); code = code_lines(raw); out = {r: [] for r in RULES}
    for i, (l, c) in enumerate(zip(lines, code), 1):
        if "!!" in c: out["bang"] += [(i, l)] * c.count("!!")
        if kind == "main":
            if len(l) > 160: out["long"].append((i, l))
            if re.search(r"\bcom\.sunbeamforce\.lethe\.\w+", c) and not re.match(r"\s*(import|package)\b", c): out["fqn"] += [(i, l)] * len(re.findall(r"\bcom\.sunbeamforce\.lethe\.\w+", c))
            if mod not in MAIN_ONLY_PRINT_SKIP and re.search(r"System\.(err|out)\b|\bprintln\(", c): out["print"].append((i, l))
    return out

def scan():
    result = {r: {} for r in RULES}; detail = {}
    for mod, kind, path in files():
        rel = os.path.relpath(path, ROOT); v = violations(mod, kind, path); detail[rel] = v
        for r in RULES:
            if v[r]: result[r][rel] = len(v[r])
    return result, detail

def added_lines(rel):
    """The line numbers this file has added since HEAD (None when git cannot say): the lines to look at when a file got worse."""
    import subprocess
    r = subprocess.run(["git", "diff", "-U0", "HEAD", "--", rel], cwd=ROOT, capture_output=True, text=True)
    if r.returncode != 0 or not r.stdout: return None
    out = set()
    for m in re.finditer(r"^@@ -\S+ \+(\d+)(?:,(\d+))? @@", r.stdout, re.M):
        start = int(m.group(1)); n = int(m.group(2)) if m.group(2) is not None else 1
        out.update(range(start, start + n))
    return out

def main():
    args = sys.argv[1:]; now, detail = scan()
    base = json.load(open(BASELINE)) if os.path.exists(BASELINE) else {r: {} for r in RULES}
    worse = []; better = 0
    for r in RULES:
        for f in set(now[r]) | set(base.get(r, {})):
            a, b = now[r].get(f, 0), base.get(r, {}).get(f, 0)
            if a > b: worse.append((r, f, b, a))
            elif a < b: better += b - a
    if "--update" in args:
        if worse and "--allow-increase" not in args: print("refused: these got worse, fix the code:", *[f"{r} {f} {b}->{a}" for r, f, b, a in worse], sep="\n  "); sys.exit(1)
        json.dump({r: dict(sorted(now[r].items())) for r in RULES}, open(BASELINE, "w"), indent=1); open(BASELINE, "a").write("\n")
        print("baseline written:", {r: sum(now[r].values()) for r in RULES}); return
    for r, f, b, a in sorted(worse):
        print(f"WORSE {r:5s} {f}: {b} -> {a}")
        if "--list" in args:
            added = added_lines(f)
            seen = set()
            for i, l in detail[f][r]:
                if (added is None or i in added) and i not in seen: seen.add(i); print(f"   {f}:{i}: {l.strip()[:140]}")
    print("code rules:", {r: sum(now[r].values()) for r in RULES}, f"({better} fewer than the baseline)" if better else "")
    sys.exit(1 if worse else 0)

if __name__ == "__main__": main()
