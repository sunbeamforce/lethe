#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Checks the built site (site/dist): every internal link and #anchor resolves; nothing is loaded from another server (scripts, styles, fonts, images,
frames: the footer promises that); no tracking or CDN host names appear in the output. Exit code 1 on any finding."""
import os, pathlib, re, sys
from html.parser import HTMLParser

DIST = pathlib.Path(__file__).resolve().parent / "dist"
BASE = os.environ.get("LETHE_BASE", "/lethe").rstrip("/")
findings = []
if not DIST.is_dir(): sys.exit("site/dist does not exist: run the build first")

class P(HTMLParser):
    def __init__(self): super().__init__(); self.links = []; self.loads = []; self.ids = set()
    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if "id" in a: self.ids.add(a["id"])
        if tag == "a" and a.get("href"): self.links.append(a["href"])
        if tag in ("script", "img", "iframe", "source", "video", "audio") and a.get("src"): self.loads.append((tag, a["src"]))
        if tag == "link" and a.get("href") and a.get("rel", "") not in ("canonical", "alternate", "sitemap"): self.loads.append((tag, a["href"]))
        if tag == "link" and a.get("rel") == "sitemap": self.links.append(a["href"])

pages = {}
for f in sorted(DIST.rglob("*.html")):
    p = P(); p.feed(f.read_text()); pages[f] = p

def target_file(url_path):
    rel = url_path[len(BASE):] if BASE and url_path.startswith(BASE) else url_path
    t = DIST / rel.lstrip("/")
    if t.is_dir(): t = t / "index.html"
    return t

for f, p in pages.items():
    here = f.relative_to(DIST).as_posix()
    for tag, src in p.loads:
        if re.match(r"(https?:)?//", src): findings.append(f"{here}: <{tag}> loads from another server: {src}")
    for href in p.links:
        if re.match(r"[a-z][a-z0-9+.-]*:", href) or href.startswith("//"): continue
        path, _, frag = href.partition("#")
        path = path.split("?")[0]
        if not path: t = f
        elif path.startswith("/"): t = target_file(path)
        else: t = (f.parent / path).resolve(); t = t / "index.html" if t.is_dir() else t
        if not t.exists(): findings.append(f"{here}: broken link {href}"); continue
        if frag and t.suffix == ".html" and t in pages and frag not in pages[t].ids: findings.append(f"{here}: no #{frag} in {t.relative_to(DIST).as_posix()}")
for f in list(DIST.rglob("*.css")) + list(DIST.rglob("*.js")) + list(DIST.rglob("*.html")):
    t = f.read_text(errors="ignore")
    for m in re.finditer(r"@import\s+(?:url\()?['\"]?https?://[^'\")\s]+|url\(\s*['\"]?https?://[^'\")\s]+", t):
        findings.append(f"{f.relative_to(DIST).as_posix()}: CSS loads from another server: {m.group(0)[:80]}")
    for host in ("googleapis.com", "gstatic.com", "googletagmanager", "google-analytics", "cloudflareinsights", "jsdelivr.net", "unpkg.com", "cdnjs", "plausible.io", "fonts.bunny"):
        if host in t: findings.append(f"{f.relative_to(DIST).as_posix()}: mentions {host}")
for x in findings[:60]: print("FINDING", x)
print(f"check-site: {len(pages)} pages, {len(findings)} findings")
sys.exit(1 if findings else 0)
