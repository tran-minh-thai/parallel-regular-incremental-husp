#!/usr/bin/env python3
"""The repository's test suite: tool self-tests, then randomised exactness against brute force, then every
deliberate defect, each with the outcome it must produce.

    python3 tools/run_tests.py [--trials 150] [--compile] [--only NAME] [--part 1/4]

--part i/n runs every n-th test starting at the i-th, so n processes started together cover the whole suite once.

The exactness runs use two references on random tiny databases with multi-item events. test.QueryScheduleStress
compares each query of each policy with the sequential static miner (algorithms.AlgoRHUSP), a separate implementation
that shares no code with the proposal but is itself a miner (projection, per-position utility, PEU pruning).
test.EmbeddingEnumerationCheck compares each query with a brute-force embedding enumerator that shares no code with
any miner: it lists every embedding of every sequence and computes utilities and periods from the definitions.
A clean run must report zero failing queries over a non-zero number of compared ones; a run with an injected defect
must report at least one failing query (a defect that goes unnoticed means the check is blind). Seeds are fixed (1..trials), so the
counts are reproducible. Exit status is non-zero when any outcome differs from the expected one.
Standard library only; runs on Windows and macOS.
"""
import argparse
import os
import re
import subprocess
import sys
import tempfile
import csv
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BUD3 = "bud3-c0,bud3-c0.001,bud3-c1,bud3-c1000000000"

# (name, JVM properties, expected): "zero" = no failing query; "some" = at least one failing query;
# "zero+aborts" = no failing query over a run that aborted at least one discovery in mining;
# "zero+skips" = no failing query over a run where the bound selector skipped at least one attempt;
# "zero+gate" / "zero+gate+noskips" = as "zero" (with or without skips) over a bud3rbw run whose window gate closed at least
# once, whose cross-check compared both gated and open queries with 0 disagreeing, and that met at least one anchor reset
# with the bookkeeping paused (the path fault 17 breaks); "throws" = the run stops with bud3rbw's IllegalStateException.
STRESS = [
    ("clean: all policies", [], "zero"),
    ("clean: dense co-occurrence build", ["-Deucs.build=dense", "-Dpolicies=keep-sfx," + BUD3], "zero"),
    ("clean: partitioned build", ["-Deucs.build=partitioned", "-Dpolicies=keep-sfx," + BUD3], "zero"),
    ("clean: sketch-filtered build", ["-Deucs.build=sketch", "-Dpolicies=keep-sfx," + BUD3], "zero"),
    ("clean: sketch with 16 counters per row", ["-Deucs.build=sketch", "-Deucs.sketchLog=4", "-Dpolicies=keep-sfx," + BUD3], "zero"),
    ("clean: original hash build", ["-Deucs.build=hash", "-Dpolicies=keep-sfx," + BUD3], "zero"),
    ("defect 1: discovery threshold one unit too high", ["-Dfault=1", "-Dpolicies=keep-sfx"], "some"),
    ("defect 2: anchor reset drops the raw increment", ["-Dfault=2", "-Dpolicies=reset-sfx"], "some"),
    ("defect 3: fresh candidates rebuilt from the increment only", ["-Dfault=3", "-Dpolicies=keep-sfx"], "some"),
    # Defect 4 was once listed as measured harmless under bud3 (expected zero): there the window backoff re-mines after an
    # abort, so the half-built candidates are rarely read. The measurement machine then found 1 failing query over 2708
    # (2026-11-21), so "harmless" only meant "rarely given the chance". As defect 6, it is now checked where it must act: the
    # test hook aborts mid-rebuild under bud and bud2, which answer from the tracked set after an abort (measured on the
    # development machine three times: 9, 10 and 10 failing over 1354 queries; clean twin: 0).
    ("defect 4: half-built candidates left in the tracked set",
     ["-Dfault=4", "-DforceMidCandidateAbort=true", "-Dpolicies=bud2-c1000000000,bud-c1000000000"], "some"),
    ("defect 5: aborted discovery skips the fallback re-mine", ["-Dfault=5", "-Dpolicies=" + BUD3], "some"),
    # Defect 6 needs a query after the abort that answers from the tracked set. bud3 re-mines the queries after an
    # abort (window backoff), so there the defect cannot act (measured: 0 failing over 2708 queries). bud and bud2
    # share the abort path without backoff; with a budget so large that only the test hook aborts, the outcome does
    # not depend on timing (measured three times: 3, 3 and 2 failing over 1354 queries; clean twin: 0). The count stays
    # small because the hook hits one candidate per abort, and which one varies with thread scheduling: a weak check.
    ("defect 6: aborted discovery keeps candidates mid-rebuild",
     ["-Dfault=6", "-DforceMidCandidateAbort=true", "-Dpolicies=bud2-c1000000000,bud-c1000000000"], "some"),
    ("clean: hook-only aborts, bud and bud2", ["-DforceMidCandidateAbort=true", "-Dpolicies=bud2-c1000000000,bud-c1000000000"], "zero"),
    ("defect 7: backoff answers from the stale set", ["-Dfault=7", "-Dpolicies=" + BUD3], "some"),
    ("defect 8: whole-database index misses the last sequence", ["-Dfault=8", "-Dpolicies=keep-sfx,bud3-c1"], "some"),
    ("defect: dense build stores s-pairs backward", ["-Deucs.build=dense", "-Deucs.fault=3", "-Dpolicies=keep-sfx," + BUD3], "some"),
    ("defect: partitioned build loses a partition", ["-Deucs.build=partitioned", "-Deucs.fault=4", "-Dpolicies=keep-sfx," + BUD3], "some"),
    ("defect: sketch estimate below the true value", ["-Deucs.build=sketch", "-Deucs.fault=5", "-Dpolicies=keep-sfx," + BUD3], "some"),
    ("clean: seed fused into the first query (bud3fs)", ["-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3fs")], "zero"),
    ("defect 9: fused seed loses the batches before the first query", ["-Dfault=9", "-Dpolicies=" + BUD3.replace("bud3", "bud3fs")], "some"),
    ("clean: reserve gate (bud3rs), premium 0.1, 0 and 1e9",
     ["-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3rs") + ",bud3rs-e0-c1,bud3rs-e1000000000-c1"], "zero"),
    # c = 0.001 aborts nearly every attempt, so the reserve goes negative and refuses the later ones.
    ("defect 10: a refused attempt answers from the stale set", ["-Dfault=10", "-Dpolicies=bud3rs-c0.001,bud3rs-c0"], "some"),
    ("clean: reserve budget (bud3rb), premium 0.1, 0 and 1e9",
     ["-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3rb") + ",bud3rb-e0-c1,bud3rb-e1000000000-c1"], "zero"),
    ("defect 10 under bud3rb: a refused attempt answers from the stale set", ["-Dfault=10", "-Dpolicies=bud3rb-c0.001-e0,bud3rb-c0-e0"], "some"),
    # bud3rbx with a rate of 1 pattern per second skips wherever the bound has a form; with 1e300 it never skips. Both
    # must stay exact: a skip is a re-mine.
    ("clean: bound selector (bud3rbx) skipping wherever a bound applies",
     ["-DselectorRate=1", "-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3rbx")], "zero+skips"),
    ("clean: bound selector (bud3rbx) never skipping at a positive budget",
     ["-DselectorRate=1e300", "-Dpolicies=keep-sfx," + BUD3.replace("bud3-c0,", "").replace("bud3", "bud3rbx")], "zero+noskips"),
    # bud3rbw: the cross-check (-DgateCrossCheck) recomputes the bound from the raw window at every selector query.
    ("clean: window gate (bud3rbw) skipping wherever a bound applies",
     ["-DgateCrossCheck=true", "-DselectorRate=1", "-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3rbw")], "zero+gate"),
    ("clean: window gate (bud3rbw) never skipping at a positive budget",
     ["-DgateCrossCheck=true", "-DselectorRate=1e300", "-Dpolicies=keep-sfx," + BUD3.replace("bud3-c0,", "").replace("bud3", "bud3rbw")],
     "zero+gate+noskips"),
    ("defect 17: the anchor reset leaves the selector bookkeeping paused",
     ["-Dfault=17", "-DgateCrossCheck=true", "-DselectorRate=1", "-Dpolicies=bud3rbw-c1"], "throws"),
    ("clean: heap guard judged on the live heap (bud3live)", ["-Dpolicies=keep-sfx," + BUD3.replace("bud3", "bud3live")], "zero"),
    # A guard of a few bytes is breached at every attempt: bud3 aborts on the raw reading, bud3live collects and then aborts.
    ("clean: heap guard breached at every attempt, bud3 and bud3live",
     ["-DheapGuard=0.000000001", "-Dpolicies=keep-sfx,bud3-c1000000000,bud3live-c1000000000"], "zero+aborts"),
]

# (name, JVM properties, expected) for the reserve check: test.QueryScheduleProbe on SIGN with bud3rs (c = 0.001 and no
# premium: attempts abort and, once the reserve is spent, are refused; c = 1e9: every attempt completes), then
# tools/check_reserve.py on its log. With the default premium the reserve refills faster than the tiny budget drains
# (measured: 8 aborts, 0 refusals), so the refusal path would go unchecked. "pass" = probe exact and the
# check clean over a non-zero number of queries with at least one abort and one refusal; "fail" = the check reports.
# bud3rb needs a reserve that is positive but below c * F_hat, or its capped budget never differs from bud3rs's (measured:
# with the bud3rs settings above the bud3rb log is the bud3rs log, and defects 12 and 13 went uncaught). A heap guard of a
# few bytes aborts every attempt within milliseconds; with c = 0.1 and no premium the first abort leaves a reserve below
# the next c * F_hat, so a later attempt runs on a capped budget, and the reserve is then negative and refuses the rest.
# "pass" for bud3rb also requires at least one capped attempt. c was 0.1 while the fused seed collected garbage inside its
# clock; without that collection F_hat at q1 is smaller, and c = 0.1 leaves a negative reserve after the first abort (measured
# 2026-11-20 on SIGN: 1 abort, 13 refusals, 0 capped; c = 0.2 and 0.3: 2 capped; c = 0.5 and 1: 1 capped, no refusal).
RSV = "bud3rs-c0.001-e0,bud3rs-c1000000000"
RB = "bud3rb-c0.2-e0"
RX = "bud3rbx-c0.1-e0"
RW = "bud3rbw-c0.1-e0"
TINY_GUARD = "-DheapGuard=0.000000001"
RESERVE = [
    ("reserve: probe on SIGN, then the reserve check", [], RSV, "pass"),
    ("defect 11: an aborted attempt is not charged to the reserve", ["-Dfault=11"], RSV, "fail"),
    ("reserve budget (bud3rb): probe on SIGN, then the reserve check", [TINY_GUARD], RB, "pass"),
    ("defect 12: the bud3rb budget ignores the reserve", [TINY_GUARD, "-Dfault=12"], RB, "fail"),
    ("defect 13: the bud3rb deadline keeps the full budget", [TINY_GUARD, "-Dfault=13"], RB, "fail"),
    # bud3rbx at a rate of 1 pattern per second: on SIGN the bound has a form only at the first query after the seed
    # (measured: one skip, then an aborted attempt and refusals), so the run has both a skip and an attempt.
    ("bound selector (bud3rbx): probe on SIGN, then the reserve check", [TINY_GUARD, "-DselectorRate=1"], RX, "pass"),
    ("defect 14: the bound selector never skips", [TINY_GUARD, "-DselectorRate=1", "-Dfault=14"], RX, "fail"),
    ("defect 16: a bound skip is charged to the reserve", [TINY_GUARD, "-DselectorRate=1", "-Dfault=16"], RX, "fail"),
    # bud3rbw on SIGN (B = 21): the window passes 2B within the run, so gated queries follow the open ones.
    ("window gate (bud3rbw): probe on SIGN, then the reserve and gate check", [TINY_GUARD, "-DselectorRate=1"], RW, "pass"),
]


def capped_attempts(exactness_csv):
    """bud3rb attempts whose budget is below floor(c * F_hat), i.e. where the reserve cut the budget."""
    n = 0
    for r in csv.DictReader(open(exactness_csv, encoding="utf-8", newline="")):
        if r["policy"].split("-")[0] == "bud3rb" and r["action"] in ("discover", "aborted"):
            c = 1.0
            for part in r["policy"].split("-")[1:]:
                if part.startswith("c"):
                    c = float(part[1:])
            n += int(r["attempt_budget_us"]) < int(c * int(r["fhat_us"]))
    return n

# (name, JVM properties, expected) for test.HeavyBoundCheck: "pass" = both parts tested something and nothing violated the
# bound; "fail" = a violation (fault 15: the bound 2^d ignores repeated items).
HEAVY_BOUND = [
    ("heavy-sequence bound: brute force per sequence and discovery engine per window", [], "pass"),
    ("defect 15: the heavy-sequence bound ignores repeated items", ["-Dfault=15"], "fail"),
]

# (name, JVM properties, expected) for test.HeapValveCheck: "pass" = all four cases tested and correct; "fail" = a case fails.
# (name, JVM properties, expected) for test.WindowGateCheck: "pass" = closed and open gates and boundary windows (n = 2B - 1)
# with a form (b) bound all occur, and no closed gate hides a bound; "fail" = a violation (fault 18: closed at n >= 2B - 1).
WINDOW_GATE = [
    ("window gate: closed only where no bound exists, boundary n = 2B - 1", [], "pass"),
    ("defect 18: the window gate closes one sequence early", ["-Dfault=18"], "fail"),
]

# (name, JVM properties, expected) for the seed clock: test.QueryScheduleProbe on SIGN with F, bud3rbw and its -sgc control,
# then tools/check_reserve.py. "pass" = probe exact, reserve check clean (it requires seed_gc = 0 on every row of bud3rbw and >= 1
# at q0 of the control), F has no collection either, and at q0 the seed explored as many nodes as the control and at least as many
# as F's re-mine (the seed explores every node of the re-mine); "fail" = the reserve check reports (fault 19: the seed collects).
SEED_CLOCK = [
    ("seed clock: no collection in the fused seed, -sgc control keeps it", [], "pass"),
    ("defect 19: the fused seed collects garbage inside its clock", ["-Dfault=19"], "fail"),
]

# (name, dataset, delta, B, fault, expected) for test.RenumberCheck: "pass" = the renumbered database yields the same patterns
# and values as the file's own ids, over at least one pattern; "fail" = a renumbering that merges two items, or a comparison
# that skips the translation back, is caught. C8T1S5I8N5K is the data set whose ids are sparse (68,240 items, ids to 4,999,999).
RENUMBER = [
    ("item renumbering: same patterns on SIGN", "SIGN", "0.005", "21", "", "pass"),
    ("item renumbering: same patterns on C8T1S5I8N5K", "C8T1S5I8N5K", "0.001", "2827", "", "pass"),
    ("defect: renumbering merges two items", "SIGN", "0.005", "21", "collide", "fail"),
    ("defect: comparison skips the translation back", "C8T1S5I8N5K", "0.001", "2827", "notranslate", "fail"),
]

# (name, dataset, delta, B, fault, expected) for test.RescanCheck: "pass" = rescanning each pattern's full occurrence list
# gives the same tracked state and the same answers as the tail-only update, over patterns that occur after seeding;
# "fail" = fault 20 (a new occurrence dropped from a list) or fault 21 (the seed lists miss the first chunk) is caught.
RESCAN = [
    ("rescan ablation: same state on SIGN", "SIGN", "0.005", "21", "", "pass"),
    ("rescan ablation: same state on LEVIATHAN", "LEVIATHAN", "0.005", "175", "", "pass"),
    ("rescan ablation: same state on BIBLE", "BIBLE", "0.005", "1091", "", "pass"),
    ("defect 20: the rescan drops a new occurrence", "SIGN", "0.005", "21", "20", "fail"),
    ("defect 21: the seed lists miss the first chunk", "SIGN", "0.005", "21", "21", "fail"),
]

# (name, fault, expected) for test.RIncHuspExampleCheck: the RIncHusp baseline on the worked example of Ishita et al. (2022), every
# value of Tables 4 and 7 and of the tree in Figs. 1-3, plus two synthetic seeding cases; "fail" = the earlier re-implementation's three
# deviations (no pruning after a batch; seeding at the buffer threshold; the PEU bound in place of the paper's candidate condition) are caught.
RINC_EXAMPLE = [
    ("RIncHusp baseline: the paper's worked example", "", "pass"),
    ("defect: RIncHusp keeps patterns the paper prunes", "noprune", "fail"),
    ("defect: RIncHusp seeds at the buffer threshold", "wideseed", "fail"),
    ("defect: RIncHusp generates candidates by the PEU bound", "peubound", "fail"),
]

# (name, fault, expected) for test.PeuSeedVariantCheck: the PEU-seeded ablation of the RIncHusp baseline against the faithful
# baseline on 300 random databases; "fail" = the flag left off, the two seedings swapped, a pattern outside the exact answer.
PEU_VARIANT = [
    ("PEU-seeded RIncHusp ablation: subset of the faithful seeding", "", "pass"),
    ("defect: the ablation flag acts on nothing", "ignore", "fail"),
    ("defect: the two seedings are swapped", "invert", "fail"),
    ("defect: the ablation returns a pattern outside the exact answer", "spurious", "fail"),
]

# (name, part, fault, expected) for test.EmbeddingEnumerationCheck, 150 databases per family: "zero" = no failing query and every
# case the part must contain does occur; "some" = at least one failing query; "threshold" = every answer right, but at least one
# reported discovery threshold differs from the definition. Part "random" compares five query policies on batches of any size;
# part "edge" sends one sequence per batch, queries after each, and sweeps the seed factor lambda over 0.4 to 3. Defects 22-24
# break the matching itself (chunk merge, dominance rule of the trie traversal, rematch frontier), 25-28 the discovery
# threshold and the regularity bound.
EMBED = [
    ("embedding enumerator: all policies", "random", "", "zero"),
    ("embedding enumerator: one-sequence batches, lambda 0.4 to 3", "edge", "", "zero"),
    ("defect 22: the maintenance merge loses the gap between chunks", "random", "22", "some"),
    ("defect 23: the trie traversal's dominance memo ignores the end event", "random", "23", "some"),
    ("defect 24: the rematch frontier keeps the first utility of a position", "random", "24", "some"),
    ("defect 1 under the enumerator: discovery threshold one unit too high", "random", "1", "some"),
    ("defect 25: threshold without its +1, a non-positive one skips discovery", "edge", "25", "some"),
    ("defect 26: a non-positive threshold skips discovery", "edge", "26", "some"),
    ("defect 27: a maximum period equal to the bound is rejected", "random", "27", "some"),
    ("defect 28: the discovery threshold loses its +1", "edge", "28", "threshold"),
]

# (name, fault, expected) for test.StateMemoryCount on SIGN: the summed occurrence-list length equals the definition-level count.
STATE_COUNT = [
    ("state count: occurrence lists match the definition on SIGN", "", "pass"),
    ("defect 20 under the state count: a new occurrence dropped", "20", "fail"),
]

HEAP_VALVE = [
    ("heap valve: raw and live modes on garbage and on live data", [], "pass"),
    ("defect: live heap valve skips its collection", ["-Dheapvalve.fault=1"], "fail"),
    ("defect: live heap valve never re-reads after collecting", ["-Dheapvalve.fault=2"], "fail"),
]


def run(cmd, timeout=3600):
    t0 = time.monotonic()
    p = subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True, timeout=timeout)
    return p, time.monotonic() - t0


_seen = [0]


def skipped(args, name):
    """True when --only or --part leaves this test out. Every test asks exactly once, in the same order in every process."""
    _seen[0] += 1
    if args.only and args.only not in name:
        return True
    i, n = args.part
    return (_seen[0] - 1) % n != i - 1


def part_of(text):
    i, n = (int(x) for x in text.split("/"))
    if not 1 <= i <= n:
        raise argparse.ArgumentTypeError("part %s: expected i/n with 1 <= i <= n" % text)
    return i, n


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--part", type=part_of, default=(1, 1), help="i/n: run every n-th test, starting at the i-th")
    ap.add_argument("--trials", type=int, default=150)
    ap.add_argument("--compile", action="store_true", help="compile src/main/java into out/ first")
    ap.add_argument("--only", help="run only the tests whose name contains this text")
    args = ap.parse_args(argv)
    results = []

    if args.compile:
        srcs = [str(p) for p in (ROOT / "src" / "main" / "java").rglob("*.java")]
        p, _ = run(["javac", "--release", "11", "-d", "out"] + srcs)
        results.append(("compile", p.returncode == 0, (p.stderr or "ok").strip().splitlines()[-1] if p.stderr else "ok"))
        if p.returncode != 0:
            print(p.stderr)
            return report(results)

    for name, cmd in (("self-test: machine_info", [sys.executable, "tools/machine_info.py", "--self-test"]),
                      ("self-test: campaign runner", [sys.executable, "tools/campaign.py", "--self-test"]),
                      ("self-test: heap guard summary", [sys.executable, "tools/summarize_heap_guard.py", "--self-test"]),
                      ("self-test: reserve check", [sys.executable, "tools/check_reserve.py", "--self-test"]),
                      ("self-test: reserve-budget summary", [sys.executable, "tools/summarize_budget.py", "--self-test"]),
                      ("self-test: bound selector summary", [sys.executable, "tools/summarize_selector.py", "--self-test"]),
                      ("self-test: window gate summary", [sys.executable, "tools/summarize_gate.py", "--self-test"]),
                      ("self-test: seed clock summary", [sys.executable, "tools/summarize_clock.py", "--self-test"]),
                      ("self-test: S1-S11 suite summary", [sys.executable, "tools/summarize_suite.py", "--self-test"]),
                      ("self-test: S1-S11 suite runner", [sys.executable, "tools/check_suite_runner.py"]),
                      ("self-test: replacement selector", [sys.executable, "tools/select_replacement.py", "--self-test"]),
                      ("self-test: chunk imbalance summary", [sys.executable, "tools/summarize_chunks.py", "--self-test"])):
        if skipped(args, name):
            continue
        p, secs = run(cmd)
        last = (p.stdout.strip().splitlines() or ["(no output)"])[-1]
        results.append((name, p.returncode == 0, "%s (%.0f s)" % (last, secs)))
        print("%-70s %s" % (name, "ok" if p.returncode == 0 else "FAILED"), flush=True)

    for name, props, expected in STRESS:
        if skipped(args, name):
            continue
        cmd = ["java", "-Xmx4g"] + props + ["-cp", "out", "test.QueryScheduleStress", str(args.trials)]
        p, secs = run(cmd)
        if expected == "throws":
            ok = p.returncode != 0 and "IllegalStateException: bud3rbw" in p.stderr
            detail = "exit %d, %s, expected throws (%.0f s)" % (p.returncode, "bud3rbw guard thrown" if ok else (p.stderr or p.stdout)[-200:], secs)
            results.append((name, ok, detail))
            print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)
            continue
        m = re.search(r"compared-queries=(\d+) with-non-empty-oracle=(\d+) failing=(\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        compared, nonempty, failing = map(int, m.groups())
        ma = re.search(r"aborts-in-mining=(\d+)", p.stdout)
        aborts = int(ma.group(1)) if ma else -1
        mb = re.search(r"bound-skips=(\d+)", p.stdout)
        skips = int(mb.group(1)) if mb else -1
        ok = compared > 0 and nonempty > 0 and ((failing > 0) if expected == "some" else (failing == 0))
        if expected == "zero+aborts":
            ok = ok and aborts > 0
        if expected == "zero+noskips":           # c = 0 is excluded: a zero budget makes every bound skip, lawfully
            ok = ok and skips == 0
        if expected == "zero+skips":
            ok = ok and skips > 0
        mg = re.search(r"window-gate gated-queries=(\d+) cross-checked-gated=(\d+) cross-checked-open=(\d+) disagreeing=(\d+) resets-while-paused=(\d+)", p.stdout)
        gq, cg, co, dis, rp = map(int, mg.groups()) if mg else (-1, -1, -1, -1, -1)
        if expected.startswith("zero+gate"):
            ok = ok and gq > 0 and cg > 0 and co > 0 and dis == 0 and rp > 0
            ok = ok and ((skips == 0) if expected.endswith("noskips") else (skips > 0))
        detail = "compared %d (non-empty %d), failing %d, aborts in mining %d, bound skips %d, gated %d, cross-checked %d/%d, disagreeing %d, resets while paused %d, expected %s (%.0f s)" % (
            compared, nonempty, failing, aborts, skips, gq, cg, co, dis, rp, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, props, policies, expected in RESERVE:
        if skipped(args, name):
            continue
        with tempfile.TemporaryDirectory() as tmp:
            p, secs = run(["java", "-Xmx2g"] + props + ["-Dthreads=2", "-Dout=" + tmp, "-cp", "out", "test.QueryScheduleProbe",
                                                       "datasets/SIGN_seq.txt", "datasets/SIGN_eui.txt", "0.005", "21", "16",
                                                       "every", policies])
            runs = [d for d in Path(tmp).iterdir() if d.is_dir()]
            m = re.search(r"compared queries=(\d+) failing=(\d+)", p.stdout)
            if p.returncode != 0 or not m or len(runs) != 1:
                results.append((name, False, "probe exit %d, %d run directories; %s" % (p.returncode, len(runs), (p.stderr or p.stdout)[-300:])))
                print("%-70s FAILED (probe)" % name, flush=True)
                continue
            c = subprocess.run([sys.executable, "tools/check_reserve.py", str(runs[0])], cwd=str(ROOT), capture_output=True, text=True)
            log = (runs[0] / "exactness.csv").read_text(encoding="utf-8")
            capped = capped_attempts(runs[0] / "exactness.csv")
        mc = re.search(r"reserve check: (\d+) queries checked, (\d+) problems", c.stdout)
        checked, problems = (int(mc.group(1)), int(mc.group(2))) if mc else (0, -1)
        aborts, refusals = log.count(",aborted,"), log.count(",gated,")
        bounded, discovers = log.count(",bounded,"), log.count(",discover,")
        rx = policies.split("-")[0] in ("bud3rbx", "bud3rbw")
        rb = policies.startswith("bud3rb") and not rx
        if expected == "pass":
            ok = c.returncode == 0 and checked > 0 and problems == 0 and aborts > 0 and refusals > 0 and (capped > 0 or not rb)
            ok = ok and (not rx or (bounded > 0 and aborts + discovers > 0))
            ok = ok and (not policies.startswith("bud3rbw") or log.count(",window,") > 0)   # the gate closed at least once
        else:
            ok = c.returncode != 0 and problems > 0
        detail = "probe compared %s failing %s; reserve check %d queries, %d problems; %d aborts, %d refusals, %d capped, %d bounded, %d gated by window, expected %s (%.0f s)" % (
            m.group(1), m.group(2), checked, problems, aborts, refusals, capped, bounded, log.count(",window,"), expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, props, expected in HEAVY_BOUND:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx2g"] + props + ["-cp", "out", "test.HeavyBoundCheck"])
        ms = re.search(r"sequences tested=(\d+) violations=(\d+)", p.stdout)
        mw = re.search(r"windows tested=(\d+) violations=(\d+) form-a=(\d+) form-b=(\d+)", p.stdout)
        if not ms or not mw:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        st, sv = map(int, ms.groups()); wt, wv, fa, fb = map(int, mw.groups())
        if expected == "pass":
            ok = p.returncode == 0 and st > 0 and wt > 0 and fa > 0 and fb > 0 and sv == 0 and wv == 0
        else:
            ok = sv + wv > 0
        detail = "sequences %d (violations %d), windows %d (violations %d, form a %d, form b %d), expected %s (%.0f s)" % (
            st, sv, wt, wv, fa, fb, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, props, expected in WINDOW_GATE:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx2g"] + props + ["-cp", "out", "test.WindowGateCheck"])
        m = re.search(r"windows tested=(\d+) violations=(\d+) closed=(\d+) open-with-bound=(\d+) boundary=(\d+) boundary-with-form-b=(\d+) closed-with-bound=(\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        wt, wv, wc, wo, wb, wbb, wcb = map(int, m.groups())
        if expected == "pass":
            ok = p.returncode == 0 and wt > 0 and wv == 0 and wc > 0 and wo > 0 and wbb > 0 and wcb == 0
        else:
            ok = wv > 0
        detail = "windows %d, violations %d, closed %d, open with a bound %d, boundary %d (form b %d), closed with a bound %d, expected %s (%.0f s)" % (
            wt, wv, wc, wo, wb, wbb, wcb, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, props, expected in SEED_CLOCK:
        if skipped(args, name):
            continue
        with tempfile.TemporaryDirectory() as tmp:
            p, secs = run(["java", "-Xmx2g"] + props + ["-DselectorRate=1e8", "-Dthreads=2", "-Dout=" + tmp, "-cp", "out",
                                                       "test.QueryScheduleProbe", "datasets/SIGN_seq.txt", "datasets/SIGN_eui.txt",
                                                       "0.005", "21", "16", "every", "remine-nogc,bud3rbw-c1,bud3rbw-c1-sgc"])
            runs = [d for d in Path(tmp).iterdir() if d.is_dir()]
            m = re.search(r"compared queries=(\d+) failing=(\d+)", p.stdout)
            if p.returncode != 0 or not m or len(runs) != 1:
                results.append((name, False, "probe exit %d, %d run directories; %s" % (p.returncode, len(runs), (p.stderr or p.stdout)[-300:])))
                print("%-70s FAILED (probe)" % name, flush=True)
                continue
            c = subprocess.run([sys.executable, "tools/check_reserve.py", str(runs[0])], cwd=str(ROOT), capture_output=True, text=True)
            rows = list(csv.DictReader(open(runs[0] / "exactness.csv", encoding="utf-8", newline="")))
        mc = re.search(r"reserve check: (\d+) queries checked, (\d+) problems", c.stdout)
        checked, problems = (int(mc.group(1)), int(mc.group(2))) if mc else (0, -1)
        gcF = sum(int(r["seed_gc"]) for r in rows if r["policy"] == "remine-nogc")
        q0 = {r["policy"]: int(r["engine_nodes"]) for r in rows if r["query"] == "0"}
        nodes_ok = q0.get("bud3rbw-c1", -1) == q0.get("bud3rbw-c1-sgc", -2) and q0.get("bud3rbw-c1", -1) >= q0.get("remine-nogc", 1 << 62)
        if expected == "pass":
            ok = c.returncode == 0 and checked > 0 and problems == 0 and int(m.group(2)) == 0 and gcF == 0 and nodes_ok
        else:
            ok = c.returncode != 0 and problems > 0
        detail = "probe compared %s failing %s; reserve check %d queries, %d problems; F collections %d; q0 nodes F %s, seed %s, control %s, expected %s (%.0f s)" % (
            m.group(1), m.group(2), checked, problems, gcF, q0.get("remine-nogc"), q0.get("bud3rbw-c1"), q0.get("bud3rbw-c1-sgc"), expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, props, expected in HEAP_VALVE:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx2g"] + props + ["-cp", "out", "test.HeapValveCheck"])
        m = re.search(r"heap valve cases tested=(\d+) failing=(\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        tested, failing = map(int, m.groups())
        ok = tested == 4 and ((failing == 0 and p.returncode == 0) if expected == "pass" else failing > 0)
        detail = "tested %d of 4, failing %d, expected %s (%.0f s)" % (tested, failing, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, ds, delta, b, fault, expected in RENUMBER:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx8g", "-Xss4m", "-cp", "out", "test.RenumberCheck", "datasets/%s_seq.txt" % ds,
                       "datasets/%s_eui.txt" % ds, delta, b, "4"] + ([fault] if fault else []))
        m = re.search(r"patterns (\d+) \(file ids\) vs (\d+) \(renumbered\); equal (\d+), differing (\d+), extra (\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        nw, ng, eq, df, ex = map(int, m.groups())
        renum = "renumbered;" in p.stdout
        if expected == "pass":
            ok = p.returncode == 0 and nw > 0 and eq == nw == ng and df == 0 and ex == 0 and (renum or ds != "C8T1S5I8N5K")
        else:
            ok = p.returncode != 0 and (df > 0 or ex > 0)
        detail = "patterns %d vs %d, equal %d, differing %d, extra %d, renumbered %s, expected %s (%.0f s)" % (
            nw, ng, eq, df, ex, renum, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)
    for name, fault, expected in RINC_EXAMPLE:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx2g", "-cp", "out", "test.RIncHuspExampleCheck"] + ([fault] if fault else []))
        m = re.search(r"compared (\d+) values, (\d+) mismatching", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        n, bad = map(int, m.groups())
        ok = (p.returncode == 0 and n > 0 and bad == 0) if expected == "pass" else (p.returncode != 0 and bad > 0)
        detail = "compared %d values, %d mismatching, expected %s (%.0f s)" % (n, bad, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, fault, expected in PEU_VARIANT:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx2g", "-cp", "out", "test.PeuSeedVariantCheck", "300"] + ([fault] if fault else []))
        m = re.search(r"(\d+) cases, (\d+) values compared, (\d+) violations; seeding differs in (\d+) cases", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        nc, nv, bad, differs = map(int, m.groups())
        if expected == "pass":
            ok = p.returncode == 0 and nv > 0 and bad == 0 and differs > 0
        else:
            ok = p.returncode != 0 and (bad > 0 or differs == 0)
        detail = "%d cases, %d values, %d violations, seeding differs in %d, expected %s (%.0f s)" % (nc, nv, bad, differs, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, ds, delta, b, fault, expected in RESCAN:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx8g", "-Xss4m", "-cp", "out", "test.RescanCheck", "datasets/%s_seq.txt" % ds,
                       "datasets/%s_eui.txt" % ds, delta, b, "4"] + ([fault] if fault else []))
        m = re.search(r"tracked (\d+) \(tail-only\) vs (\d+) \(rescan\); equal (\d+), differing (\d+), extra (\d+);"
                      r" occurring after seeding (\d+); answers (\d+) vs (\d+), equal (\d+), differing (\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        t0, t1, eq, df, ex, mv, a0, a1, aeq, adf = map(int, m.groups())
        if expected == "pass":
            ok = p.returncode == 0 and t0 > 0 and mv > 0 and eq == t0 == t1 and df == ex == adf == 0 and aeq == a0 == a1
        else:
            ok = p.returncode != 0 and (df > 0 or ex > 0 or adf > 0)
        detail = "tracked %d vs %d, equal %d, differing %d, extra %d, occurring after seeding %d, answers %d vs %d, differing %d," \
                 " expected %s (%.0f s)" % (t0, t1, eq, df, ex, mv, a0, a1, adf, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, part, fault, expected in EMBED:
        if skipped(args, name):
            continue
        p, secs = run(["java", "-Xmx4g", "-Dpart=" + part] + (["-Dfault=" + fault] if fault else []) +
                      ["-cp", "out", "test.EmbeddingEnumerationCheck", "150"])
        m = re.search(r"part=%s policies=\d+ compared-queries=(\d+) with-non-empty-reference=(\d+) failing=(\d+)" % part, p.stdout)
        mb = re.search(r"part=%s bridged-empty-chunks=(\d+) in-batches=\d+ at-bound=(\d+) one-above-bound=(\d+)" % part, p.stdout)
        mt = re.search(r"part=edge threshold-one=(\d+) no-positive-threshold=(\d+) thresholds-compared=(\d+) thresholds-wrong=(\d+)", p.stdout)
        if not m or not mb or (part == "edge" and not mt):
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        compared, nonempty, failing = map(int, m.groups())
        bridged, at, above = map(int, mb.groups())
        one, none, tcmp, twrong = map(int, mt.groups()) if mt else (0, 0, 0, 0)
        ok = compared > 0 and nonempty > 0 and at > 0 and above > 0
        ok = ok and (bridged > 0 if part == "random" else one > 0 and none > 0 and tcmp > 0)
        if expected == "zero":
            ok = ok and failing == 0 and twrong == 0 and p.returncode == 0
        elif expected == "some":
            ok = ok and failing > 0 and p.returncode != 0
        else:
            ok = ok and failing == 0 and twrong > 0 and p.returncode != 0
        detail = "%d queries, %d non-empty, %d failing; bridged %d, at bound %d, one above %d; threshold one %d, none %d, wrong %d of %d, expected %s (%.0f s)" % (
            compared, nonempty, failing, bridged, at, above, one, none, twrong, tcmp, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)

    for name, fault, expected in STATE_COUNT:
        if skipped(args, name):
            continue
        with tempfile.TemporaryDirectory() as t:
            p, secs = run(["java", "-Xmx8g", "-Xss4m"] + (["-Dfault=" + fault] if fault else []) +
                          ["-cp", "out", "test.StateMemoryCount", str(Path(t) / "state.tsv"), "4", "SIGN", "4", "SIGN"])
        m = re.search(r"definition-level count over (\d+) tracked patterns: (\d+) against (\d+)", p.stdout)
        if not m:
            results.append((name, False, "no summary line; exit %d; %s" % (p.returncode, (p.stderr or p.stdout)[-300:])))
            print("%-70s FAILED (no summary)" % name, flush=True)
            continue
        n, brute, counted = map(int, m.groups())
        ok = n > 0 and ((p.returncode == 0 and brute == counted) if expected == "pass" else (p.returncode != 0 and brute != counted))
        detail = "%d patterns, definition %d, counted %d, expected %s (%.0f s)" % (n, brute, counted, expected, secs)
        results.append((name, ok, detail))
        print("%-70s %s  %s" % (name, "ok" if ok else "FAILED", detail), flush=True)
    return report(results)


def report(results):
    bad = [r for r in results if not r[1]]
    print("\n%d/%d tests as expected" % (len(results) - len(bad), len(results)))
    for name, _, detail in bad:
        print("  FAILED: %s: %s" % (name, detail))
    return 1 if bad or not results else 0


if __name__ == "__main__":
    sys.exit(main())
