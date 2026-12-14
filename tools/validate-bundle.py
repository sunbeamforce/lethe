#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Local check of a staged Maven Central bundle (what `mvn -Prelease -Drevision=X deploy -DaltDeploymentRepository=dryrun::file:target/staging-repo` writes).
Checks the rules the Central Portal enforces that can be checked offline: coordinates and non-SNAPSHOT version, POM metadata (name, description, url, licence,
developers, scm), main + sources + javadoc jars for every jar module, md5/sha1 files that match, no dependency on a module that is not published, and with
--signed an .asc file for every file. Nothing is uploaded. Usage: tools/validate-bundle.py [staging-dir] [--signed]"""
import sys, os, hashlib, glob
import xml.etree.ElementTree as ET
args = [a for a in sys.argv[1:] if not a.startswith("--")]; signed = "--signed" in sys.argv
root = args[0] if args else "target/staging-repo"
NS = "{http://maven.apache.org/POM/4.0.0}"
PUBLISHED = {"lethe-parent", "lethe-bom", "lethe-sql", "lethe-parser-native", "lethe-engine", "lethe-server", "lethe-profile-pg16", "lethe-profile-pg17", "lethe-profile-pg18", "lethe-profile-pg19", "lethe-junit", "lethe-spring-test", "lethe-spring-boot-starter", "lethe-spring-boot4-starter"}
problems = []
def bad(m): problems.append(m)
def text(r, tag): return (r.findtext(NS + tag) or "").strip()
def meta(art, ver, pomfile):
    r = ET.parse(pomfile).getroot()
    parent = r.find(NS + "parent")
    inherited = {}
    if parent is not None:
        pp = os.path.join(root, "com/sunbeamforce", parent.findtext(NS + "artifactId"), parent.findtext(NS + "version"), f"{parent.findtext(NS + 'artifactId')}-{parent.findtext(NS + 'version')}.pom")
        if os.path.exists(pp): inherited = ET.parse(pp).getroot()
        else: bad(f"{art}: parent POM {pp} is not in the bundle")
    def eff(tag):
        v = r.find(NS + tag)
        if v is not None and (len(v) or (v.text or "").strip()): return v
        return inherited.find(NS + tag) if inherited != {} else None
    for tag in ("name", "description", "url"):
        if not text(r, tag) and not (inherited != {} and tag == "url" and text(inherited, "url")): bad(f"{art}: POM has no <{tag}>")
    for tag in ("licenses", "developers", "scm"):
        if eff(tag) is None: bad(f"{art}: POM has no <{tag}> (own or inherited)")
    if "SNAPSHOT" in ver: bad(f"{art}: version {ver} is a SNAPSHOT")
    for d in r.iter(NS + "dependency"):
        g, a = text(d, "groupId"), text(d, "artifactId")
        if g == "com.sunbeamforce" and a not in PUBLISHED: bad(f"{art}: depends on {a}, which is not published")
        if text(d, "scope") not in ("test",) and "${" in text(d, "version") and False: pass
count = 0
for pom in glob.glob(os.path.join(root, "com/sunbeamforce/*/*/*.pom")):
    d = os.path.dirname(pom); ver = os.path.basename(d); art = os.path.basename(os.path.dirname(d)); count += 1
    meta(art, ver, pom)
    packaging = ET.parse(pom).getroot().findtext(NS + "packaging") or "jar"
    need = [f"{art}-{ver}.pom"] + ([f"{art}-{ver}.jar", f"{art}-{ver}-sources.jar", f"{art}-{ver}-javadoc.jar"] if packaging == "jar" else [])
    for f in need:
        p = os.path.join(d, f)
        if not os.path.exists(p): bad(f"{art}: missing {f}"); continue
        data = open(p, "rb").read()
        for algo in ("md5", "sha1"):
            cp = p + "." + algo
            if not os.path.exists(cp): bad(f"{art}: missing {f}.{algo}")
            elif open(cp).read().split()[0].strip() != hashlib.new(algo, data).hexdigest(): bad(f"{art}: {f}.{algo} does not match")
        if signed and not os.path.exists(p + ".asc"): bad(f"{art}: missing {f}.asc")
    if packaging == "jar" and os.path.exists(os.path.join(d, f"{art}-{ver}.jar")):
        import zipfile
        names = zipfile.ZipFile(os.path.join(d, f"{art}-{ver}.jar")).namelist()
        for need in ("META-INF/LICENSE", "META-INF/NOTICE", "META-INF/THIRD-PARTY-NOTICES.md"):
            if need not in names: bad(f"{art}: jar has no {need}")
        if art == "lethe-sql":
            if any(n.startswith("com/dylibso/") for n in names): bad("lethe-sql: jar still contains un-relocated com/dylibso classes")
            if not any(n.startswith("com/sunbeamforce/lethe/sql/internal/chicory/") for n in names): bad("lethe-sql: jar does not contain the relocated Chicory classes")
            if "com.dylibso" in open(pom, encoding="utf-8").read().split("<build>")[0]: bad("lethe-sql: POM names a com.dylibso dependency")
    if signed:    # Central wants a signature for every file of a deployment (including attached ones such as the SBOM), not only the four main ones
        for fn in sorted(os.listdir(d)):
            if fn.endswith((".md5", ".sha1", ".sha256", ".sha512", ".asc")) or fn.startswith("maven-metadata"): continue
            if not os.path.exists(os.path.join(d, fn + ".asc")): bad(f"{art}: missing {fn}.asc")
    if art not in PUBLISHED: bad(f"{art}: unexpected artifact in the bundle")
if not count: bad(f"no POMs under {root}")
missing = PUBLISHED - {os.path.basename(os.path.dirname(os.path.dirname(p))) for p in glob.glob(os.path.join(root, "com/sunbeamforce/*/*/*.pom"))}
for m in sorted(missing): bad(f"{m}: not in the bundle")
print(f"checked {count} artifacts in {root}" + (" (signatures required)" if signed else " (unsigned dry run)"))
for p in problems: print("  PROBLEM:", p)
sys.exit(1 if problems else 0)
