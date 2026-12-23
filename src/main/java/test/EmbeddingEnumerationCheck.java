package test;

import algorithms.AlgoPRIncHUSP;
import algorithms.IncrementalHUSPMiner;
import algorithms.SeqConverter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Exactness of every query against a brute-force embedding enumerator on many tiny random databases.
 *
 * <p>The reference shares no code with any miner: no projection, no dynamic program, no dominance rule, no upper bound and
 * no pattern parser. For each sequence it lists every embedding directly (each choice of increasing events and of a
 * non-empty item subset of each chosen event), and keeps, per pattern, the largest summed utility. The utility of a
 * pattern on a prefix is the sum over its sequences; its maximum period is taken from its full list of occurrences with
 * virtual boundaries 0 and N+1. A pattern qualifies when its utility reaches ceil(delta * U(prefix)) and its maximum period
 * is at most the absolute bound. Every query of every policy is compared with this set: missing and extra patterns,
 * utility and maximum period of each common pattern. The only code shared with the miner side is the pattern-key normal form
 * ({@link SeqConverter#canonical(String)}, sorting the items of each itemset), the data generator and the batch split; two
 * keys of one answer with the same normal form count as a failure, so the normal form cannot merge a wrong pattern away.
 *
 * <pre>
 *   java -cp out test.EmbeddingEnumerationCheck 500            # 500 databases per family
 *   java -Dfault=23 -cp out test.EmbeddingEnumerationCheck 500 # must report failures
 * </pre>
 * Two families: A as in {@link QueryScheduleStress} (1-5 events of 1-3 items, 4-8 items in all), B with longer sequences
 * over fewer items (1-7 events of 1-2 items, 3-5 items in all), so one item recurs in many events and the frontier holds
 * several end positions. The policy "proposed" is the configuration of the timed experiments (no query budget);
 * "bud3rbw" is the query policy of the query experiment; bud3 with budget factors 0, 0.001 and 1 drives the abort and
 * fallback paths. Other policies of {@link QueryScheduleStress} can be named with -Dpolicies=...
 *
 * <p>Family C (part "edge") is aimed at the discovery threshold: 20-40 sequences, the last eight arriving one per batch, a
 * query right after seeding and after every batch, the configuration of the timed experiments at six values of the seed
 * factor lambda, 0.4 to 3, plus bud3rbw; and two hand-made cases (C1: a batch whose utility is one unit; C2: a pattern that
 * qualifies in the old part, was not seeded and never occurs in the increment). Queries with threshold exactly 1 and queries
 * whose seed threshold exceeds the current one are counted from the definitions. The threshold each query reports is compared
 * with the one computed here.
 *
 * <p>Both parts count how often the cases that are easy to get wrong occur, always from the reference and never from a miner:
 * a seeded, qualifying pattern whose merge in a batch bridges at least one chunk without an occurrence, and a pattern of
 * sufficient utility whose maximum period equals the bound (must be returned) or the bound plus one (must not be).
 * Exit status is non-zero when any query disagrees, when a part compared no query or no query with a non-empty
 * reference set, or when one of those counts is zero.
 */
public class EmbeddingEnumerationCheck {

    public static void main(String[] args) {
        int trials = args.length > 0 ? Integer.parseInt(args[0]) : 200;
        int threads = Integer.getInteger("threads", 2);
        AlgoPRIncHUSP.FAULT = Integer.getInteger("fault", 0);
        // bud3rbw needs the bound selector's output rate. The rate only decides whether an attempt is made, never what a
        // query returns; the campaigns pass 1e8, used here unless another value is given.
        if (System.getProperty("selectorRate") == null && System.getProperty("selectorRateFile") == null)
            System.setProperty("selectorRate", "1e8");
        String[] policies = System.getProperty("policies",
                "proposed,bud3rbw,bud3-c0,bud3-c0.001,bud3-c1").split(",");
        String part = System.getProperty("part", "all");
        boolean ok = true;
        if (!part.equals("edge")) ok &= randomFamilies(trials, threads, policies);
        if (!part.equals("random")) ok &= edgeFamily(trials, threads);
        System.out.println(ok ? "PASS" : "FAIL");
        if (!ok) System.exit(1);
    }

    /** Counts of one part of the check. */
    private static final class Tally {
        long dbs, sequences, maxEvents, maxItemsPerEvent, compared, nonEmpty, failing, printed;
        long bridged, bridgedBatches, atBound, aboveBound;
        long tauOne, noThreshold, thresholdsCompared, thresholdsWrong;
        final Map<String, Integer> failsByPolicy = new TreeMap<>();

        void describe(List<List<int[]>> all) {
            dbs++;
            sequences += all.size();
            for (List<int[]> s : all) {
                maxEvents = Math.max(maxEvents, s.size());
                for (int[] e : s) maxItemsPerEvent = Math.max(maxItemsPerEvent, e.length / 2);
            }
        }

        /** Query {@code mm} and compare the answer with the reference; an exception counts as a failing query. */
        void compare(IncrementalHUSPMiner mm, Map<String, long[]> ref, String policy, String where) {
            compared++;
            if (!ref.isEmpty()) nonEmpty++;
            String problem = null;
            try {
                Map<String, long[]> res = new HashMap<>(mm.getHighUtilityPatterns());
                int[] d = QueryScheduleProbe.diff(res, ref);
                // diff() normalizes the miner's keys; two keys with one normal form would hide a pattern there
                java.util.Set<String> normal = new java.util.HashSet<>();
                for (String key : res.keySet()) normal.add(SeqConverter.canonical(key));
                int merged = res.size() - normal.size();
                if (d[0] + d[1] + d[2] + d[3] + merged > 0)
                    problem = String.format("missing=%d extra=%d utility-errors=%d period-errors=%d keys-with-one-normal-form=%d",
                            d[0], d[1], d[2], d[3], merged);
            } catch (RuntimeException e) {
                problem = "exception " + e;
            }
            if (problem == null) return;
            failing++;
            failsByPolicy.merge(policy, 1, Integer::sum);
            if (printed++ < 5) System.out.printf("  FAIL %s policy=%s reference=%d %s%n", where, policy, ref.size(), problem);
        }

        boolean report(String name, int policies, int threads) {
            System.out.printf("part=%s fault=%d threads=%d databases=%d sequences=%d longest-sequence=%d events largest-event=%d items%n",
                    name, AlgoPRIncHUSP.FAULT, threads, dbs, sequences, maxEvents, maxItemsPerEvent);
            System.out.printf("part=%s policies=%d compared-queries=%d with-non-empty-reference=%d failing=%d %s%n",
                    name, policies, compared, nonEmpty, failing, failsByPolicy);
            System.out.printf("part=%s bridged-empty-chunks=%d in-batches=%d at-bound=%d one-above-bound=%d%n",
                    name, bridged, bridgedBatches, atBound, aboveBound);
            // one-sequence batches have a single chunk, so the edge part cannot bridge any
            return compared > 0 && nonEmpty > 0 && failing == 0 && atBound > 0 && aboveBound > 0 && (bridged > 0 || name.equals("edge"));
        }
    }

    private static boolean randomFamilies(int trials, int threads, String[] policies) {
        Tally c = new Tally();
        long refPatterns = 0, multiItemPatterns = 0, sExtPatterns = 0;
        for (char family : new char[]{'A', 'B'}) {
            for (int seed = 1; seed <= trials; seed++) {
                Random r = new Random(family == 'A' ? seed : 1_000_000 + seed);
                int n = 20 + r.nextInt(41);                      // 20..60 sequences
                List<List<int[]>> all = family == 'A'
                        ? QueryScheduleStress.randomDb(r, n, 4 + r.nextInt(5))
                        : randomDb(r, n, 3 + r.nextInt(3), 7, 2);
                double delta = 0.02 + 0.08 * r.nextDouble();
                int absB = 3 + r.nextInt(10);
                int k = 3 + r.nextInt(6);
                c.describe(all);
                List<List<List<int[]>>> batches = ExpUtil.split(all, ExpConfig.fineRatios(k, 0.25));
                ExpConfig.absoluteMode = true;
                ExpConfig.absoluteB = absB;

                List<Map<String, Long>> perSeq = new ArrayList<>();
                for (List<int[]> s : all) perSeq.add(embeddingsOf(s));
                List<Map<String, long[]>> reference = references(perSeq, all, batches, delta, absB);
                countCases(c, perSeq, all, batches, delta, absB, threads);
                for (String key : reference.get(reference.size() - 1).keySet()) {
                    refPatterns++;
                    if (key.contains(" ")) multiItemPatterns++;
                    if (key.contains(")(")) sExtPatterns++;
                }
                for (String policy : policies) {
                    IncrementalHUSPMiner mm = policy.equals("proposed") ? ExpConfig.newProposed(threads)
                            : QueryScheduleProbe.build(policy, threads, absB);
                    try {
                        mm.initialBuild(batches.get(0), delta, 0.0);
                        for (int b = 1; b < batches.size(); b++) {
                            mm.processBatch(batches.get(b));
                            c.compare(mm, reference.get(b), policy, "family=" + family + " seed=" + seed + " batch=" + b);
                        }
                    } finally {
                        mm.close();
                    }
                }
            }
        }
        System.out.printf("reference patterns at the last query=%d (with an itemset of 2+ items %d, with 2+ itemsets %d)%n",
                refPatterns, multiItemPatterns, sExtPatterns);
        return c.report("random", policies.length, threads);
    }

    static final double[] LAMBDAS = {0.4, 0.7, 1.0, 1.5, 2.0, 3.0};

    private static boolean edgeFamily(int trials, int threads) {
        Tally c = new Tally();
        // C1: with lambda = 1 the last batch raises U from 91 to 92, and minUtil from 9.1 to 9.2, both rounded up to 10.
        edgeCase(c, "C1", 0.1, 100, threads, List.of(single(1, 9), single(2, 30), single(3, 30), single(4, 22)), List.of(single(1, 1)));
        // C2: with lambda = 3 the seed threshold is 30 and minUtil after the batch is 15; item 1 (utility 20) is never seeded.
        edgeCase(c, "C2", 0.1, 100, threads, List.of(single(1, 20), single(2, 40), single(3, 40)), List.of(single(4, 50)));
        for (int seed = 1; seed <= trials; seed++) {
            Random r = new Random(5_000_000 + seed);
            int n = 20 + r.nextInt(21);                          // 20..40 sequences
            List<List<int[]>> db = randomDb(r, n, 3 + r.nextInt(3), 4, 2);
            double delta = 0.02 + 0.08 * r.nextDouble();
            edgeCase(c, "seed=" + seed, delta, 3 + r.nextInt(10), threads, db.subList(0, n - 8), db.subList(n - 8, n));
        }
        boolean ok = c.report("edge", LAMBDAS.length + 1, threads);
        System.out.printf("part=edge threshold-one=%d no-positive-threshold=%d thresholds-compared=%d thresholds-wrong=%d%n",
                c.tauOne, c.noThreshold, c.thresholdsCompared, c.thresholdsWrong);
        return ok && c.tauOne > 0 && c.noThreshold > 0 && c.thresholdsCompared > 0 && c.thresholdsWrong == 0;
    }

    private static List<int[]> single(int item, int utility) { return List.of(new int[]{item, utility}); }

    /** The old part, then one batch per later sequence, a query after seeding and after every batch, for every lambda and bud3rbw. */
    private static void edgeCase(Tally c, String name, double delta, int absB, int threads, List<List<int[]>> old, List<List<int[]>> later) {
        List<List<int[]>> all = new ArrayList<>(old);
        all.addAll(later);
        c.describe(all);
        List<List<List<int[]>>> batches = new ArrayList<>();
        batches.add(new ArrayList<>(old));
        for (List<int[]> s : later) batches.add(new ArrayList<>(List.of(s)));
        ExpConfig.absoluteMode = true;
        ExpConfig.absoluteB = absB;
        List<Map<String, Long>> perSeq = new ArrayList<>();
        for (List<int[]> s : all) perSeq.add(embeddingsOf(s));
        List<Map<String, long[]>> reference = references(perSeq, all, batches, delta, absB);
        countCases(c, perSeq, all, batches, delta, absB, threads);
        for (int v = 0; v <= LAMBDAS.length; v++) {
            boolean policy = v == LAMBDAS.length;
            double lambda = policy ? 1.0 : LAMBDAS[v];
            String label = policy ? "bud3rbw" : "lambda=" + lambda;
            IncrementalHUSPMiner mm = policy ? QueryScheduleProbe.build("bud3rbw", threads, absB)
                    : lambda == 1.0 ? ExpConfig.newProposed(threads) : ExpConfig.newProposedMu(threads, lambda);
            try {
                mm.initialBuild(batches.get(0), delta, 0.0);
                long util = 0, seedThreshold = 0;
                for (int b = 0; b < batches.size(); b++) {
                    for (List<int[]> s : batches.get(b)) util += sequenceUtility(s);
                    long minUtil = (long) Math.ceil(delta * util);
                    if (b == 0) seedThreshold = (long) Math.ceil(lambda * minUtil);
                    else mm.processBatch(batches.get(b));
                    c.compare(mm, reference.get(b), label, name + " batch=" + b);
                    if (policy) continue;                                     // its anchor moves
                    long tau = minUtil - seedThreshold + 1;
                    if (tau == 1) c.tauOne++;
                    if (tau < 1) c.noThreshold++;
                    if (b == 0 && tau >= 1) continue;                         // no window yet: nothing to mine, no threshold used
                    c.thresholdsCompared++;
                    if (((AlgoPRIncHUSP) mm).lastQueryThreshold != tau) c.thresholdsWrong++;
                }
            } finally {
                mm.close();
            }
        }
    }

    /** The qualifying patterns after every batch, by definition. */
    private static List<Map<String, long[]>> references(List<Map<String, Long>> perSeq, List<List<int[]>> all,
                                                        List<List<List<int[]>>> batches, double delta, int absB) {
        List<Map<String, long[]>> out = new ArrayList<>();
        int n = 0;
        long util = 0;
        for (List<List<int[]>> b : batches) {
            for (List<int[]> s : b) util += sequenceUtility(s);
            n += b.size();
            out.add(qualifying(perSeq, n, (long) Math.ceil(delta * util), absB));
        }
        return out;
    }

    /**
     * Count, over all batches after the old part, the (pattern, batch) pairs of the cases named in the class comment. The chunk
     * boundaries are those of the maintenance traversal: min(batch size, 4 * threads) chunks of nearly equal size (its memory
     * cap on the number of chunks needs far more patterns than these databases have). Bridged pairs are counted for patterns
     * that qualify after the batch and were seeded at lambda = 1, so the merge that bridges the chunks decides their answer.
     */
    private static void countCases(Tally c, List<Map<String, Long>> perSeq, List<List<int[]>> all, List<List<List<int[]>>> batches,
                                   double delta, int absB, int threads) {
        Map<String, List<Integer>> occurrences = new HashMap<>();
        for (int s = 0; s < perSeq.size(); s++)
            for (String key : perSeq.get(s).keySet()) occurrences.computeIfAbsent(key, x -> new ArrayList<>()).add(s);
        int hi = 0;
        long util = 0, seedMinUtil = 0;
        for (int b = 0; b < batches.size(); b++) {
            int lo = hi;
            for (List<int[]> s : batches.get(b)) util += sequenceUtility(s);
            hi += batches.get(b).size();
            long minUtil = (long) Math.ceil(delta * util);
            if (b == 0) { seedMinUtil = minUtil; continue; }
            int size = hi - lo, chunks = Math.min(size, 4 * threads), oldSize = batches.get(0).size();
            boolean any = false;
            for (Map.Entry<String, List<Integer>> e : occurrences.entrySet()) {
                long u = 0, uOld = 0;
                int prev = -1, maxPer = 0, prevChunk = -1;                    // -1: the last occurrence precedes the batch
                boolean bridges = false;
                for (int s : e.getValue()) {
                    if (s >= hi) break;
                    long x = perSeq.get(s).get(e.getKey());
                    u += x;
                    if (s < oldSize) uOld += x;
                    maxPer = Math.max(maxPer, s - prev);
                    prev = s;
                    if (s < lo) continue;
                    int chunk = 0;
                    while (s >= lo + (int) ((long) size * (chunk + 1) / chunks)) chunk++;
                    if (prevChunk >= 0 && chunk - prevChunk >= 2) bridges = true;
                    prevChunk = chunk;
                }
                if (prev < 0 || u < minUtil) continue;
                maxPer = Math.max(maxPer, hi - prev);
                if (maxPer == absB) c.atBound++;
                if (maxPer == absB + 1) c.aboveBound++;
                if (bridges && maxPer <= absB && uOld >= seedMinUtil) { c.bridged++; any = true; }
            }
            if (any) c.bridgedBatches++;
        }
    }

    /** Random database: 1..maxEvents events of 1..maxItems distinct items over an alphabet of the given size, utilities 1..6. */
    static List<List<int[]>> randomDb(Random r, int n, int alphabet, int maxEvents, int maxItems) {
        List<List<int[]>> db = new ArrayList<>();
        for (int s = 0; s < n; s++) {
            int len = 1 + r.nextInt(maxEvents);
            List<int[]> seq = new ArrayList<>();
            for (int e = 0; e < len; e++) {
                int size = 1 + r.nextInt(maxItems);
                java.util.TreeSet<Integer> items = new java.util.TreeSet<>();
                while (items.size() < Math.min(size, alphabet)) items.add(1 + r.nextInt(alphabet));
                int[] ev = new int[items.size() * 2];
                int i = 0;
                for (int it : items) { ev[i++] = it; ev[i++] = 1 + r.nextInt(6); }
                seq.add(ev);
            }
            db.add(seq);
        }
        return db;
    }

    /** Every pattern embedded in {@code seq} with its largest embedding utility, by listing all embeddings. */
    static Map<String, Long> embeddingsOf(List<int[]> seq) {
        Map<String, Long> out = new HashMap<>();
        extend(seq, 0, "", 0, out);
        return out;
    }

    private static void extend(List<int[]> seq, int from, String prefix, long util, Map<String, Long> out) {
        for (int e = from; e < seq.size(); e++) {
            int[] ev = seq.get(e);
            int m = ev.length / 2;
            for (int mask = 1; mask < (1 << m); mask++) {
                StringBuilder set = new StringBuilder("(");
                long u = util;
                List<Integer> chosen = new ArrayList<>();
                for (int j = 0; j < m; j++) if ((mask & (1 << j)) != 0) { chosen.add(ev[2 * j]); u += ev[2 * j + 1]; }
                chosen.sort(null);
                for (int c = 0; c < chosen.size(); c++) { if (c > 0) set.append(' '); set.append(chosen.get(c)); }
                String key = prefix + set.append(')');
                out.merge("<" + key + ">", u, Math::max);
                extend(seq, e + 1, key, u, out);
            }
        }
    }

    static long sequenceUtility(List<int[]> seq) {
        long u = 0;
        for (int[] ev : seq) for (int j = 1; j < ev.length; j += 2) u += ev[j];
        return u;
    }

    /** Patterns of the first {@code n} sequences with utility at least minUtil and maximum period at most absB: {utility, maxPer}. */
    static Map<String, long[]> qualifying(List<Map<String, Long>> perSeq, int n, long minUtil, int absB) {
        Map<String, long[]> acc = new HashMap<>();                    // utility, previous occurrence (1-based), max period
        for (int s = 0; s < n; s++)
            for (Map.Entry<String, Long> e : perSeq.get(s).entrySet()) {
                long[] a = acc.computeIfAbsent(e.getKey(), x -> new long[3]);
                a[0] += e.getValue();
                a[2] = Math.max(a[2], (s + 1) - a[1]);
                a[1] = s + 1;
            }
        Map<String, long[]> out = new HashMap<>();
        for (Map.Entry<String, long[]> e : acc.entrySet()) {
            long[] a = e.getValue();
            long maxPer = Math.max(a[2], (n + 1) - a[1]);
            if (a[0] >= minUtil && maxPer <= absB) out.put(SeqConverter.canonical(e.getKey()), new long[]{a[0], maxPer});
        }
        return out;
    }
}
