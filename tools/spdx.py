#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""SPDX headers: `tools/spdx.py --check` fails (exit 1) listing tracked source files without one; `tools/spdx.py --fix` adds them.
Covers *.kt, *.java (// comments), *.sh, *.py (# comments, after a shebang). Third-party material (lethe-bench/corpus) is not source of ours and is skipped."""
import subprocess, sys, os
YEAR = "2026"
HEADER = ["SPDX-License-Identifier: Apache-2.0", f"Copyright {YEAR} Sunbeamforce Limited"]
SKIP_PREFIX = ("lethe-bench/corpus/",)
def files():
    out = subprocess.run(["git", "ls-files"], capture_output=True, text=True, check=True).stdout.split("\n")
    return [f for f in out if f.endswith((".kt", ".java", ".sh", ".py")) and not f.startswith(SKIP_PREFIX) and os.path.isfile(f)]
def comment(f): return "//" if f.endswith((".kt", ".java")) else "#"
def has(text): return "SPDX-License-Identifier" in "\n".join(text.split("\n")[:5])
def main():
    fix = "--fix" in sys.argv; missing = []
    for f in files():
        t = open(f, encoding="utf-8").read()
        if has(t): continue
        missing.append(f)
        if fix:
            c = comment(f); h = "".join(f"{c} {l}\n" for l in HEADER)
            if t.startswith("#!"):
                first, _, rest = t.partition("\n"); t = first + "\n" + h + rest
            else: t = h + t
            open(f, "w", encoding="utf-8").write(t)
    if missing and not fix:
        print("Files without an SPDX header:"); [print("  " + m) for m in missing]; sys.exit(1)
    print(("added to " if fix else "all have headers: ") + str(len(missing) if fix else len(files())))
main()
