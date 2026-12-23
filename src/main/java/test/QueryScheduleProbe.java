package test;

import algorithms.AlgoPRIncHUSP;
import algorithms.AlgoParRemine;
import algorithms.AlgoRHUSP;
import algorithms.AlgoRHUSPMinerParallel;
import algorithms.IncrementalHUSPMiner;
import algorithms.SeqConverter;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Feasibility probe for exact answers under a query schedule.
 *
 * <p>The data arrive as {@code k} batches (the first holds a quarter of the data, the rest split
 * evenly). After the batches named by the schedule, each miner is queried, and its answer is compared
 * with an independent oracle ({@link AlgoRHUSP}, a different code path from the parallel engine)
 * mined on exactly the same prefix: pattern keys, utilities and maximum periods, cell by cell. Miners:
 * <ul>
 *   <li>{@code keep}: the proposed miner, anchor fixed at seeding (the reported behaviour);</li>
 *   <li>{@code reset}: the proposed miner, anchor moved to the current prefix after every query;</li>
 *   <li>suffix {@code -sfx} on either: discovery also prunes on the leading-gap lower bound of the
 *       suffix window ({@link AlgoPRIncHUSP#suffixWindowPrune}); suffix {@code -gf}: fresh candidates
 *       whose item posting lists leave a gap above the bound are rejected before the state rebuild
 *       ({@link AlgoPRIncHUSP#rebuildGapFilter});</li>
 *   <li>{@code remine}: the parallel static engine run from scratch at each query only.</li>
 * </ul>
 * All three use the same engine scheduler, so timing differences are not a scheduler artefact.
 *
 * <pre>
 *   java -cp out test.QueryScheduleProbe datasets/SIGN_seq.txt datasets/SIGN_eui.txt 0.005 21 16 every
 *   java -cp out test.QueryScheduleProbe ... 16 every:4 keep,reset
 *   java -Dfault=2 -cp out test.QueryScheduleProbe ...      # deliberate defect; the probe must fail
 * </pre>
 *
 * <p>Output goes to {@code results-probe/<timestamp>_<dataset>/}: {@code run_meta.json} (command,
 * commit, tree state, source and data hashes, environment), {@code exactness.csv} (counts only) and
 * {@code timing_feasibility.csv}. Without {@code -Dwarmup=true} or {@code -Dwarmrounds=N} the first policy of the
 * JVM pays the JIT warm-up on its first query. Timings from the development machine decide whether a mechanism is worth building, nothing more.
 * Exit status is non-zero when any query disagrees with the oracle or no query could be compared.
 */
public class QueryScheduleProbe {

    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            System.err.println("usage: QueryScheduleProbe seq eui delta absB batches schedule [policies]");
            System.exit(2);
        }
        String seqFile = args[0], euiFile = args[1];
        double delta = Double.parseDouble(args[2]);
        int absB = Integer.parseInt(args[3]);
        int k = Integer.parseInt(args[4]);
        String schedule = args[5];
        String[] policies = (args.length > 6 ? args[6] : "keep-sfx,reset-sfx,remine").split(",");
        int threads = Integer.getInteger("threads", Runtime.getRuntime().availableProcessors());
        AlgoPRIncHUSP.FAULT = Integer.getInteger("fault", 0);
        // Declare the bound before any miner is built: ExpConfig switches on the floor prune and the
        // permanent eviction only under a declared absolute bound, as in the reported runs.
        ExpConfig.absoluteMode = true;
        ExpConfig.absoluteB = absB;
        String tag = ExpUtil.datasetTag(seqFile);

        List<List<int[]>> all = ExpUtil.loadAll(seqFile, euiFile);
        double dOld = Double.parseDouble(System.getProperty("dold", "0.25"));
        String oracleMode = System.getProperty("oracle", "independent");
        boolean remineReference = "remine".equals(oracleMode);
        // first: the first policy of the run is the reference for the others (no extra mining; used by the timing
        //        campaign, where exactness against an independent oracle is a separate experiment);
        // none:  no comparison at all (single-policy timing cells).
        boolean firstReference = "first".equals(oracleMode), noReference = "none".equals(oracleMode);
        String outRoot = System.getProperty("out", "results-probe");
        String cell = System.getProperty("cell", "");
        List<List<List<int[]>>> batches = ExpUtil.split(all, ExpConfig.fineRatios(k, dOld));
        boolean[] queryAfter = schedule(schedule, batches.size());

        File dir = new File(outRoot,
                new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()) + "_" + tag
                        + (cell.isEmpty() ? "" : "_" + cell)
                        + (AlgoPRIncHUSP.FAULT != 0 ? "_fault" + AlgoPRIncHUSP.FAULT : ""));
        if (!dir.mkdirs()) throw new IOException("cannot create " + dir);
        writeMeta(dir, args, seqFile, euiFile, threads);
        System.out.printf("%s N=%d delta=%s B=%d k=%d dOld=%s schedule=%s threads=%d fault=%d reference=%s -> %s%n",
                tag, all.size(), args[2], absB, batches.size(), dOld, schedule, threads, AlgoPRIncHUSP.FAULT,
                firstReference ? "first policy of this run (NOT independent)" : noReference ? "none"
                        : remineReference ? "parallel engine (NOT independent)" : "independent oracle", dir);

        // Oracle per queried prefix, computed once and shared by every policy.
        Map<Integer, Map<String, long[]>> oracle = new HashMap<>();
        List<List<int[]>> prefix = new ArrayList<>();
        for (int b = 0; b < batches.size() && !firstReference && !noReference; b++) {
            prefix.addAll(batches.get(b));
            if (!queryAfter[b]) continue;
            long minUtil = (long) Math.ceil(delta * ExpUtil.totalUtil(prefix));
            Map<String, long[]> canon = new HashMap<>();
            if (remineReference) {
                // Reference = the parallel engine re-run on the prefix. NOT independent of the proposal's
                // discovery engine; used only where the independent oracle is too slow (hours per prefix).
                IncrementalHUSPMiner ref = build("remine", threads, absB);
                ref.initialBuild(new ArrayList<>(prefix), delta, 0.0);
                for (Map.Entry<String, long[]> e : ref.getHighUtilityPatterns().entrySet())
                    canon.put(SeqConverter.canonical(e.getKey()), e.getValue());
                ref.close();
            } else {
                AlgoRHUSP o = new AlgoRHUSP();
                for (Map.Entry<String, long[]> e : o.mine(new ArrayList<>(prefix), minUtil, absB).entrySet())
                    canon.put(SeqConverter.canonical(e.getKey()), e.getValue());
            }
            oracle.put(b, canon);
            System.out.printf("  oracle after batch %d: N=%d minUtil=%d patterns=%d%n",
                    b, prefix.size(), minUtil, canon.size());
        }

        if (Boolean.getBoolean("warmup")) warmUp(dir, batches.get(0), delta, threads, absB);

        int compared = 0, failing = 0;
        try (BufferedWriter ex = new BufferedWriter(new FileWriter(new File(dir, "exactness.csv")));
             BufferedWriter tm = new BufferedWriter(new FileWriter(new File(dir, "timing_feasibility.csv")))) {
            ex.write("dataset,policy,batches,schedule,fault,query,after_batch,n_seqs,oracle_size,returned,"
                    + "missing,extra,utility_mismatch,period_mismatch,increment_seqs,threshold,candidates,fresh,"
                    + "gap_rejected,tracked_after,action,r,kept_on_abort,budget_ms,attempt_ms,attempt_load_ms,"
                    + "attempt_preprocess_ms,attempt_enum_ms,attempt_rebuild_ms,abort_phase,heap_guard_mb,heap_start_mb,"
                    + "heap_abort_mb,heap_live_after_abort_mb,heap_valve_collections,abort_cause,fhat_us,charge_us,reserve_us,gate,attempt_budget_us,floor_us,"
                    + "bound_log2,bound_form,selector_us,selector_rate,bound_gate,selector_b,engine_nodes,seed_gc\n");
            tm.write("dataset,policy,batches,schedule,fault,query,after_batch,ingest_ms,query_ms,"
                    + "discovery_mine_ms,rebuild_ms,seed_ms\n");
            final long limitS = Long.getLong("limit", 0);         // per-policy time limit, reference excluded
            // -Dwarmrounds=N: run the whole policy list N times on the same schedule before the measured round, results
            // discarded. For cells of a fraction of a second the JIT state, not the policy, would decide the time otherwise.
            final int warmRounds = Integer.getInteger("warmrounds", 0);
            List<String> order = new ArrayList<>();
            for (int i = 0; i <= warmRounds; i++) order.addAll(java.util.Arrays.asList(policies));
            for (int run = 0; run < order.size(); run++) {
                final String policy = order.get(run);
                final boolean discarded = run < warmRounds * policies.length;
                Thread dog = null;
                if (limitS > 0) {
                    final String pol = policy;
                    dog = new Thread(() -> {
                        try { Thread.sleep(limitS * 1000L); } catch (InterruptedException ie) { return; }
                        System.out.printf("  %s TIMEOUT after %d s (policy time, reference excluded)%n", pol, limitS);
                        System.out.flush();
                        Runtime.getRuntime().halt(4);
                    });
                    dog.setDaemon(true);
                    dog.start();
                }
                IncrementalHUSPMiner m = build(policy, threads, absB);
                algorithms.Prof.reset();
                // engine_nodes and seed_gc of a row count everything since the previous row of the policy (or its start):
                // explored nodes of every engine run, aborted ones included, and every MemMeter.reset (a collection in the clock)
                long nodesMark = algorithms.AlgoRHUSPMinerParallel.NODES_TOTAL.get(), gcMark = algorithms.MemMeter.RESETS.get();
                long t0 = System.nanoTime();
                m.initialBuild(batches.get(0), delta, 0.0);
                long seedMs = (System.nanoTime() - t0) / 1_000_000;
                long ingestMs = 0;
                int n = batches.get(0).size(), q = 0;
                for (int b = 0; b < batches.size(); b++) {
                    if (b > 0) {
                        long t1 = System.nanoTime();
                        m.processBatch(batches.get(b));
                        ingestMs += (System.nanoTime() - t1) / 1_000_000;
                        n += batches.get(b).size();
                    }
                    if (!queryAfter[b]) continue;
                    long t2 = System.nanoTime();
                    Map<String, long[]> res = new HashMap<>(m.getHighUtilityPatterns());
                    long queryMs = (System.nanoTime() - t2) / 1_000_000;
                    long nodesNow = algorithms.AlgoRHUSPMinerParallel.NODES_TOTAL.get(), gcNow = algorithms.MemMeter.RESETS.get();
                    final long qNodes = nodesNow - nodesMark, qGc = gcNow - gcMark;
                    nodesMark = nodesNow; gcMark = gcNow;
                    boolean isReference = (firstReference && policy.equals(policies[0])) || noReference;
                    if (firstReference && policy.equals(policies[0])) {
                        Map<String, long[]> canon = new HashMap<>();
                        for (Map.Entry<String, long[]> e : res.entrySet()) canon.put(SeqConverter.canonical(e.getKey()), e.getValue());
                        oracle.put(b, canon);
                    }
                    if (!oracle.containsKey(b)) oracle.put(b, new HashMap<>());
                    int[] d = isReference ? new int[4] : diff(res, oracle.get(b));
                    if (!isReference && !discarded) {
                        compared++;
                        if (d[0] + d[1] + d[2] + d[3] > 0) failing++;
                    }
                    AlgoPRIncHUSP p = (m instanceof AlgoPRIncHUSP) ? (AlgoPRIncHUSP) m : null;
                    if (!discarded) ex.write(String.join(",", tag, policy, "" + batches.size(), schedule, "" + AlgoPRIncHUSP.FAULT,
                            "" + q, "" + b, "" + n, "" + oracle.get(b).size(), "" + res.size(),
                            "" + d[0], "" + d[1], "" + d[2], "" + d[3],
                            p == null ? "" : "" + p.lastQueryIncrementSeqs,
                            p == null ? "" : "" + p.lastQueryThreshold,
                            p == null ? "" : "" + p.lastQueryCandidates,
                            p == null ? "" : "" + p.lastQueryFresh,
                            p == null ? "" : "" + p.lastQueryGapRejected,
                            p == null ? "" : "" + m.trackedCount(),
                            p == null || !(p.adaptiveQuery || p.costCapped) ? "" : (p.lastQueryAction == 0 ? "discover"
                                    : p.lastQueryAction == 1 ? "remine" : p.lastQueryAction == 2 ? "aborted"
                                    : p.lastQueryAction == 3 ? "skipped" : p.lastQueryAction == 4 ? "seed"
                                    : p.lastQueryAction == 5 ? "gated" : p.lastQueryAction == 6 ? "bounded" : "none"),
                            p == null || !(p.adaptiveQuery || p.costCapped) ? "" : String.format(java.util.Locale.ROOT, "%.2f", p.lastQueryR),
                            p == null || !p.costCapped ? "" : "" + p.lastQueryKept,
                            p == null || !p.costCapped ? "" : "" + p.lastBudgetMs,
                            p == null || !p.costCapped ? "" : "" + p.lastAttemptMs,
                            p == null || !p.costCapped ? "" : "" + p.lastAttemptLoadMs,
                            p == null || !p.costCapped ? "" : "" + p.lastAttemptPreprocessMs,
                            p == null || !p.costCapped ? "" : "" + p.lastAttemptEnumMs,
                            p == null || !p.costCapped ? "" : "" + p.lastAttemptRebuildMs,
                            p == null || !p.costCapped ? "" : p.lastAttemptAbortPhase,
                            p == null || !p.costCapped ? "" : "" + p.lastHeapGuardMb,
                            p == null || !p.costCapped ? "" : "" + p.lastHeapStartMb,
                            p == null || !p.costCapped ? "" : "" + p.lastHeapAbortMb,
                            p == null || !p.costCapped ? "" : "" + p.lastHeapLiveAfterAbortMb,
                            p == null || !p.costCapped ? "" : "" + p.lastHeapValveCollections,
                            p == null || !p.costCapped ? "" : p.lastAbortCause,
                            p == null || !p.reserveGate ? "" : "" + p.lastFhatUs,
                            p == null || !p.reserveGate ? "" : "" + p.lastChargeUs,
                            p == null || !p.reserveGate ? "" : "" + p.lastReserveUs,
                            p == null || !p.reserveGate ? "" : (p.lastQueryGated ? "1" : "0"),
                            p == null || !p.reserveGate ? "" : "" + p.lastAttemptBudgetUs,
                            p == null || !p.reserveCapBudget ? "" : "" + p.lastFloorUs,
                            p == null || !p.boundSelector || Double.isNaN(p.lastBoundLog2) ? ""
                                    : String.format(java.util.Locale.ROOT, "%.9f", p.lastBoundLog2),
                            p == null || !p.boundSelector || p.lastBoundForm == ' ' ? "" : "" + p.lastBoundForm,
                            p == null || !p.boundSelector ? "" : "" + p.lastSelectorUs,
                            p == null || !p.boundSelector ? "" : String.format(java.util.Locale.ROOT, "%.1f", p.selectorRate),
                            p == null || !p.windowGate || !p.lastBoundGated ? "" : "window",
                            p == null || !p.windowGate || p.lastSelectorB == 0 ? "" : "" + p.lastSelectorB,
                            "" + qNodes, "" + qGc) + "\n");
                    if (!discarded) tm.write(String.join(",", tag, policy, "" + batches.size(), schedule, "" + AlgoPRIncHUSP.FAULT,
                            "" + q, "" + b, "" + ingestMs, "" + queryMs,
                            p == null ? "" : "" + p.lastQueryMineMs,
                            p == null ? "" : "" + p.lastQueryRebuildMs,
                            q == 0 ? "" + seedMs : "") + "\n");
                    if (!discarded) System.out.printf("  %-6s q%-2d after b%-2d N=%-6d oracle=%-6d got=%-6d miss=%d extra=%d "
                                    + "uErr=%d pErr=%d  ingest=%dms query=%dms%s%n",
                            policy, q, b, n, oracle.get(b).size(), res.size(), d[0], d[1], d[2], d[3],
                            ingestMs, queryMs, p == null ? ""
                                    : (p.costCapped ? String.format(java.util.Locale.ROOT, "  {budget=%d attempt=%d load=%d pre=%d enum=%d rebuild=%d abort=%s"
                                    + " cause=%s heapMB guard=%d start=%d abort=%d afterGC=%d valveGCs=%d}",
                                    p.lastBudgetMs, p.lastAttemptMs, p.lastAttemptLoadMs, p.lastAttemptPreprocessMs,
                                    p.lastAttemptEnumMs, p.lastAttemptRebuildMs, p.lastAttemptAbortPhase, p.lastAbortCause,
                                    p.lastHeapGuardMb, p.lastHeapStartMb, p.lastHeapAbortMb, p.lastHeapLiveAfterAbortMb,
                                    p.lastHeapValveCollections) : "")
                                    + String.format(java.util.Locale.ROOT, "  [%sthr=%d cand=%d fresh=%d gapRej=%d mine=%dms rebuild=%dms tracked=%d]",
                                    p.adaptiveQuery || p.costCapped ? (p.lastQueryAction == 0 ? "DISCOVER r="
                                            : p.lastQueryAction == 2 ? "ABORTED+REMINE r=" : p.lastQueryAction == 3 ? "SKIP+REMINE r="
                                            : p.lastQueryAction == 4 ? "FUSED-SEED r=" : p.lastQueryAction == 5 ? "GATED+REMINE r="
                                            : p.lastQueryAction == 6 ? "BOUNDED+REMINE r="
                                            : "REMINE r=")
                                            + String.format(java.util.Locale.ROOT, "%.1f ", p.lastQueryR) : "",
                                    p.lastQueryThreshold, p.lastQueryCandidates, p.lastQueryFresh, p.lastQueryGapRejected,
                                    p.lastQueryMineMs, p.lastQueryRebuildMs, m.trackedCount()));
                    ex.flush(); tm.flush();                          // a timeout halts the JVM: keep finished rows
                    ingestMs = 0;
                    q++;
                }
                ex.flush(); tm.flush();
                if (algorithms.Prof.ON) {
                    String rep = algorithms.Prof.report(threads);
                    System.out.printf("  profile %s threads=%d%n%s", policy, threads, rep);
                    java.nio.file.Files.writeString(new File(dir, "profile_" + policy + ".txt").toPath(),
                            "policy=" + policy + " threads=" + threads + "\n" + rep);
                }
                m.close();
                if (dog != null) dog.interrupt();                     // this policy finished: cancel its limit
            }
        }
        System.out.printf("compared queries=%d failing=%d%n", compared, failing);
        if ((compared == 0 && !noReference) || failing > 0) System.exit(1);
    }

    /**
     * -Dwarmup=true: before any measured policy, run one full re-mine and one fused seed on the whole old part at ten
     * times the utility ratio, discard both, and write their times to warmup.txt. The first policy of a JVM otherwise
     * pays the JIT and class loading of the mining code on its first query, which the policies after it do not. The
     * higher threshold keeps the same code paths on a subset of the search tree of the first query, so the warm-up
     * costs at most one first query. (A prefix of the old part instead is not cheaper: under an absolute bound B a
     * short prefix leaves the regularity prune almost nothing to cut.)
     */
    static void warmUp(File dir, List<List<int[]>> old, double delta, int threads, int absB) throws IOException {
        StringBuilder sb = new StringBuilder("warm-up on the old part (" + old.size() + " sequences) at ratio "
                + (10 * delta) + ", results discarded\n");
        for (String policy : new String[]{"remine-nogc", "bud3fs"}) {
            IncrementalHUSPMiner w = build(policy, threads, absB);
            long t = System.nanoTime();
            w.initialBuild(new ArrayList<>(old), 10 * delta, 0.0);
            w.getHighUtilityPatterns();
            long ms = (System.nanoTime() - t) / 1_000_000;
            w.close();
            sb.append(policy).append(" ms=").append(ms).append('\n');
            System.out.printf("  warm-up %s on %d sequences at ratio %s: %d ms (discarded)%n", policy, old.size(), 10 * delta, ms);
        }
        Files.write(new File(dir, "warmup.txt").toPath(), sb.toString().getBytes("UTF-8"));
    }

    static IncrementalHUSPMiner build(String policy, int threads, int absB) {
        IncrementalHUSPMiner m;
        switch (policy) {
            case "remine":
            case "remine-nogc":
            case "remine-nogc-steal":                                  // scheduler ablation: stealing at the root only
            case "remine-nogc-static": {                               // scheduler ablation: static root partition
                AlgoParRemine r = ExpConfig.newParRemine(threads);
                r.parallelStrategy = policy.endsWith("-static") ? AlgoRHUSPMinerParallel.STRAT_STATIC
                        : policy.endsWith("-steal") ? AlgoRHUSPMinerParallel.STRAT_STEAL
                        : AlgoRHUSPMinerParallel.STRAT_RDLB;            // same scheduler as the proposal
                r.mineOnQuery = true;
                r.measureMemory = !policy.contains("-nogc");
                m = r;
                break;
            }
            default: {
                // keep|reset, optionally followed by -sfx (suffix-window prune), -gf (rebuild gap filter)
                // and -l<lambda> (anchor threshold = lambda * minUtil at seeding; default 1)
                // sel[-k<kappa>]: the adaptive selector (keep anchor, suffix prune, gap filter, lambda 1)
                List<String> parts = new ArrayList<>(java.util.Arrays.asList(policy.split("-")));
                boolean sel = parts.get(0).equals("sel");
                boolean bud2 = parts.get(0).equals("bud2");          // bud2: bud + keep rebuilt + overhead gate + no GC
                boolean live = parts.get(0).equals("bud3live");      // bud3live: bud3 with the heap guard judged on the live heap
                boolean gate = parts.get(0).equals("bud3rbw");       // bud3rbw: bud3rbx with the window gate (n >= 2B: no bound)
                if (gate) parts.set(0, "bud3rbx");
                boolean selector = parts.get(0).equals("bud3rbx");   // bud3rbx: bud3rb with the heavy-sequence bound selector
                if (selector) parts.set(0, "bud3rb");
                boolean capped = parts.get(0).equals("bud3rb");      // bud3rb: bud3rs, budget min(c * F_hat, reserve)
                boolean reserve = parts.get(0).equals("bud3rs") || capped;  // bud3rs: bud3fs with every attempt paid from a reserve
                boolean fused = parts.get(0).equals("bud3fs") || reserve;  // bud3fs: bud3 seeded at the first query (fused seed)
                double eps = 0.10;                                   // bud3rs-e<eps>: the reserve's premium per query
                for (String s : parts) if (s.startsWith("e")) eps = Double.parseDouble(s.substring(1));
                if (live || fused) parts.set(0, "bud3");
                boolean bud3 = parts.get(0).equals("bud3");          // bud3: bud + keep rebuilt + window backoff + scaled F_hat
                                                                     //       + heap guard 0.6 + no GC (no overhead gate)
                if (bud2 || bud3) { parts.set(0, "bud"); parts.add("nogc"); }
                boolean bud = parts.get(0).equals("bud");            // bud[-c<factor>]: cost-capped discovery
                double budget = 1.0;
                for (String s : parts) if (s.startsWith("c")) budget = Double.parseDouble(s.substring(1));
                if (bud) { parts.set(0, "sel"); sel = false; }
                double kappa = 50.0;
                for (String s : parts) if (s.startsWith("k") && !s.equals("keep")) kappa = Double.parseDouble(s.substring(1));
                if (sel || bud) { parts.set(0, "keep"); parts.add("sfx"); parts.add("gf"); }
                if (!parts.get(0).equals("keep") && !parts.get(0).equals("reset"))
                    throw new IllegalArgumentException("unknown policy " + policy);
                double lambda = 1.0;
                for (String s : parts) if (s.startsWith("l")) lambda = Double.parseDouble(s.substring(1));
                if (lambda != 1.0 && parts.get(0).equals("reset"))
                    throw new IllegalArgumentException("anchor reset is defined for lambda = 1 only");
                AlgoPRIncHUSP p = lambda == 1.0 ? ExpConfig.newProposed(threads) : ExpConfig.newProposedMu(threads, lambda);
                p.integerDiscoveryThreshold = true;
                p.anchorPolicy = parts.get(0).equals("reset") ? AlgoPRIncHUSP.ANCHOR_RESET : AlgoPRIncHUSP.ANCHOR_KEEP;
                p.suffixWindowPrune = parts.contains("sfx");
                p.rebuildGapFilter = parts.contains("gf");
                p.adaptiveQuery = sel;
                p.costCapped = bud;
                p.budgetFactor = budget;
                p.keepRebuiltOnAbort = bud2 || bud3;
                p.gateByOverhead = bud2;
                p.windowBackoff = bud3;
                p.scaleFhatByN = bud3;
                p.heapGuardFraction = bud3 ? Double.parseDouble(System.getProperty("heapGuard", "0.6")) : 0;  // tests only override
                p.heapGuardLive = live;
                p.fusedSeed = fused;
                p.reserveGate = reserve;
                p.reserveEps = eps;
                p.reserveCapBudget = capped;
                p.boundSelector = selector;
                p.windowGate = gate;
                p.seedMeasuresMemory = parts.contains("sgc");
                if (selector) p.selectorRate = selectorRate();
                p.measureMemoryOnQuery = !parts.contains("nogc");
                p.selectorKappa = kappa;
                m = p;
            }
        }
        m.setAbsoluteMaxReg(absB);
        return m;
    }

    /**
     * The output rate (patterns per second) of the bound selector: -DselectorRate=<value>, or the first line "rate=<value>"
     * of -DselectorRateFile=<path> (written by test.SelectorCalibration on the measurement machine). Missing or not
     * positive: refused, so a selector run never falls back to an unmeasured rate.
     */
    static double selectorRate() {
        String v = System.getProperty("selectorRate");
        String file = System.getProperty("selectorRateFile");
        try {
            if (v == null && file != null)
                for (String line : java.nio.file.Files.readAllLines(new File(file).toPath()))
                    if (line.startsWith("rate=")) { v = line.substring(5).trim(); break; }
        } catch (IOException e) {
            throw new IllegalArgumentException("bud3rbx: cannot read selectorRateFile " + new File(file).getAbsolutePath() + ": " + e);
        }
        if (v == null) throw new IllegalArgumentException("bud3rbx needs -DselectorRate or -DselectorRateFile"
                + (file == null ? " (neither is set)" : " (no line rate=... in " + new File(file).getAbsolutePath() + ")"));
        double r = Double.parseDouble(v);
        if (!(r > 0)) throw new IllegalArgumentException("bud3rbx: selector rate " + v + " is not positive");
        return r;
    }

    /** Batches after which a query is issued: "every", "every:N" (every N-th batch and the last), "final". */
    static boolean[] schedule(String spec, int k) {
        boolean[] q = new boolean[k];
        if (spec.equals("final")) q[k - 1] = true;
        else if (spec.equals("every")) for (int b = 1; b < k; b++) q[b] = true;
        else if (spec.startsWith("every:")) {
            int step = Integer.parseInt(spec.substring(6));
            for (int b = step; b < k; b += step) q[b] = true;
            q[k - 1] = true;
        } else throw new IllegalArgumentException("unknown schedule " + spec);
        return q;
    }

    /** {missing, extra, utility mismatches, period mismatches} of {@code res} against the oracle. */
    static int[] diff(Map<String, long[]> res, Map<String, long[]> oracle) {
        Map<String, long[]> got = new HashMap<>();
        for (Map.Entry<String, long[]> e : res.entrySet()) got.put(SeqConverter.canonical(e.getKey()), e.getValue());
        int missing = 0, extra = 0, uErr = 0, pErr = 0;
        for (Map.Entry<String, long[]> e : oracle.entrySet()) {
            long[] g = got.get(e.getKey());
            if (g == null) { missing++; continue; }
            if (g[0] != e.getValue()[0]) uErr++;
            if (g.length > 1 && g[1] != e.getValue()[1]) pErr++;
        }
        for (String key : got.keySet()) if (!oracle.containsKey(key)) extra++;
        return new int[]{missing, extra, uErr, pErr};
    }

    private static void writeMeta(File dir, String[] args, String seqFile, String euiFile, int threads)
            throws Exception {
        StringBuilder props = new StringBuilder();
        for (String key : new String[]{"fault", "threads", "dold", "oracle", "limit", "out", "cell", "kind", "warmup", "warmrounds",
                "selectorRate", "selectorRateFile"})
            if (System.getProperty(key) != null) props.append("-D").append(key).append('=').append(System.getProperty(key)).append(' ');
        String src = "src/main/java/";
        StringBuilder sb = new StringBuilder("{\n");
        sb.append(kv("kind", System.getProperty("kind", "probe (development machine, feasibility only)"))).append(",\n");
        sb.append(kv("cell", System.getProperty("cell", ""))).append(",\n");
        sb.append(kv("command", ("java " + props + "test.QueryScheduleProbe " + String.join(" ", args)).trim())).append(",\n");
        sb.append(kv("git_commit", git("rev-parse", "HEAD"))).append(",\n");
        String dirty = git("status", "--porcelain", "--", "src");
        sb.append(kv("tree", dirty.isEmpty() ? "clean" : "MODIFIED (" + dirty.split("\n").length + " files)")).append(",\n");
        sb.append(kv("sha256_AlgoPRIncHUSP", sha(src + "algorithms/AlgoPRIncHUSP.java"))).append(",\n");
        sb.append(kv("sha256_AlgoParRemine", sha(src + "algorithms/AlgoParRemine.java"))).append(",\n");
        sb.append(kv("sha256_AlgoRHUSPMinerParallel", sha(src + "algorithms/AlgoRHUSPMinerParallel.java"))).append(",\n");
        sb.append(kv("sha256_QueryScheduleProbe", sha(src + "test/QueryScheduleProbe.java"))).append(",\n");
        sb.append(kv("sha256_HeavyBound", sha(src + "algorithms/HeavyBound.java"))).append(",\n");
        String rf = System.getProperty("selectorRateFile");
        if (rf != null && new File(rf).exists()) sb.append(kv("sha256_selectorRateFile", sha(rf))).append(",\n");
        sb.append(kv("sha256_seq", sha(seqFile))).append(",\n");
        sb.append(kv("sha256_eui", sha(euiFile))).append(",\n");
        sb.append(kv("java", System.getProperty("java.runtime.version") + " " + System.getProperty("java.vendor"))).append(",\n");
        sb.append(kv("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"))).append(",\n");
        sb.append(kv("threads", "" + threads)).append(",\n");
        sb.append(kv("max_heap_mb", "" + Runtime.getRuntime().maxMemory() / (1024 * 1024))).append(",\n");
        sb.append(kv("started", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(new Date()))).append("\n}\n");
        Files.write(new File(dir, "run_meta.json").toPath(), sb.toString().getBytes("UTF-8"));
    }

    private static String kv(String k, String v) {
        return "  \"" + k + "\": \"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String git(String... a) {
        try {
            String[] cmd = new String[a.length + 1];
            cmd[0] = "git";
            System.arraycopy(a, 0, cmd, 1, a.length);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (InputStream in = p.getInputStream()) {
                String out = new String(in.readAllBytes(), "UTF-8").trim();
                return p.waitFor() == 0 ? out : "unavailable";
            }
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private static String sha(String path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] h = md.digest(Files.readAllBytes(new File(path).toPath()));
        StringBuilder sb = new StringBuilder();
        for (byte b : h) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
