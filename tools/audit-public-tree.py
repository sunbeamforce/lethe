#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Audit of a tree that is about to become public (P4, docs/plans/M8-P4-history-and-identity.md).

Usage: tools/audit-public-tree.py <dir> [--patterns FILE] [--gitleaks] [--report FILE]
       tools/audit-public-tree.py --history <git-dir> <rev-range> [--patterns FILE]     (every commit of a range: tree paths, messages, authors)

Exit code 1 when a finding needs action. Output to the terminal names files and the *number* of the matching pattern; the written report (--report) never contains the
patterns or the matched text. The patterns file (default ~/.lethe-audit-patterns, one extended regular expression per line) holds private names and must stay
outside the repository.
"""
import os, re, subprocess, sys, hashlib, shutil
HOME = os.path.expanduser("~")
args = sys.argv[1:]
def opt(name, default=None):
    if name in args:
        i = args.index(name); v = args[i + 1]; del args[i:i + 2]; return v
    return default
def flag(name):
    if name in args: args.remove(name); return True
    return False
patterns_file = opt("--patterns", os.path.join(HOME, ".lethe-audit-patterns"))
report_file = opt("--report"); use_gitleaks = flag("--gitleaks"); history = flag("--history")
patterns = []
if os.path.exists(patterns_file):
    patterns = [re.compile(l.strip()) for l in open(patterns_file, encoding="utf-8") if l.strip() and not l.startswith("#")]
else:
    print(f"FINDING: patterns file {patterns_file} missing: the identity check cannot run"); sys.exit(1)

findings = []   # (category, location, detail without private text)
notes = []
def find(cat, loc, detail): findings.append((cat, loc, detail))

def scan_text(loc, text, label):
    for i, p in enumerate(patterns, 1):
        if p.search(text): find("private-pattern", loc, f"pattern #{i} matches ({label})")

# ---- history mode: every commit of a range --------------------------------------------------------------------------
if history:
    gitdir, rng = args[0], args[1]
    revs = subprocess.run(["git", "-C", gitdir, "rev-list", rng], capture_output=True, text=True, check=True).stdout.split()
    for r in revs:
        meta = subprocess.run(["git", "-C", gitdir, "show", "-s", "--format=%an <%ae>%n%cn <%ce>%n%B", r], capture_output=True, text=True).stdout
        scan_text(f"commit {r[:10]}", meta, "author, committer or message")
        files = subprocess.run(["git", "-C", gitdir, "ls-tree", "-r", "--name-only", r], capture_output=True, text=True).stdout
        scan_text(f"commit {r[:10]}", files, "file names")
        diff = subprocess.run(["git", "-C", gitdir, "show", "--format=", "--no-color", r], capture_output=True, text=True, errors="replace").stdout
        scan_text(f"commit {r[:10]}", diff, "changed content")
    print(f"history audit: {len(revs)} commits in {rng}: {len(findings)} findings")
    for f in findings: print("FINDING:", *f)
    sys.exit(1 if findings else 0)

root = os.path.abspath(args[0])
files = []
for d, dirs, names in os.walk(root):
    dirs[:] = [x for x in dirs if x != ".git"]
    for n in names: files.append(os.path.relpath(os.path.join(d, n), root))
files.sort()
TEXT_EXT = {".md", ".txt", ".kt", ".java", ".xml", ".yml", ".yaml", ".sql", ".tsv", ".sh", ".py", ".json", ".properties", ".mscript", ".c", ".kts", ".imports", ".factories", ".gitignore", ".editorconfig", ".sha256", ".map", ""}
def is_text(p):
    if os.path.splitext(p)[1].lower() in TEXT_EXT: return True
    try: return b"\0" not in open(os.path.join(root, p), "rb").read(4096)
    except OSError: return False

# 1 identity and local paths: names, contents, binaries ------------------------------------------------------------
ALLOW_PATH = {  # file -> reason (known false positives)
    "lethe-engine/src/main/resources/com/sunbeamforce/lethe/engine/settings.tsv": "PostgreSQL's own build-time path of a GitHub runner in a documented default value",
}
generic = [(re.compile(r"/Users/[A-Za-z0-9_.-]+"), "home directory path"), (re.compile(r"/home/[A-Za-z0-9_.-]+"), "home directory path"),
           (re.compile(r"[A-Za-z]:\\Users\\"), "Windows user path"), (re.compile(r"\b(10\.\d{1,3}|192\.168|172\.(1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}\b"), "private IP address")]
emails = {}
for p in files:
    scan_text(p, p, "file name")
    full = os.path.join(root, p)
    if os.path.islink(full): find("hygiene", p, "symbolic link"); continue
    size = os.path.getsize(full)
    if os.path.basename(p) in (".DS_Store",) or p.endswith((".iml",)) or "/target/" in "/" + p: find("hygiene", p, "debris")
    if size > 2_000_000 and not p.endswith(".wasm"): find("hygiene", p, f"large file ({size} bytes)")
    if is_text(p):
        text = open(full, encoding="utf-8", errors="replace").read()
        scan_text(p, text, "content")
        if p not in ALLOW_PATH:
            for g, what in generic:
                if what == "private IP address" and p.startswith(("lethe-bench/corpus/", "docs/compat/raw/")) or what == "private IP address" and "/src/test/" in p or what == "private IP address" and p.endswith(("Scenarios.kt",)): continue   # synthetic inet values in test data
                if g.search(text): find("local-path", p, what)
        for m in re.finditer(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}", text): emails.setdefault(m.group(0), set()).add(p)
    else:
        out = subprocess.run(["strings", "-n", "6", full], capture_output=True, text=True, errors="replace").stdout
        scan_text(p, out, "binary strings")
        for g, what in generic:
            if g.search(out): find("local-path", p, what + " inside a binary")
EMAIL_OK = {"noreply@example.invalid", "opensource@sunbeamforce.com"}
for e, locs in sorted(emails.items()):
    if e not in EMAIL_OK: notes.append(f"e-mail address {e} in {len(locs)} file(s), first {sorted(locs)[0]}: review (third-party licence texts and copyright lines are expected)")

# 2 third-party corpus must be in the manifest ----------------------------------------------------------------------
manifest = open(os.path.join(root, "lethe-bench/corpus/MANIFEST.md"), encoding="utf-8").read() if os.path.exists(os.path.join(root, "lethe-bench/corpus/MANIFEST.md")) else ""
for p in files:
    if p.startswith("lethe-bench/corpus/") and not p.startswith(("lethe-bench/corpus/synthetic/", "lethe-bench/corpus/MANIFEST.md", "lethe-bench/corpus/NOTICE", "lethe-bench/corpus/syntax-negatives.sql")):
        if os.path.basename(p) not in manifest: find("third-party", p, "corpus file not listed in lethe-bench/corpus/MANIFEST.md")

# 3 hygiene: executable files, required files ------------------------------------------------------------------------
for req in ("LICENSE", "NOTICE", "THIRD-PARTY-NOTICES.md", "README.md", "SECURITY.md", "CONTRIBUTING.md", "CODE_OF_CONDUCT.md", "CHANGELOG.md"):
    if req not in files: find("hygiene", req, "required file missing")
for p in files:
    full = os.path.join(root, p)
    if os.access(full, os.X_OK) and not p.endswith((".sh", ".py")) and not p.endswith("gradlew"): find("hygiene", p, "executable file that is not a script")

# 4 markdown links must resolve inside the tree ---------------------------------------------------------------------
fileset = set(files); dirset = {os.path.dirname(f) for f in files} | {""}
for d in list(dirset):
    while d: d = os.path.dirname(d); dirset.add(d)
link = re.compile(r"\]\(([^)\s]+)\)")
for p in files:
    if not p.endswith(".md"): continue
    text = open(os.path.join(root, p), encoding="utf-8", errors="replace").read()
    text = re.sub(r"```.*?```", "", text, flags=re.S)
    if p.startswith("docs/compat/raw/"): continue     # raw tool output: text that looks like a link is not one
    for m in link.finditer(text):
        t = m.group(1).split("#")[0]
        if not t or re.match(r"^[a-z]+:", t) or t.startswith("mailto:"): continue
        target = os.path.normpath(os.path.join(os.path.dirname(p), t)).rstrip("/")
        if target not in fileset and target not in dirset: find("dead-link", p, f"link to {t} does not resolve in this tree")
# prose references to documents that may have been excluded
refs = re.compile(r"`((?:docs|tools|lethe-[a-z0-9-]+)/[A-Za-z0-9_./*<>{}-]+\.(?:md|txt|tsv|sh|py|sql|mscript))`")
for p in files:
    if p.startswith("docs/plans/"): continue          # plans name files they intended to write, some under other names: not a promise to the reader
    if not (p.endswith(".md") or p.endswith(".kt") or p.endswith(".java") or p.endswith(".yml") or p.endswith(".sh") or p.endswith(".py")): continue
    text = open(os.path.join(root, p), encoding="utf-8", errors="replace").read()
    for m in refs.finditer(text):
        t = m.group(1)
        if any(c in t for c in "*<>{}"): continue
        if t not in fileset and not any(f.startswith(t) for f in files): find("dead-reference", p, f"names {t}, which is not in this tree")

# 5 licence claims for named projects: listed for review (checked by hand against each LICENSE) ---------------------------
claims = set()
for p in ("README.md", "THIRD-PARTY-NOTICES.md"):
    if p in fileset:
        for m in re.finditer(r"([A-Z][A-Za-z0-9.\- ]{2,40}?) \((?:MPL|EPL|LGPL|GPL|Apache|MIT|BSD|ISC|PostgreSQL)[^)]*\)", open(os.path.join(root, p), encoding="utf-8").read()): claims.add(m.group(0).strip())
notes.append("licence statements to confirm against each project's LICENSE (done by hand, recorded in the report): " + "; ".join(sorted(claims)[:40]))

# 6 secrets ------------------------------------------------------------------------------------------------------------
key = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{30,}|xox[baprs]-[A-Za-z0-9-]{10,}|AIza[0-9A-Za-z_-]{30,}")
for p in files:
    if is_text(p) and key.search(open(os.path.join(root, p), encoding="utf-8", errors="replace").read()): find("secret", p, "key or token pattern")
if use_gitleaks:
    if shutil.which("docker"):
        r = subprocess.run(["docker", "run", "--rm", "-v", f"{root}:/repo:ro", "zricethezav/gitleaks@sha256:0e99e8821643ea5b235718642b93bb32486af9c8162c8b8731f7cbdc951a7f46", "detect", "--no-git", "--source", "/repo", "--no-banner", "-v", "--redact"], capture_output=True, text=True)
        if r.returncode != 0: find("secret", "(gitleaks)", f"gitleaks reported findings or failed (exit {r.returncode}); output below"); notes.append("gitleaks output:\n" + (r.stdout + r.stderr)[-3000:])
        else: notes.append("gitleaks: no leaks found")
    else: notes.append("gitleaks not run (no docker)")

# report ---------------------------------------------------------------------------------------------------------------
print(f"audited {len(files)} files in {root}")
for c, l, d in findings: print(f"FINDING [{c}] {l}: {d}")
for n in notes: print("NOTE:", n)
if report_file:
    with open(report_file, "w", encoding="utf-8") as f:
        f.write(f"# Audit report\n\nFiles audited: {len(files)}. Findings: {len(findings)}.\n\n")
        for c, l, d in findings: f.write(f"* [{c}] `{l}`: {d}\n")
print(f"{len(findings)} findings")
sys.exit(1 if findings else 0)
