#!/usr/bin/env python3
"""Load imbalance between the chunks of the maintenance traversal, from the chunk log of P-RIncHUSP.

The miner prints the log when the JVM runs with -Dmaint.chunkLog=true (see AlgoPRIncHUSP.CHUNK_LOG); the campaign runner
keeps every cell's console output under <out>/logs. For each OK cell of the logged experiment this reads that output,
drops the first miner of the JVM (the harness's warm-up run, which no table uses), and computes per maintained batch:

  I_chunk  = max_c t_c / mean_c t_c            over the T chunks of the batch (t_c: wall time of chunk c)
  I_thread = max_w b_w / (sum_c t_c / P)        b_w: summed chunk time of pool thread w, P: pool threads
  E        = sum_c t_c / (P * wall of phase 1)  how busy the pool kept its P threads during the traversal
  I_items  = max_c n_c / mean_c n_c             n_c: item occurrences of chunk c (input size, not time)

and reports per dataset the number of batches observed, the median and the maximum of each, with no value filtered.
With --control it also compares the maintenance time (incr_ms of the measured runs, results.csv of each cell) with and
without the log, per dataset: median with the log over median without it.

  python3 tools/summarize_chunks.py --config experiments/campaign_9950x_renumber.json --exp SUITE-CB --control SUITE-CB0
  python3 tools/summarize_chunks.py --self-test

Exit status is non-zero when a selected cell has no readable log, when a log holds no measured batch, or (self-test) when
an injected fault is not caught.
"""
import argparse
import csv
import json
import re
import statistics
import sys
import tempfile
from collections import defaultdict
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HEADER = re.compile(r"^# chunk log of (\S+) \(instance (\d+), (\d+) threads\)$")
FAULT = 0          # self-test only: 1 keeps the warm-up miner; 2 divides the thread mean by the threads seen, not P;
                   # 3 formats the cell id from the raw ledger fields instead of the runner's t<threads>-r<rep>

sys.path.insert(0, str(Path(__file__).resolve().parent))
import campaign    # noqa: E402  the runner names each cell log; one definition of that name, not two


def cell_id(row):
    """The id the campaign runner put in the cell's log name (the ledger keeps threads and rep as bare integers)."""
    if FAULT == 3:
        pol = "+".join(p.split("-")[0] for p in row["policies"].split(","))
        return "%s-%s-%s-%s-%s" % (row["experiment"], row["schedule"], pol, row["threads"], row["rep"])
    return campaign.cell_id(dict(row, threads=int(row["threads"]), rep=int(row["rep"])))


def parse_log(text):
    """{instance: {"threads": P, "batches": {batch: {"T":, "chunks": [(thread, seqs, items, dur)], "wall":}}}}, in order."""
    miners, cur = {}, None
    for line in text.splitlines():
        m = HEADER.match(line.strip())
        if m:
            cur = int(m.group(2))
            miners[cur] = {"label": m.group(1), "threads": int(m.group(3)), "batches": {}}
            continue
        f = line.rstrip("\n").split("\t")
        if f[0] == "CHUNK" and len(f) == 10:
            inst, batch = int(f[1]), int(f[2])
            b = miners.setdefault(inst, {"label": "?", "threads": 0, "batches": {}})["batches"].setdefault(
                batch, {"T": int(f[3]), "chunks": [], "wall": None})
            b["chunks"].append((f[5], int(f[6]), int(f[7]), int(f[9])))
        elif f[0] == "PHASE1" and len(f) == 7:
            inst, batch = int(f[1]), int(f[2])
            miners.setdefault(inst, {"label": "?", "threads": 0, "batches": {}})["batches"].setdefault(
                batch, {"T": int(f[3]), "chunks": [], "wall": None})["wall"] = int(f[6])
    return miners


def batch_metrics(b, P):
    durs = [c[3] for c in b["chunks"]]
    items = [c[2] for c in b["chunks"]]
    if len(durs) != b["T"] or not b["wall"] or sum(durs) <= 0:
        raise ValueError("incomplete batch: %d of %d chunks, wall %s" % (len(durs), b["T"], b["wall"]))
    busy = defaultdict(int)
    for th, _, _, d in b["chunks"]:
        busy[th] += d
    total = sum(durs)
    pool = len(busy) if FAULT == 2 else P
    mean_items = statistics.mean(items)
    return {"I_chunk": max(durs) / statistics.mean(durs),
            "I_thread": max(busy.values()) / (total / pool),
            "E": total / (P * b["wall"]),
            "I_items": max(items) / mean_items if mean_items > 0 else float("nan"),
            "T": b["T"], "threads_seen": len(busy)}


def ledger(cfg_root, cfg):
    path = cfg_root / cfg["out"] / "cells.tsv"
    with open(path, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def log_of(cfg_root, cfg, row):
    started = datetime.strptime(row["started"], "%Y-%m-%dT%H:%M:%S").strftime("%Y%m%d_%H%M%S")
    p = cfg_root / cfg["out"] / "logs" / ("%s_%s_%s.log" % (started, cell_id(row), row["dataset"]))
    return p if p.exists() else None


def incr_ms(cfg_root, row):
    p = cfg_root / row["run_dir"] / "results.csv" if row.get("run_dir") else None
    if not p or not p.exists():
        return []
    with open(p, encoding="utf-8", newline="") as f:
        return [int(r["incr_ms"]) for r in csv.DictReader(f)
                if r["algorithm"] == "P-RIncHUSP" and r["status"] == "OK" and int(r["iteration"]) >= 1]


def summarize(cfg_root, cfg, exp, control):
    rows = [r for r in ledger(cfg_root, cfg) if r["experiment"] == exp and r["status"] == "OK"]
    per_ds, problems, batches_out = defaultdict(lambda: defaultdict(list)), [], []
    for r in rows:
        lp = log_of(cfg_root, cfg, r)
        if lp is None:
            problems.append("no log for cell %s %s" % (r["key"], r["dataset"]))
            continue
        miners = parse_log(lp.read_text(encoding="utf-8", errors="replace"))
        order = sorted(miners)
        measured = order if FAULT == 1 else order[1:]          # the first miner of the JVM is the warm-up run
        n = 0
        for inst in measured:
            P = miners[inst]["threads"]
            for bno, b in sorted(miners[inst]["batches"].items()):
                m = batch_metrics(b, P)
                n += 1
                for k in ("I_chunk", "I_thread", "E", "I_items"):
                    per_ds[r["dataset"]][k].append(m[k])
                batches_out.append([r["dataset"], r["rep"], inst, bno, m["T"], P, m["threads_seen"],
                                    "%.4f" % m["I_chunk"], "%.4f" % m["I_thread"], "%.4f" % m["E"], "%.4f" % m["I_items"]])
        if n == 0:
            problems.append("no measured batch in %s (%d miner(s) in the log)" % (lp.name, len(order)))
        runs = len(incr_ms(cfg_root, r))
        if runs != len(measured):                              # one logged miner per measured run, else the warm-up rule is off
            problems.append("%s: %d logged miner(s) after the warm-up, %d measured run(s) in results.csv"
                            % (lp.name, len(measured), runs))
    overhead = {}
    if control:
        on, off = defaultdict(list), defaultdict(list)
        for r in ledger(cfg_root, cfg):
            if r["status"] == "OK" and r["experiment"] in (exp, control):
                (on if r["experiment"] == exp else off)[r["dataset"]] += incr_ms(cfg_root, r)
        for ds in sorted(set(on) & set(off)):
            if on[ds] and off[ds]:
                overhead[ds] = (statistics.median(on[ds]), statistics.median(off[ds]), len(on[ds]), len(off[ds]))
    return per_ds, overhead, problems, batches_out


def report(per_ds, overhead):
    lines = ["dataset\tbatches\tI_chunk_median\tI_chunk_max\tI_thread_median\tI_thread_max\tE_median\tE_min\tI_items_median\tI_items_max"]
    for ds in sorted(per_ds):
        v = per_ds[ds]
        lines.append("%s\t%d\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f" % (
            ds, len(v["I_chunk"]), statistics.median(v["I_chunk"]), max(v["I_chunk"]),
            statistics.median(v["I_thread"]), max(v["I_thread"]), statistics.median(v["E"]), min(v["E"]),
            statistics.median(v["I_items"]), max(v["I_items"])))
    if overhead:
        lines.append("")
        lines.append("dataset\tincr_ms_median_with_log\tincr_ms_median_without\truns_with\truns_without\tratio")
        for ds, (a, b, na, nb) in sorted(overhead.items()):
            lines.append("%s\t%.1f\t%.1f\t%d\t%d\t%.3f" % (ds, a, b, na, nb, a / b if b else float("nan")))
    return "\n".join(lines)


def self_test():
    global FAULT
    ok = True

    def make(tmp):
        cfg = {"out": "res"}
        (tmp / "res" / "logs").mkdir(parents=True)
        rows = []
        for exp, logged in (("CB", True), ("CB0", False)):
            row = {"key": exp + "|D|S1|suite|t4|r0", "experiment": exp, "dataset": "D", "schedule": "S1", "policies": "suite",
                   "threads": "4", "rep": "0", "status": "OK", "run_dir": "res/run_" + exp, "started": "2026-12-06T10:00:00"}
            rows.append(row)
            text = "# java ...\n"
            if logged:
                # warm-up miner 1: one batch, very uneven; measured miner 2: two batches with known values
                text += "# chunk log of P-RIncHUSP (instance 1, 4 threads)\n"
                for c, d in enumerate([100, 1, 1, 1]):
                    text += "CHUNK\t1\t1\t4\t%d\tw%d\t5\t10\t0\t%d\n" % (c, c, d)
                text += "PHASE1\t1\t1\t4\t20\t40\t100\n"
                text += "# chunk log of P-RIncHUSP (instance 2, 4 threads)\n"
                for c, (th, d, it) in enumerate([("a", 10, 10), ("b", 10, 10), ("c", 10, 10), ("d", 30, 30)]):
                    text += "CHUNK\t2\t1\t4\t%d\t%s\t5\t%d\t0\t%d\n" % (c, th, it, d)
                text += "PHASE1\t2\t1\t4\t20\t60\t30\n"
                for c, (th, d) in enumerate([("a", 20), ("a", 20), ("b", 20), ("b", 20)]):
                    text += "CHUNK\t2\t2\t4\t%d\t%s\t5\t10\t0\t%d\n" % (c, th, d)
                text += "PHASE1\t2\t2\t4\t20\t40\t40\n"
            # the name the runner writes (as on the measurement machine: <start>_SUITE-CB-S1-suite-t16-r0_SIGN.log), spelled
            # out here rather than built with cell_id(), so a mismatch between the two shows up as a missing log
            (tmp / "res" / "logs" / ("20261206_100000_%s-S1-suite-t4-r0_D.log" % exp)).write_text(text, encoding="utf-8")
            rd = tmp / row["run_dir"]
            rd.mkdir(parents=True)
            vals = [110] if logged else [100, 100, 100]        # one measured miner in the logged cell
            (rd / "results.csv").write_text("algorithm,iteration,incr_ms,status\n" + "".join(
                "P-RIncHUSP,%d,%d,OK\n" % (i + 1, v) for i, v in enumerate(vals)) + "P-RIncHUSP,0,999,OK\n", encoding="utf-8")
        with open(tmp / "res" / "cells.tsv", "w", encoding="utf-8", newline="") as f:
            w = csv.DictWriter(f, fieldnames=list(rows[0].keys()), delimiter="\t")
            w.writeheader()
            w.writerows(rows)
        return cfg

    def run(fault):
        global FAULT
        FAULT = fault
        with tempfile.TemporaryDirectory() as t:
            tmp = Path(t)
            cfg = make(tmp)
            return summarize(tmp, cfg, "CB", "CB0")

    per_ds, over, probs, _ = run(0)
    v = per_ds["D"]
    # batch 1: chunks 10,10,10,30 -> I_chunk 30/15 = 2; threads a,b,c,d busy 10,10,10,30 -> 30/(60/4) = 2; E 60/(4*30) = 0.5
    # batch 2: chunks 20 x 4 -> I_chunk 1; threads a,b busy 40,40 -> 40/(80/4) = 2; E 80/(4*40) = 0.5
    expect = {"I_chunk": [2.0, 1.0], "I_thread": [2.0, 2.0], "E": [0.5, 0.5], "I_items": [2.0, 1.0]}
    for k, e in expect.items():
        good = len(v[k]) == 2 and all(abs(a - b) < 1e-9 for a, b in zip(v[k], e))
        print("%s %s = %s (expected %s)" % ("ok  " if good else "FAIL", k, v[k], e))
        ok &= good
    good = over.get("D") == (110, 100, 1, 3) and not probs
    print("%s overhead = %s, problems = %s" % ("ok  " if good else "FAIL", over.get("D"), probs))
    ok &= good
    per1, _, _, _ = run(1)
    caught = len(per1["D"]["I_chunk"]) != 2
    print("%s fault 1 (warm-up kept) caught: %s" % ("ok  " if caught else "FAIL", per1["D"]["I_chunk"]))
    ok &= caught
    per2, _, _, _ = run(2)
    caught = per2["D"]["I_thread"] != v["I_thread"]
    print("%s fault 2 (thread mean over threads seen) caught: %s" % ("ok  " if caught else "FAIL", per2["D"]["I_thread"]))
    ok &= caught
    _, _, probs3, _ = run(3)
    caught = any(p.startswith("no log for cell") for p in probs3)
    print("%s fault 3 (cell id from the raw ledger fields) caught: %s" % ("ok  " if caught else "FAIL", probs3))
    ok &= caught
    FAULT = 0
    print("self-test %s" % ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--config")
    ap.add_argument("--root", default=str(ROOT), help="repository root that holds the campaign output")
    ap.add_argument("--exp")
    ap.add_argument("--control")
    ap.add_argument("--batches-out", help="write one row per measured batch to this TSV")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args(argv)
    if a.self_test:
        return self_test()
    root = Path(a.root)
    cfg = json.loads((root / a.config).read_text(encoding="utf-8")) if not Path(a.config).is_absolute() \
        else json.loads(Path(a.config).read_text(encoding="utf-8"))
    per_ds, over, problems, rows = summarize(root, cfg, a.exp, a.control)
    print(report(per_ds, over))
    if a.batches_out:
        with open(a.batches_out, "w", encoding="utf-8", newline="\n") as f:
            f.write("dataset\trep\tinstance\tbatch\tT\tP\tthreads_seen\tI_chunk\tI_thread\tE\tI_items\n")
            for r in rows:
                f.write("\t".join(str(x) for x in r) + "\n")
    for p in problems:
        print("PROBLEM: " + p, file=sys.stderr)
    return 1 if problems or not per_ds else 0


if __name__ == "__main__":
    sys.exit(main())
