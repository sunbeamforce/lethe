#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Generates the site's pages (site/src/content/docs, git-ignored) from the Markdown files of the repository. There is no second copy of any page:
the files in docs/ (and the few root files) are the source, and this script only adds the front matter Starlight needs, drops the page's own H1 (it
becomes the title), rewrites links between pages to site addresses (`site:name` links to a file of the built site) and every other link to the file on GitHub, and sets the version in dependency
coordinates to the released version, so the site shows the latest release even if a page was not bumped.

Usage: site/prepare.py [--version X.Y.Z]      (default: $LETHE_VERSION, else the newest dated release in CHANGELOG.md; the workflow passes the latest release tag)
Environment: LETHE_BASE (default /lethe) is the path the site is served under."""
import json, os, pathlib, re, shutil, sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SITE = ROOT / "site"
OUT = SITE / "src" / "content" / "docs"
BASE = os.environ.get("LETHE_BASE", "/lethe").rstrip("/")
GH = "https://github.com/sunbeamforce/lethe"
args = sys.argv[1:]
version = args[args.index("--version") + 1] if "--version" in args else (os.environ.get("LETHE_VERSION") or None)
if version is None:
    m = re.search(r"^## \[(\d+\.\d+\.\d+)\] - \d{4}-\d{2}-\d{2}", (ROOT / "CHANGELOG.md").read_text(), re.M)
    version = m.group(1) if m else sys.exit("no released version in CHANGELOG.md")
version = version.lstrip("v")

COMPAT = ["equivalence-dashboard", "known-gaps", "catalog-coverage", "function-coverage", "version-gaps", "matrix", "ci-claims", "g2-report", "benchmark-refresh-2026-12-09", "pg17-known-gaps", "explain", "serializable",
          "table-locks", "roles-privileges-and-row-security", "type-aliases", "licence-report"]
PAGES = {}  # source path (relative to the repository) -> slug
for p in sorted((ROOT / "docs" / "guides").glob("*.md")): PAGES[f"docs/guides/{p.name}"] = f"guides/{p.stem}"
PAGES["docs/api.md"] = "reference/api"
for c in COMPAT: PAGES[f"docs/compat/{c}.md"] = f"evidence/{c}"
for p in sorted((ROOT / "docs" / "adr").glob("[0-9]*.md")): PAGES[f"docs/adr/{p.name}"] = f"decisions/{p.stem}"
PAGES.update({"docs/ROADMAP.md": "project/roadmap", "docs/STATUS.md": "project/status", "CHANGELOG.md": "project/changelog", "SECURITY.md": "project/security",
              "CONTRIBUTING.md": "project/contributing", "docs/RELEASING.md": "project/releasing", "site/THIRD-PARTY.md": "project/website-licences"})

def plain(t): return re.sub(r"\s+", " ", re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", t).replace("`", "").replace("*", "")).strip()

def rewrite_target(src_rel, target):
    if target.startswith("site:"): return f"{BASE}/{target[5:]}"  # a file that exists only in the built site (checked by check-site.py)
    if re.match(r"[a-z][a-z0-9+.-]*:", target) or target.startswith("#") or target.startswith("/"): return target
    path, _, anchor = target.partition("#")
    resolved = (ROOT / src_rel).parent.joinpath(path).resolve()
    try: rel = resolved.relative_to(ROOT).as_posix()
    except ValueError: return target
    suffix = ("#" + anchor) if anchor else ""
    if rel in PAGES: return f"{BASE}/{PAGES[rel]}/{suffix}"
    if resolved.is_dir(): return f"{GH}/tree/main/{rel}"
    if resolved.exists(): return f"{GH}/blob/main/{rel}{suffix}"
    return target

def convert(src_rel):
    text = (ROOT / src_rel).read_text()
    text = re.sub(r"<!--.*?-->\n?", "", text, flags=re.S)
    m = re.match(r"\s*# (.+)\n", text)
    title = plain(m.group(1)) if m else pathlib.Path(src_rel).stem
    if m: text = text[m.end():]
    parts = re.split(r"(```.*?```)", text, flags=re.S)  # leave code blocks alone
    for i in range(0, len(parts), 2):
        s = parts[i]
        s = re.sub(r"\]\(([^)\s]+)\)", lambda mm: "](" + rewrite_target(src_rel, mm.group(1)) + ")", s)
        s = re.sub(r"^(\[[^\]]+\]:\s*)(\S+)", lambda mm: mm.group(1) + rewrite_target(src_rel, mm.group(2)), s, flags=re.M)
        parts[i] = s
    body = "".join(parts)
    body = re.sub(r"(lethe-[a-z0-9-]+:)\d+\.\d+\.\d+", r"\g<1>" + version, body)
    body = re.sub(r"(<artifactId>lethe-[a-z0-9-]+</artifactId>\s*<version>)\d+\.\d+\.\d+(</version>)", r"\g<1>" + version + r"\g<2>", body)
    fm = f"---\ntitle: {json.dumps(title)}\neditUrl: {json.dumps(f'{GH}/edit/main/{src_rel}')}\n---\n\n"
    return fm + body.lstrip("\n")

if OUT.exists(): shutil.rmtree(OUT)
for src, slug in PAGES.items():
    if not (ROOT / src).is_file(): sys.exit(f"missing source {src}")
    dest = OUT / f"{slug}.md"
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(convert(src))
landing = (SITE / "landing" / "index.mdx").read_text().replace("{{BASE}}", BASE).replace("{{VERSION}}", version)
(OUT / "index.mdx").write_text(landing)
print(f"prepare: {len(PAGES)} pages + landing, version {version}, base {BASE or '/'}")
