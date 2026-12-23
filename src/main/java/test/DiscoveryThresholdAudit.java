package test;

import algorithms.AlgoPRIncHUSP;
import algorithms.AlgoRHUSPMinerParallel;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which suite cells of the proposed miner do different work under the integer discovery threshold than under the looser
 * threshold they were measured with. Machine-independent counts only: no time, no memory.
 *
 * <pre>
 *   java -Xmx24g -Xss4m -Ddatasets=datasets -cp out test.DiscoveryThresholdAudit out.csv SIGN 0.005 0.03 21 false 10
 *        arguments: output csv, data set, delta, declared rho, declared B, scalability-only, threads [, extra]
 * </pre>
 * Every cell of scenarios S1, S2, S4 to S11, S8R and SMU whose miner has a discovery phase is reduced to what the discovery
 * depends on: the split (sizes of all batches), delta, B, the seed factor lambda and the regularity flag of the ablation.
 * Threads and the maintenance strategy change none of the counts, so cells that agree on the rest are run once. Each run
 * seeds, applies every batch and queries once, as the suite does, with integerDiscoveryThreshold off ("old") and on ("new").
 * {@code -Dskip=S4:B-Increasing} leaves a cell out and says so: on C8T1S5I8N5K that cell runs out of a 32 GB heap while seeding,
 * so the campaign has no measurement of it.
 * {@code extra} sets AlgoPRIncHUSP.FAULT for the new runs only (1 raises their threshold by one more unit), so the audit can be
 * shown to notice a difference.
 */
public final class DiscoveryThresholdAudit {
    private DiscoveryThresholdAudit() {}

    private static List<List<int[]>> all;
    private static int threads;
    private static String dataset, out;
    private static double delta, rho;
    private static int declaredB, fault;
    private static final Map<String, String[]> done = new LinkedHashMap<>();

    static final String HEADER = "dataset,scenario,label,lambda,reg_flag,delta,abs_b,batches,old_part,threshold,"
            + "seed_nodes,discovery_nodes,candidates,fresh,gap_rejected,tracked_seed,tracked,answers,fallbacks,mode\n";

    public static void main(String[] a) throws IOException {
        out = a[0];
        dataset = a[1];
        delta = Double.parseDouble(a[2]);
        rho = Double.parseDouble(a[3]);
        declaredB = Integer.parseInt(a[4]);
        boolean scalabilityOnly = Boolean.parseBoolean(a[5]);
        threads = Integer.parseInt(a[6]);
        fault = a.length > 7 ? Integer.parseInt(a[7]) : 0;
        ExpConfig.absoluteMode = true;
        String dir = System.getProperty("datasets", "datasets") + "/";        // must be the release the suite was measured on
        all = ExpUtil.loadAll(dir + dataset + "_seq.txt", dir + dataset + "_eui.txt");
        System.out.println(dataset + ": " + all.size() + " sequences, total utility " + ExpUtil.totalUtil(all) + ", from " + System.getProperty("datasets", "datasets").replace(System.getProperty("user.home"), "~"));
        try (BufferedWriter w = new BufferedWriter(new FileWriter(new File(out)))) {
            w.write(HEADER);
            cell(w, "S1", "A-Uniform", ExpConfig.SCEN_A, delta, 1, 1.0, true);
            if (scalabilityOnly) return;
            cell(w, "S2", "A-Uniform", ExpConfig.SCEN_A, delta, 1, 1.0, true);
            for (int k : ExpConfig.S11_BATCH_COUNTS) cell(w, "S11", "B=" + k, ExpConfig.fineRatios(k, 0.25), delta, 1, 1.0, true);
            for (int i = 0; i < ExpConfig.DIST_NAMES.length; i++)
                cell(w, "S4", ExpConfig.DIST_NAMES[i], ExpConfig.DIST_RATIOS[i], delta, 1, 1.0, true);
            cell(w, "S5", "F-Fine16", ExpConfig.SCEN_FINE, delta, 1, 1.0, true);
            for (double m : ExpConfig.S6_DELTA_MULT)
                cell(w, "S6", String.format(java.util.Locale.ROOT, "d=%.4f", delta * m), ExpConfig.SCEN_A, delta * m, 1, 1.0, true);
            for (double m : ExpConfig.S7_RHO_MULT)
                cell(w, "S7", String.format(java.util.Locale.ROOT, "r=%.4f", rho * m), ExpConfig.SCEN_A, delta, m, 1.0, true);
            for (int k : ExpConfig.S8_BATCH_COUNTS) {
                cell(w, "S8", "B=" + k, ExpConfig.fineRatios(k, 0.25), delta, 1, 1.0, true);
                cell(w, "S8R", "B=" + k, ExpConfig.fineRatios(k, 0.25), delta, 1, 1.0, true);
            }
            cell(w, "SMU", "k=16", ExpConfig.fineRatios(16, 0.25), delta, 1, 1.0, true);
            for (double mu : ExpConfig.S9_MUS)
                cell(w, "S9", String.format(java.util.Locale.ROOT, "mu=%.1f", mu), ExpConfig.SCEN_A, delta, 1, mu, true);
            cell(w, "S10", "disc-only", ExpConfig.SCEN_A, delta, 1, 1.0, false);
            cell(w, "S10", "both-EXACT", ExpConfig.SCEN_A, delta, 1, 1.0, true);
        }
        System.out.println(dataset + ": " + done.size() / 2 + " distinct configurations run");
    }

    private static void cell(BufferedWriter w, String scenario, String label, double[] ratios, double d, double rhoMult,
                             double lambda, boolean regFlag) throws IOException {
        List<List<List<int[]>>> b = ExpUtil.split(all, ratios);
        double r = rho * rhoMult;
        int absB = Math.max(1, (int) (declaredB * (r / rho)));                // the suite's scaling of the declared bound
        if (("," + System.getProperty("skip", "") + ",").contains("," + scenario + ":" + label + ",")) {
            System.out.println("SKIPPED on request: " + dataset + " " + scenario + " " + label);
            return;
        }
        for (String mode : new String[]{"old", "new"}) {
            // the discovery window is everything after the old part, whatever the batches in between
            String key = b.get(0).size() + "|" + d + "|" + absB + "|" + lambda + "|" + regFlag + "|" + mode;
            String[] res = done.get(key);
            if (res == null) {
                res = run(b, d, r, absB, lambda, regFlag, mode.equals("new"));
                done.put(key, res);
            }
            w.write(String.join(",", dataset, scenario, label, "" + lambda, "" + regFlag, "" + d, "" + absB, "" + b.size(),
                    "" + b.get(0).size(), String.join(",", res), mode) + "\n");
            w.flush();
        }
    }

    private static String[] run(List<List<List<int[]>>> b, double d, double r, int absB, double lambda, boolean regFlag, boolean integer) {
        ExpConfig.absoluteB = absB;
        AlgoPRIncHUSP m = regFlag && lambda == 1.0 ? ExpConfig.newProposed(threads)
                : regFlag ? ExpConfig.newProposedMu(threads, lambda) : ExpConfig.newProposedAblation(threads, false, true, lambda);
        m.integerDiscoveryThreshold = integer;
        AlgoPRIncHUSP.FAULT = integer ? fault : 0;
        try {
            m.hintTotalSequences(all.size());
            long n0 = AlgoRHUSPMinerParallel.NODES_TOTAL.get();
            m.initialBuild(b.get(0), d, r);
            long n1 = AlgoRHUSPMinerParallel.NODES_TOTAL.get();
            int trackedSeed = m.trackedCount();
            for (int i = 1; i < b.size(); i++) m.processBatch(b.get(i));
            int answers = m.getHighUtilityPatterns().size();
            long n2 = AlgoRHUSPMinerParallel.NODES_TOTAL.get();
            return new String[]{"" + m.lastQueryThreshold, "" + (n1 - n0), "" + (n2 - n1), "" + m.lastQueryCandidates,
                    "" + m.lastQueryFresh, "" + m.lastQueryGapRejected, "" + trackedSeed, "" + m.trackedCount(), "" + answers,
                    "" + m.thresholdFallbacks};
        } catch (RuntimeException | OutOfMemoryError e) {
            Throwable c = e;
            while (c.getCause() != null) c = c.getCause();
            String s = c.getClass().getSimpleName();
            return new String[]{s, s, s, s, s, s, s, s, s, "" + m.thresholdFallbacks};
        } finally {
            m.close();
        }
    }
}
