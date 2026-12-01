package test;

import algorithms.AlgoPRIncHUSP;
import algorithms.QSeqDatabase;

import java.util.*;

/**
 * Check of the rescan ablation ({@link AlgoPRIncHUSP#rescanRegularity}): recomputing each pattern's regularity from its
 * full occurrence list must give the same state as the tail-only update.
 *
 *   java -cp out test.RescanCheck <seq> <eui> <delta> <absB> <threads> [fault]
 *
 * Both miners run on the fine batch schedule of scenario S5. After the last batch and before the query, every tracked
 * pattern's state (utility, last occurrence, largest inner period) is compared key by key; then the answers of the query
 * are compared. The fault argument sets {@link AlgoPRIncHUSP#FAULT} (20: a new occurrence dropped; 21: the seed lists
 * miss the first chunk) and must make the check fail. Prints the number of tracked patterns and of answers compared, and
 * how many of the compared tracked patterns occur in at least one batch after seeding (zero would leave the rescan path
 * unexercised, and is reported as unverified). Exit 0 only when equal over a non-empty comparison.
 */
public class RescanCheck {
    public static void main(String[] a) throws Exception {
        String seq = a[0], eui = a[1];
        double delta = Double.parseDouble(a[2]);
        int absB = Integer.parseInt(a[3]), threads = Integer.parseInt(a[4]);
        int fault = a.length > 5 ? Integer.parseInt(a[5]) : 0;

        List<List<int[]>> all = ExpUtil.loadAll(seq, eui);
        List<List<List<int[]>>> b = ExpUtil.split(all, ExpConfig.SCEN_FINE);
        ExpConfig.absoluteMode = true;
        ExpConfig.absoluteB = absB;

        AlgoPRIncHUSP.FAULT = 0;
        Object[] tail = run(ExpConfig.newProposed(threads), b, delta);
        AlgoPRIncHUSP.FAULT = fault;
        Object[] resc = run(ExpConfig.newProposedRescan(threads), b, delta);
        AlgoPRIncHUSP.FAULT = 0;

        @SuppressWarnings("unchecked") Map<String, long[]> st0 = (Map<String, long[]>) tail[0], st1 = (Map<String, long[]>) resc[0];
        @SuppressWarnings("unchecked") Map<String, long[]> an0 = (Map<String, long[]>) tail[1], an1 = (Map<String, long[]>) resc[1];
        @SuppressWarnings("unchecked") Map<String, long[]> seed0 = (Map<String, long[]>) tail[2];
        int same = 0, diff = 0, moved = 0;
        for (Map.Entry<String, long[]> e : st0.entrySet()) {
            long[] v = st1.get(e.getKey());
            if (v != null && Arrays.equals(v, e.getValue())) same++; else diff++;
            long[] s0 = seed0.get(e.getKey());
            if (s0 != null && s0[1] != e.getValue()[1]) moved++;      // last occurrence advanced after seeding
        }
        int extra = 0;
        for (String k : st1.keySet()) if (!st0.containsKey(k)) extra++;
        int ans = 0, ansDiff = 0;
        for (Map.Entry<String, long[]> e : an0.entrySet()) {
            long[] v = an1.get(e.getKey());
            if (v != null && Arrays.equals(v, e.getValue())) ans++; else ansDiff++;
        }
        for (String k : an1.keySet()) if (!an0.containsKey(k)) ansDiff++;
        System.out.printf("rescan check %s (fault %d): tracked %d (tail-only) vs %d (rescan); equal %d, differing %d, extra %d;"
                        + " occurring after seeding %d; answers %d vs %d, equal %d, differing %d%n", ExpUtil.datasetTag(seq), fault,
                st0.size(), st1.size(), same, diff, extra, moved, an0.size(), an1.size(), ans, ansDiff);
        boolean ok = !st0.isEmpty() && moved > 0 && diff == 0 && extra == 0 && ansDiff == 0 && st0.size() == st1.size();
        System.out.println(st0.isEmpty() || moved == 0 ? "UNVERIFIED: nothing to compare on the rescan path" : (ok ? "PASS" : "FAIL"));
        System.exit(ok ? 0 : 1);
    }

    /** {tracked state after the last batch, answers of the query, tracked state right after seeding}. */
    static Object[] run(AlgoPRIncHUSP m, List<List<List<int[]>>> b, double delta) {
        try {
            int totalN = 0;
            for (List<List<int[]>> x : b) totalN += x.size();
            m.hintTotalSequences(totalN);
            m.initialBuild(b.get(0), delta, 0.06);
            Map<String, long[]> seed = m.trackedState();
            for (int i = 1; i < b.size(); i++) m.processBatch(b.get(i));
            Map<String, long[]> st = m.trackedState();
            Map<String, long[]> ans = new HashMap<>(m.getHighUtilityPatterns());
            return new Object[]{st, ans, seed};
        } finally {
            m.close();
        }
    }
}
