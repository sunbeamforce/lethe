#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""Checks a model of the output rows of `NOT EXISTS (... inn.ref = o.k)` against a real server on random data (plan M7c, stage H1).

The model reads the statistics the server holds for both key columns (pg_stats) and predicts the printed row estimate; the random
design makes the held-out set. Usage: tools/explain-fit/anti_rows.py [--image postgres:16] [--points 60] [--seed 7]"""
import argparse, random, struct, sys, pathlib
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import measure as m


def f4(x):
    """A value as the server keeps it in a 4-byte float."""
    return struct.unpack("f", struct.pack("f", float(x)))[0]


def parse_list(text):
    return [] if not text else text.strip("{}").split(",")


def stats(table, column):
    row = m.psql(f"select null_frac, n_distinct, coalesce(most_common_vals::text, ''), coalesce(most_common_freqs::text, '') from pg_stats where tablename = '{table}' and attname = '{column}'").strip()
    nf, nd, vals, freqs = row.split("|")
    return f4(nf), f4(nd), parse_list(vals), [f4(x) for x in parse_list(freqs)]


def predict(o_rows, o_stats, i_stats):
    nf_o, nd_o, mv_o, mf_o = o_stats
    nf_i, nd_i, mv_i, mf_i = i_stats
    nd_o = -nd_o * o_rows if nd_o < 0 else nd_o
    nd_i = -nd_i * i_stats_rows[0] if nd_i < 0 else nd_i
    matched = 0.0
    nm = 0
    if mv_i:
        inner = set(mv_i)
        for v, f in zip(mv_o, mf_o):
            if v in inner:
                matched += f
                nm += 1
    elif mv_o:
        share = min(1.0, nd_i / len(mv_o))
        matched = sum(mf_o) * share
        nm = min(len(mv_o), int(nd_i))
    rest = 1.0 - nf_o - matched
    if nd_o - nm > 0:
        matched += rest * max(0.0, min(1.0, (nd_i - nm) / (nd_o - nm)))
    elif nd_i >= nm:
        matched += rest
    unmatched = o_rows * (1.0 - matched)
    return max(1, round(unmatched)), o_rows * matched


i_stats_rows = [0]
NEAR = 0.08          # a total this close (in hundredths of a cent) to a printing boundary is too close to call
order_score = {}
near_skipped = {}
by_regime = {}
order_total = [0]


def round_half_even(x):
    return float(round(x))          # Python rounds halves to even, as the server's rint does


def candidates(startup, outer_pages, o_rows, scan, matched_rows, unmatched_rows, out_rows):
    """The total in several orders of adding the same terms (double arithmetic), keyed by name."""
    outer_scan = outer_pages + 0.01 * o_rows
    hashing = 0.0025 * o_rows
    qual = 0.0025 * (scan * matched_rows + 0.05 * unmatched_rows)
    out = 0.01 * out_rows
    return {
        "A startup+(scan+hash+qual+out)": startup + (outer_scan + hashing + qual + out),
        "B ((startup+scan)+hash+qual)+out": ((startup + outer_scan) + hashing + qual) + out,
        "C startup+scan+hash+out+qual": startup + outer_scan + hashing + out + qual,
        "D startup+(scan+(hash+qual)+out)": startup + (outer_scan + (hashing + qual) + out),
        "E scan-parts: pages+cpu then hash,qual,out": startup + ((outer_pages + 0.01 * o_rows) + hashing) + qual + out,
        "F qual first": startup + outer_scan + (qual + hashing) + out,
    }


def inner_selectivity(o_rows, i_rows, so, si):
    """The selectivity of the plain equality between the two key columns, from both most-common-value lists and the distinct counts."""
    nf1, nd1, mv1, mf1 = so
    nf2, nd2, mv2, mf2 = si
    nd1 = -nd1 * o_rows if nd1 < 0 else nd1
    nd2 = -nd2 * i_rows if nd2 < 0 else nd2
    inner = dict(zip(mv2, mf2))
    matchprod = matchfreq1 = matchfreq2 = 0.0
    nmatches = 0
    for v, f in zip(mv1, mf1):
        if v in inner:
            matchprod += f * inner[v]
            matchfreq1 += f
            matchfreq2 += inner[v]
            nmatches += 1
    sumcommon1, sumcommon2 = sum(mf1), sum(mf2)
    unmatch1, unmatch2 = sumcommon1 - matchfreq1, sumcommon2 - matchfreq2
    other1, other2 = 1.0 - nf1 - sumcommon1, 1.0 - nf2 - sumcommon2
    total1 = matchprod + (unmatch1 * other2 / (nd2 - len(mv2)) if nd2 - len(mv2) > 0.5 else 0.0)
    total2 = matchprod + (unmatch2 * other1 / (nd1 - len(mv1)) if nd1 - len(mv1) > 0.5 else 0.0)
    selectivity = total1 + total2 - matchprod
    other_nd = max(nd1 - len(mv1), nd2 - len(mv2))
    # the values outside both lists
    if nd1 - len(mv1) > 0.5 and nd2 - len(mv2) > 0.5:
        selectivity += other1 * other2 / max(nd1 - nmatches - (len(mv1) - nmatches), nd2 - nmatches - (len(mv2) - nmatches))
    return selectivity


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--image", default="postgres:16"); ap.add_argument("--points", type=int, default=60); ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    rnd = random.Random(args.seed)
    m.start(args.image)
    bad = 0
    tested = 0
    skipped = 0
    row_bad = 0
    try:
        for n in range(args.points):
            i_rows = rnd.choice([300, 600, 900, 1500, 2500])
            i_nd = rnd.choice([5, 20, 50, 90, 100, 130, 250, 400])
            i_nd = min(i_nd, i_rows)
            o_rows = rnd.choice([150, 300, 700, 1200, 2000, 4000])
            commons = rnd.choice([0, 20, 60, 100, 150])
            reps = rnd.choice([2, 3, 5])
            commons = min(commons, o_rows // reps)
            singles = o_rows - commons * reps
            shift = rnd.choice([0, 0, 10, 40, 80, 200])
            null_frac = rnd.choice([0.0, 0.0, 0.1, 0.3])
            key = f"case when random() < {null_frac} then null else k end" if null_frac else "k"
            m.psql("drop table if exists inn; drop table if exists o;"
                   f"create table inn (id int, ref int); insert into inn select g, g % {i_nd} from generate_series(1, {i_rows}) g; analyze inn;"
                   "create table o (id int, k int);"
                   f"insert into o select g, {shift} + (g - 1) % greatest({commons}, 1) from generate_series(1, {commons * reps}) g;"
                   f"insert into o select {commons * reps} + g, {shift} + {commons} + g - 1 from generate_series(1, {singles}) g;"
                   + (f"update o set k = null where random() < {null_frac};" if null_frac else "") + "analyze o;")
            node, _ = m.plan(m.ANTI)
            if node is None or node[0] != "Hash Anti Join":
                continue
            i_stats_rows[0] = i_rows
            got, unrounded = predict(o_rows, stats("o", "k"), stats("inn", "ref"))
            pages = {x.split("|")[0]: int(x.split("|")[1]) for x in m.psql("select relname, relpages from pg_class where relname in ('o','inn')").split()}
            startup = pages["inn"] + 0.01 * i_rows + 0.0125 * i_rows
            i_st = stats("inn", "ref")
            nd_i = -i_st[1] * i_rows if i_st[1] < 0 else i_st[1]
            o_st = stats("o", "k")
            joint = o_rows * i_rows * inner_selectivity(o_rows, i_rows, o_st, i_st)
            match_count = (joint / unrounded) if unrounded > 0 else i_rows / max(nd_i, 1.0)          # inner rows per matched outer row
            bucket_fraction = max(i_st[3]) if i_st[3] else 1.0 / max(nd_i, 1.0)          # the most common inner key fills the biggest bucket
            ratio_join = i_rows * bucket_fraction * 2.0 / (match_count + 1.0)
            ratio_avg = i_rows * bucket_fraction * 2.0 / (i_rows / max(nd_i, 1.0) + 1.0)
            ratio = ratio_join
            # the two estimates of the matches per row must agree on the rounding, and neither may sit on a tie
            tie = (abs((ratio_join % 1.0) - 0.5) < 1e-3 or abs((ratio_avg % 1.0) - 0.5) < 1e-3
                   or round_half_even(ratio_join) != round_half_even(ratio_avg)
                   or abs(((o_rows * (1 - 0)) and (unrounded % 1.0)) - 0.5) < 1e-3)
            scan = max(1.0, round_half_even(ratio)) * 0.5
            matched_rows = round_half_even(unrounded)          # what the server charges the qualifier for: whole rows
            unmatched_rows = o_rows - matched_rows
            total = startup + pages["o"] + 0.01 * o_rows + 0.0025 * o_rows + 0.0025 * (scan * matched_rows + 0.05 * unmatched_rows) + 0.01 * round_half_even(o_rows - unrounded)
            costs_ok = abs(round(startup, 2) - node[1]) < 0.0051 and abs(round(total, 2) - node[2]) < 0.0051
            if tie:
                skipped += 1
                continue
            cands = candidates(startup, pages["o"], o_rows, scan, matched_rows, unmatched_rows, round_half_even(o_rows - unrounded))
            frac = (cands["A startup+(scan+hash+qual+out)"] * 100) % 1.0
            near_tie = abs(frac - 0.5) < NEAR
            if abs(frac - 0.5) < 1e-6 or abs(frac - 0.5) > 0.5 - 1e-6 or abs(frac - 0.5) < 1e-3:
                for name, value in cands.items():
                    order_score[name] = order_score.get(name, 0) + (1 if "%.2f" % value == "%.2f" % node[2] else 0)
                order_total[0] += 1
            ok = got == node[3] and costs_ok
            regime = "unique" if i_nd >= i_rows else ("nulls" if null_frac else "plain")
            if abs(((cands["A startup+(scan+hash+qual+out)"] * 100) % 1.0) - 0.5) < NEAR:
                near_skipped[regime] = near_skipped.get(regime, 0) + 1
                continue
            tested += 1
            by_regime[regime] = by_regime.get(regime, [0, 0])
            by_regime[regime][0] += 1
            by_regime[regime][1] += 0 if ok else 1
            row_bad += 0 if got == node[3] else 1
            bad += 0 if ok else 1
            print("%s I=%4d nd=%3d  O=%4d commons=%3dx%d singles=%4d shift=%3d nulls=%.1f  rows server=%5d model=%5d  total server=%9.2f model=%9.2f" % ("ok " if ok else "BAD", i_rows, i_nd, o_rows, commons, reps, singles, shift, null_frac, node[3], got, node[2], total))
    finally:
        m.stop()
    print("by regime [tested, wrong]:", by_regime, "too close to a printing boundary:", near_skipped)
    print("close calls refused:", skipped, "tested:", tested, "row mismatches:", row_bad, "row or cost mismatches:", bad)


if __name__ == "__main__":
    main()
