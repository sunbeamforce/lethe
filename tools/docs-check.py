#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Checks the documentation against the code and against itself. Exit code 1 on any finding.

1. Snippets: a fenced code block directly after `<!-- verified-by: PATH -->` (in the landing page `{/* verified-by: PATH */}`) must consist of lines that all occur in PATH (the tested file). A snippet that
   was changed in the docs but not in the test that CI runs fails here. In XML lines the version of a com.sunbeamforce artifact is ignored (the test projects take
   it from the BOM); versions are checked by rule 2.
2. Versions: every `lethe-...:X.Y.Z` and every `<artifactId>lethe-...</artifactId><version>X.Y.Z</version>` in README.md and docs/ names the version given by
   --version (default: the newest dated release in CHANGELOG.md).
3. Links: every relative Markdown link in README.md, CONTRIBUTING.md, SECURITY.md, CHANGELOG.md, the module READMEs and docs/ points to a file or directory that
   exists, and a `#anchor` names a heading of the target file (GitHub's rule for heading anchors).
Usage: tools/docs-check.py [--version X.Y.Z]
"""
import re, sys, pathlib

ROOT = pathlib.Path(__file__).resolve().parent.parent
args = sys.argv[1:]
version = args[args.index("--version") + 1] if "--version" in args else None
if version is None:
    m = re.search(r"^## \[(\d+\.\d+\.\d+)\] - \d{4}-\d{2}-\d{2}", (ROOT / "CHANGELOG.md").read_text(), re.M)
    version = m.group(1) if m else None
files = [ROOT / n for n in ("README.md", "CONTRIBUTING.md", "SECURITY.md", "CHANGELOG.md")] + sorted(ROOT.glob("lethe-*/README.md")) + [ROOT / "site" / "landing" / "index.mdx", ROOT / "site" / "README.md"] + sorted(p for p in (ROOT / "docs").rglob("*.md") if "raw" not in p.relative_to(ROOT).parts)
findings = []

_anchor_cache = {}
def anchors(path):
    if path not in _anchor_cache:
        out, seen = set(), {}
        for h in re.findall(r"^#{1,6}\s+(.*?)\s*#*\s*$", re.sub(r"```.*?```", "", path.read_text(), flags=re.S), re.M):
            h = re.sub(r"`|\*|\[|\]\([^)]*\)", "", h) if False else re.sub(r"\]\([^)]*\)", "", h).replace("`", "").replace("*", "").replace("[", "").replace("]", "")
            slug = re.sub(r"[^\w\- ]", "", h.lower()).replace(" ", "-")
            n = seen.get(slug, 0); seen[slug] = n + 1
            out.add(slug if n == 0 else f"{slug}-{n}")
        _anchor_cache[path] = out
    return _anchor_cache[path]

def xml_norm(text):
    """One line, no space between tags, and no version on a com.sunbeamforce artifact (the test projects take it from the BOM; versions are rule 2)."""
    t = re.sub(r">\s+<", "><", re.sub(r"\s+", " ", text).strip())
    return re.sub(r"(<artifactId>lethe-[a-z0-9-]+</artifactId>)<version>[^<]*</version>", r"\1", t)

def norm(line):
    line = re.sub(r"\s+", " ", line.strip())
    if "com.sunbeamforce" in line:
        line = re.sub(r"<version>[^<]*</version>", "", line)
    return line

for f in files:
    text = f.read_text()
    rel = f.relative_to(ROOT)
    # 1. snippets
    for m in re.finditer(r"(?:<!-- verified-by: (\S+) -->|\{/\* verified-by: (\S+) \*/\})\n```[a-z]*\n(.*?)\n```", text, re.S):
        path_s = m.group(1) or m.group(2)
        src = ROOT / path_s
        if not src.is_file():
            findings.append(f"{rel}: verified-by file {path_s} does not exist"); continue
        if m.group(3).lstrip().startswith("<"):  # XML: every <dependency> element must occur in the tested file, whatever its line breaks
            have_xml = xml_norm(src.read_text())
            for el in re.findall(r"<dependency>.*?</dependency>", xml_norm(m.group(3))):
                if el not in have_xml: findings.append(f"{rel}: dependency not found in {path_s}: {el[:100]}")
            continue
        have = {norm(l) for l in src.read_text().splitlines()}
        for l in m.group(3).splitlines():
            if l.strip() and norm(l) not in have:
                findings.append(f"{rel}: snippet line not found in {path_s}: {l.strip()[:90]}")
    # 2. versions
    if version and f.name != "CHANGELOG.md" and "compat" not in f.parts:
        for m in re.finditer(r"lethe-[a-z0-9-]+:(\d+\.\d+\.\d+)(?![\w.-])", text):
            if m.group(1) != version: findings.append(f"{rel}: version {m.group(1)} in '{m.group(0)}', expected {version}")
        for m in re.finditer(r"<artifactId>lethe-[a-z0-9-]+</artifactId>\s*<version>(\d+\.\d+\.\d+)</version>", text):
            if m.group(1) != version: findings.append(f"{rel}: version {m.group(1)} in a lethe dependency, expected {version}")
    # 3. links
    body = re.sub(r"```.*?```", "", text, flags=re.S)
    for m in re.finditer(r"\]\(([^)\s]+)\)", body):
        t = m.group(1)
        if re.match(r"[a-z]+:", t) or t.startswith("{{"): continue  # external, or a site address in the landing page (checked by site/check-site.py)
        target, _, anchor = t.partition("#")
        path = (f.parent / target).resolve() if target else f
        if not path.exists(): findings.append(f"{rel}: broken link {t}"); continue
        if anchor and path.is_file() and path.suffix == ".md" and anchor not in anchors(path):
            findings.append(f"{rel}: link {t}: no heading with that anchor in {path.name}")
for x in findings: print("FINDING", x)
print(f"docs-check: {len(files)} files, version {version}, {len(findings)} findings")
sys.exit(1 if findings else 0)
