package test;

import algorithms.AlgoRHUSP;
import algorithms.AlgoRIncHUSP;

import java.util.*;

/**
 * Check of the PEU-seeded ablation of the RIncHusp baseline (AlgoRIncHUSP.peuSeedBound) against the faithful baseline, on
 * random small databases split into an initial part and two increments.
 *
 *   java -cp out test.PeuSeedVariantCheck [cases] [fault]
 *
 * Per case: (a) seeding with the PEU bound returns the same high-utility patterns as the paper's candidate condition, and its
 * semi-high patterns are a subset of the paper's, with equal utility, regularity and last sequence (the PEU bound is tighter, so it
 * generates fewer candidates); (b) after both increments, the answer of each variant is a subset of the exact answer (static
 * mining of the whole database at the final minUtility), with equal utility and regularity, and the PEU variant's answer is a subset
 * of the faithful one. At least one case must show a strict difference in (a), otherwise the flag would be shown to act on nothing.
 * Faults that must fail: "ignore" (the variant leaves the flag off), "invert" (the two seedings swapped), "spurious" (a pattern
 * outside the exact answer added to the variant's answer). Prints how many cases and values were compared. Exit 0 only on PASS.
 */
public class PeuSeedVariantCheck {
    public static void main(String[] a) {
        int cases = a.length > 0 ? Integer.parseInt(a[0]) : 300;
        String fault = a.length > 1 ? a[1] : "";
        Random rnd = new Random(20261202L);
        int seedStrict = 0, answerStrict = 0, violations = 0;
        long values = 0;
        for (int c = 0; c < cases; c++) {
            List<List<int[]>> db = randomDb(rnd);
            int n = db.size();
            List<List<int[]>> d0 = new ArrayList<>(db.subList(0, n / 2));
            List<List<int[]>> inc1 = new ArrayList<>(db.subList(n / 2, (3 * n) / 4));
            List<List<int[]>> inc2 = new ArrayList<>(db.subList((3 * n) / 4, n));
            double ratio = new double[]{0.1, 0.15, 0.2, 0.3}[rnd.nextInt(4)];
            double mu = new double[]{0.4, 0.6, 0.9}[rnd.nextInt(3)];
            int maxReg = 2 + rnd.nextInt(Math.max(1, n - 1));

            // (a) seeding of the static miner on the initial part
            long minUtil0 = (long) Math.ceil(ratio * total(d0));
            long below = (long) Math.ceil(mu * minUtil0);
            Map<String, long[]> paper = seed(d0, minUtil0, below, maxReg, !fault.equals("invert"));
            Map<String, long[]> peu = seed(d0, minUtil0, below, maxReg, fault.equals("invert") || fault.equals("ignore"));
            for (Map.Entry<String, long[]> e : peu.entrySet()) {
                long[] p = paper.get(e.getKey());
                values++;
                if (p == null || !Arrays.equals(Arrays.copyOf(p, 3), Arrays.copyOf(e.getValue(), 3))) {
                    violations++;
                    if (violations <= 5) System.out.println("  case " + c + ": PEU seed " + e.getKey() + " not in the paper seed with equal values");
                }
            }
            for (Map.Entry<String, long[]> e : paper.entrySet())
                if (e.getValue()[0] >= minUtil0) {
                    values++;
                    if (!peu.containsKey(e.getKey())) {
                        violations++;
                        if (violations <= 5) System.out.println("  case " + c + ": high-utility " + e.getKey() + " missing from the PEU seed");
                    }
                }
            if (paper.size() > peu.size()) seedStrict++;

            // (b) both baselines through two increments, against the exact answer on the whole database
            Map<String, long[]> ansPaper = run(d0, inc1, inc2, ratio, mu, maxReg, false);
            Map<String, long[]> ansPeu = run(d0, inc1, inc2, ratio, mu, maxReg, !fault.equals("ignore"));
            if (fault.equals("spurious")) ansPeu.put("<(999)>", new long[]{1L << 40, 1, 1});
            long minUtil = (long) Math.ceil(ratio * total(db));
            AlgoRHUSP exactMiner = new AlgoRHUSP();
            exactMiner.parallel = false;
            Map<String, long[]> exact = exactMiner.mine(db, minUtil, maxReg);
            for (Map<String, long[]> ans : Arrays.asList(ansPaper, ansPeu))
                for (Map.Entry<String, long[]> e : ans.entrySet()) {
                    long[] x = exact.get(e.getKey());
                    values++;
                    if (x == null || x[0] != e.getValue()[0] || x[1] != e.getValue()[1]) {
                        violations++;
                        if (violations <= 5) System.out.println("  case " + c + ": answer " + e.getKey() + " not in the exact answer with equal values");
                    }
                }
            for (String k : ansPeu.keySet()) {
                values++;
                if (!ansPaper.containsKey(k)) {
                    violations++;
                    if (violations <= 5) System.out.println("  case " + c + ": PEU-seeded answer " + k + " missing from the faithful answer");
                }
            }
            if (ansPaper.size() > ansPeu.size()) answerStrict++;
        }
        boolean acts = seedStrict > 0;
        System.out.printf("PEU-seeded variant check (fault %s): %d cases, %d values compared, %d violations; seeding differs in %d cases,"
                + " final answer differs in %d cases%n", fault.isEmpty() ? "none" : fault, cases, values, violations, seedStrict, answerStrict);
        if (!acts) System.out.println("  the PEU seeding never differed from the paper's: the flag acts on nothing");
        boolean pass = values > 0 && violations == 0 && acts;
        System.out.println(values == 0 ? "UNVERIFIED: nothing compared" : (pass ? "PASS" : "FAIL"));
        System.exit(pass ? 0 : 1);
    }

    static Map<String, long[]> seed(List<List<int[]>> d0, long minUtil, long below, int maxReg, boolean paperBound) {
        AlgoRHUSP m = new AlgoRHUSP();
        m.parallel = false;
        m.reportBelow = below;
        m.paperBound = paperBound;
        m.reportNonCandidates = false;                   // as AlgoRIncHUSP sets it for the ablation
        return new HashMap<>(m.mine(d0, minUtil, maxReg));
    }

    static Map<String, long[]> run(List<List<int[]>> d0, List<List<int[]>> i1, List<List<int[]>> i2, double ratio, double mu,
                                   int maxReg, boolean peuSeed) {
        AlgoRIncHUSP m = new AlgoRIncHUSP();
        m.bufferFactor = mu;
        m.peuSeedBound = peuSeed;
        m.setAbsoluteMaxReg(maxReg);
        m.initialBuild(new ArrayList<>(d0), ratio, 0.0);
        m.processBatch(new ArrayList<>(i1));
        m.processBatch(new ArrayList<>(i2));
        return new HashMap<>(m.getHighUtilityPatterns());
    }

    static long total(List<List<int[]>> db) {
        long t = 0;
        for (List<int[]> s : db) for (int[] ev : s) for (int k = 1; k < ev.length; k += 2) t += ev[k];
        return t;
    }

    static List<List<int[]>> randomDb(Random rnd) {
        int nseq = 6 + rnd.nextInt(7), nitems = 3 + rnd.nextInt(3);
        int[] eu = new int[nitems + 1];
        for (int i = 1; i <= nitems; i++) eu[i] = 1 + rnd.nextInt(6);
        List<List<int[]>> db = new ArrayList<>();
        for (int s = 0; s < nseq; s++) {
            List<int[]> seq = new ArrayList<>();
            int nev = 1 + rnd.nextInt(4);
            for (int e = 0; e < nev; e++) {
                TreeSet<Integer> its = new TreeSet<>();
                int k = 1 + rnd.nextInt(Math.min(3, nitems));
                while (its.size() < k) its.add(1 + rnd.nextInt(nitems));
                int[] ev = new int[2 * its.size()];
                int j = 0;
                for (int it : its) { ev[j++] = it; ev[j++] = (1 + rnd.nextInt(4)) * eu[it]; }
                seq.add(ev);
            }
            db.add(seq);
        }
        return db;
    }
}
