#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Rewrites references to documents that are left out of the public tree (tools/public-tree-exclude.txt), so that no link or path in the exported tree dangles.
Used by tools/make-public-tree.sh on the exported copy only; the working repository keeps its text. Usage: tools/public-tree-rewrite.py <exported-dir>"""
import os, re, sys
root = sys.argv[1]
rules = [
    (re.compile(r"\[([^\]]+)\]\((?:\.\./|\./)*(?:docs/)?plans/[^)]*\)"), r"\1"),                           # markdown links into docs/plans
    (re.compile(r"\[([^\]]+)\]\((?:\.\./|\./)*(?:docs/)?STATUS-LOG\.md[^)]*\)"), r"\1"),
    (re.compile(r"`docs/plans/([A-Za-z0-9_.-]+?)(?:\.md)?`"), r"the working plan \1 (kept by the maintainers, not in this repository)"),
    (re.compile(r"`docs/plans/`"), r"the working plans (kept by the maintainers, not in this repository)"),
    (re.compile(r"docs/plans/([A-Za-z0-9_.-]+?)\.md"), r"working plan \1 (not in this repository)"),
    (re.compile(r"`docs/STATUS-LOG\.md`|docs/STATUS-LOG\.md"), r"the maintainers' status log (not in this repository)"),
    (re.compile(r"docs/plans/"), r"working plans (not in this repository)"),
]
EXT = (".md", ".kt", ".java", ".yml", ".yaml", ".sh", ".py", ".txt", ".xml")
changed = 0
for d, dirs, names in os.walk(root):
    dirs[:] = [x for x in dirs if x != ".git"]
    for n in names:
        if not n.endswith(EXT) or os.path.relpath(d, root).startswith("tools"): continue
        p = os.path.join(d, n)
        try: t = open(p, encoding="utf-8").read()
        except UnicodeDecodeError: continue
        u = t
        for rx, rep in rules: u = rx.sub(rep, u)
        if u != t: open(p, "w", encoding="utf-8").write(u); changed += 1
print(f"rewrote references in {changed} files")
