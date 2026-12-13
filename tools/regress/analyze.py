#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Compares the output of tools/regress/run.py: per script the output text and, separately, the error codes by line (message text is never compared).

Every error site is classified: both servers raise the same code (agree); the oracle raises one and Lethe a different one (wrong code); the oracle raises one and
Lethe none (false accept, the worst direction for a test database); Lethe raises one and the oracle none (a named refusal 0A000, a missing function or type, a
cascade of an earlier failure, or other). The relevance filter (relevance.json) is applied; headline numbers are the filtered ones, raw numbers are shown beside them.

Usage: tools/regress/analyze.py [bench/pg-regress/<tag>/out/<run>]   (default: the newest run)"""
import collections, difflib, json, pathlib, re, sys

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
tag_dirs = sorted((ROOT / "bench" / "pg-regress").glob("*/out/*"))
run = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else (tag_dirs[-1] if tag_dirs else sys.exit("no run found; run tools/regress/run.py"))
suite = run.parents[1]
meta = json.loads((run / "run.json").read_text())
rel = json.loads((HERE / "relevance.json").read_text())
excl_patterns = [(re.compile(p["pattern"], re.I | re.S), p["reason"]) for p in rel["statement_patterns"]]
cascade_codes = set(rel["cascade_codes"])
order = [n for n in (suite / "order.txt").read_text().split() if n in meta["files"]]

def split_statements(text):
    """[(start_line, end_line, sql)] with psql's own rules close enough for mapping errors to statements (quotes, dollar quoting, comments, meta-commands)."""
    out, cur, start = [], [], None
    lines = text.split("\n"); i = 0; depth = 0; dollar = None; sq = dq = False
    while i < len(lines):
        line = lines[i]
        if not cur and depth == 0 and dollar is None and not sq and not dq and line.startswith("\\"): i += 1; continue
        k = 0; buf = []
        while k < len(line):
            c = line[k]
            if depth:
                if line.startswith("*/", k): depth -= 1; k += 2; continue
                if line.startswith("/*", k): depth += 1; k += 2; continue
                k += 1; continue
            if dollar:
                if line.startswith(dollar, k): buf.append(dollar); k += len(dollar); dollar = None; continue
                buf.append(c); k += 1; continue
            if sq:
                buf.append(c); k += 1
                if c == "'":
                    if k < len(line) and line[k] == "'": buf.append("'"); k += 1
                    else: sq = False
                continue
            if dq:
                buf.append(c); k += 1
                if c == '"': dq = False
                continue
            if line.startswith("--", k): break
            if line.startswith("/*", k): depth += 1; k += 2; continue
            if c == "'": sq = True; buf.append(c); k += 1; continue
            if c == '"': dq = True; buf.append(c); k += 1; continue
            if c == "$":
                m = re.match(r"\$([A-Za-z_][A-Za-z0-9_]*)?\$", line[k:])
                if m: dollar = m.group(); buf.append(dollar); k += len(dollar); continue
            if c == ";":
                if start is None: start = i + 1
                sql = " ".join(cur + ["".join(buf)]).strip()
                if sql: out.append((start, i + 1, sql))
                cur, buf, start = [], [], None; k += 1; break
            buf.append(c); k += 1
        else:
            piece = "".join(buf)
            if piece.strip():
                if start is None: start = i + 1
                cur.append(piece)
        i += 1
    return out

def statement_at(stmts, line):
    for s, e, sql in stmts:
        if e == line: return sql
    for s, e, sql in stmts:
        if s <= line <= e: return sql
    return ""

ERR = re.compile(r"psql:[^:]+:(\d+): ERROR:\s+(\w{5})")
def load(side, n):
    raw = (run / side / f"{n}.out").read_bytes().decode("latin-1")
    stdout, _, stderr = raw.partition("\n--STDERR--\n")
    return stdout, {int(m.group(1)): m.group(2) for m in ERR.finditer(stderr)}

CREATE = re.compile(r"^\s*(?:create|alter)\s+(?:or\s+replace\s+)?(?:temp(?:orary)?\s+|unlogged\s+|global\s+|materialized\s+|recursive\s+|trusted\s+)*"
                    r"(table|type|function|procedure|view|domain|sequence|index|schema|role|user|operator|aggregate|extension|trigger|collation|cast|language|foreign\s+table|statistics|rule)\s+"
                    r"(?:if\s+not\s+exists\s+)?([\w.\"]+)", re.I)
FUNCTION_KINDS = {"function", "procedure", "aggregate", "operator"}
def object_name(sql):
    """(kind, name) of the object a CREATE or ALTER statement is meant to make or change; names shorter than 4 characters are ignored (they match everything)."""
    m = CREATE.match(sql)
    if not m: return None
    name = m.group(2).split(".")[-1].strip('"').lower()
    return ("function" if m.group(1).lower() in FUNCTION_KINDS else "object", name) if len(name) >= 4 else None
def names_in(sql, names):
    low = sql.lower()
    return any(re.search(r"(?<![\w])" + re.escape(p) + r"(?![\w])", low) for p in names)
CATALOG = re.compile(r"\b(pg_[a-z_]+|information_schema\.[a-z_]+)\b", re.I)

sites = []; raw = collections.Counter(); filt = collections.Counter(); per_file = {}; poisoned = {"function": set(), "object": set()}; lethe_codes = collections.Counter(); false_codes = collections.Counter()
excluded_files = {}
for n in order:
    f = meta["files"][n]
    if n in rel["files"]: excluded_files[n] = rel["files"][n]
    elif f.get("oracle", {}).get("rc") not in (0, None): excluded_files[n] = f"the oracle's own psql run did not finish cleanly (exit code {f['oracle']['rc']})"
    so, eo = load("oracle", n); sl, el = load("lethe", n)
    text = (suite / "sqlx" / f"{n}.sql").read_bytes().decode("latin-1")
    stmts = split_statements(text)
    sm = difflib.SequenceMatcher(None, [l.rstrip() for l in so.split("\n")], [l.rstrip() for l in sl.split("\n")], autojunk=False)
    hunks = sum(1 for t in sm.get_opcodes() if t[0] != "equal")
    cnt = collections.Counter()
    for line in sorted(set(eo) | set(el)):
        oc, lc = eo.get(line), el.get(line)
        sql = statement_at(stmts, line)
        reason = next((r for p, r in excl_patterns if p.search(sql)), None)
        if oc and lc: cat = "agree" if oc == lc else "wrong_code"
        elif oc and not lc: cat = "false_accept"
        else:
            name = object_name(sql)
            if lc == "0A000": cat = "refused"
            elif lc == "XX000": cat = "internal_error"
            elif lc == "25P02": cat = "cascade"                                   # the transaction was already aborted by an earlier error
            elif lc in cascade_codes and names_in(sql, poisoned["function"] if lc == "42883" else poisoned["object"]): cat = "cascade"
            elif lc in ("42P01", "42703", "42883") and CATALOG.search(sql): cat = "missing_catalog"     # a pg_catalog or information_schema relation or function Lethe does not have
            elif lc == "42883": cat = "missing_function"
            elif lc == "42704": cat = "missing_type"
            else: cat = "other_lethe_only"
            if name: poisoned[name[0]].add(name[1])     # the object this statement was meant to make or change is now missing or different on Lethe
            lethe_codes[lc] += 1
        if cat == "false_accept": false_codes[oc] += 1
        cnt[cat] += 1; raw[cat] += 1
        sites.append({"script": n, "line": line, "oracle": oc, "lethe": lc, "category": cat, "excluded": bool(n in excluded_files or reason), "statement": sql[:240]})
        if n not in excluded_files and reason is None: filt[cat] += 1
    per_file[n] = {"hunks": hunks, "errors": dict(cnt), "identical": hunks == 0 and not any(v for k, v in cnt.items() if k != "agree"),
                   "excluded": excluded_files.get(n), "oracle_rc": f.get("oracle", {}).get("rc"), "lethe_rc": f.get("lethe", {}).get("rc")}
total_files = len(order); evaluated = [n for n in order if n not in excluded_files]
conn_lost = [n for n in order if meta["files"][n].get("lethe", {}).get("rc") not in (0, None) and n not in excluded_files]
def block(c):
    oracle_sites = c["agree"] + c["wrong_code"] + c["false_accept"]
    return {"oracle_error_sites": oracle_sites, "same_code": c["agree"], "wrong_code": c["wrong_code"], "false_accept": c["false_accept"], "lethe_only": {k: c[k] for k in ("refused", "internal_error", "missing_catalog", "missing_function", "missing_type", "cascade", "other_lethe_only")},
            "agreement_percent": round(100 * c["agree"] / oracle_sites, 1) if oracle_sites else None}
summary = {"run": meta["run"], "tag": meta["tag"], "versions": meta["versions"], "lethe_commit": meta["lethe_commit"], "scripts": total_files, "scripts_excluded": len(excluded_files),
           "scripts_evaluated": len(evaluated), "scripts_identical_evaluated": sum(1 for n in evaluated if per_file[n]["identical"]),
           "scripts_with_zero_output_hunks_evaluated": sum(1 for n in evaluated if per_file[n]["hunks"] == 0), "scripts_where_lethe_lost_the_connection": conn_lost,
           "filtered": block(filt), "raw": block(raw), "false_accept_codes": false_codes.most_common(12), "lethe_only_codes": lethe_codes.most_common(12)}
(run / "sites.jsonl").write_text("\n".join(json.dumps(x) for x in sites) + "\n")
(run / "report.json").write_text(json.dumps({"summary": summary, "excluded_files": excluded_files, "files": per_file}, indent=1))
f_, r_ = summary["filtered"], summary["raw"]
md = [f"# Regression baseline: {meta['tag']}, run {meta['run']}", "",
      f"Oracle: {meta['versions']['oracle']}  ", f"Lethe: {meta['versions']['lethe']} (commit {meta['lethe_commit']})", "",
      f"Scripts: {total_files}, excluded by the relevance filter: {len(excluded_files)}, evaluated: {len(evaluated)}; identical in output and error codes: {summary['scripts_identical_evaluated']}; with no output differences: {summary['scripts_with_zero_output_hunks_evaluated']}.  ",
      f"Scripts where Lethe lost the connection (a crash gap, plan R32): {', '.join(conn_lost) or 'none'}.", "",
      "| | Filtered (headline) | Raw |", "|---|---|---|",
      f"| PostgreSQL error sites | {f_['oracle_error_sites']} | {r_['oracle_error_sites']} |",
      f"| Lethe raises the same code at the same place | {f_['same_code']} ({f_['agreement_percent']}%) | {r_['same_code']} ({r_['agreement_percent']}%) |",
      f"| Lethe raises a different code | {f_['wrong_code']} | {r_['wrong_code']} |",
      f"| **False accepts** (PostgreSQL errors, Lethe does not) | {f_['false_accept']} | {r_['false_accept']} |",
      *[f"| Lethe-only errors: {k.replace('_', ' ')} | {v} | {r_['lethe_only'][k]} |" for k, v in f_["lethe_only"].items()], "",
      f"False accepts by PostgreSQL code: {summary['false_accept_codes']}  ", f"Lethe-only errors by code: {summary['lethe_only_codes']}", "",
      "## Excluded scripts", "", *[f"* `{n}`: {why}" for n, why in excluded_files.items()], "",
      "## Scripts with the most differing output hunks (evaluated)", "", *[f"* `{n}`: {per_file[n]['hunks']}" for n in sorted(evaluated, key=lambda x: -per_file[x]["hunks"])[:15]]]
(run / "report.md").write_text("\n".join(md) + "\n")
print("\n".join(md[:16])); print("report:", run / "report.md")
