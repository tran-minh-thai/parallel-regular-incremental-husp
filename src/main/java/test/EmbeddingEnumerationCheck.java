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
 * Exit status is non-zero when any query disagrees, when no query was compared, or when no compared query had a
 * non-empty reference set.
 */
public class EmbeddingEnumerationCheck {

    public static void main(String[] args) throws Exception {
        int trials = args.length > 0 ? Integer.parseInt(args[0]) : 200;
        int threads = Integer.getInteger("threads", 2);
        AlgoPRIncHUSP.FAULT = Integer.getInteger("fault", 0);
        // bud3rbw needs the bound selector's output rate. The rate only decides whether an attempt is made, never what a
        // query returns; the campaigns pass 1e8, used here unless another value is given.
        if (System.getProperty("selectorRate") == null && System.getProperty("selectorRateFile") == null)
            System.setProperty("selectorRate", "1e8");
        String[] policies = System.getProperty("policies",
                "proposed,bud3rbw,bud3-c0,bud3-c0.001,bud3-c1").split(",");
        long dbs = 0, compared = 0, nonEmpty = 0, failing = 0, refPatterns = 0, multiItemPatterns = 0, sExtPatterns = 0;
        long sequences = 0, maxEvents = 0, maxItemsPerEvent = 0;
        Map<String, Integer> failsByPolicy = new TreeMap<>();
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
                dbs++;
                sequences += all.size();
                for (List<int[]> s : all) {
                    maxEvents = Math.max(maxEvents, s.size());
                    for (int[] e : s) maxItemsPerEvent = Math.max(maxItemsPerEvent, e.length / 2);
                }
                List<List<List<int[]>>> batches = ExpUtil.split(all, ExpConfig.fineRatios(k, 0.25));
                ExpConfig.absoluteMode = true;
                ExpConfig.absoluteB = absB;

                List<Map<String, Long>> perSeq = new ArrayList<>();
                for (List<int[]> s : all) perSeq.add(embeddingsOf(s));
                List<Map<String, long[]>> reference = new ArrayList<>();
                int prefixLen = 0;
                long prefixUtil = 0;
                for (List<List<int[]>> b : batches) {
                    for (List<int[]> s : b) prefixUtil += sequenceUtility(s);
                    prefixLen += b.size();
                    Map<String, long[]> ref = qualifying(perSeq, prefixLen, (long) Math.ceil(delta * prefixUtil), absB);
                    reference.add(ref);
                }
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
                            Map<String, long[]> res = new HashMap<>(mm.getHighUtilityPatterns());
                            int[] d = QueryScheduleProbe.diff(res, reference.get(b));
                            // diff() normalizes the miner's keys; two keys with one normal form would hide a pattern there
                            java.util.Set<String> normal = new java.util.HashSet<>();
                            for (String key : res.keySet()) normal.add(SeqConverter.canonical(key));
                            int merged = res.size() - normal.size();
                            compared++;
                            if (!reference.get(b).isEmpty()) nonEmpty++;
                            if (d[0] + d[1] + d[2] + d[3] + merged > 0) {
                                failing++;
                                failsByPolicy.merge(policy, 1, Integer::sum);
                                if (failing <= 5)
                                    System.out.printf("  FAIL family=%c seed=%d policy=%s batch=%d reference=%d missing=%d extra=%d"
                                                    + " utility-errors=%d period-errors=%d keys-with-one-normal-form=%d%n", family, seed,
                                            policy, b, reference.get(b).size(), d[0], d[1], d[2], d[3], merged);
                            }
                        }
                    } finally {
                        mm.close();
                    }
                }
            }
        }
        System.out.printf("fault=%d threads=%d databases=%d sequences=%d longest-sequence=%d events largest-event=%d items%n",
                AlgoPRIncHUSP.FAULT, threads, dbs, sequences, maxEvents, maxItemsPerEvent);
        System.out.printf("reference patterns at the last query=%d (with an itemset of 2+ items %d, with 2+ itemsets %d)%n",
                refPatterns, multiItemPatterns, sExtPatterns);
        System.out.printf("policies=%d compared-queries=%d with-non-empty-reference=%d failing=%d %s%n",
                policies.length, compared, nonEmpty, failing, failsByPolicy);
        System.out.println(compared == 0 || nonEmpty == 0 ? "UNVERIFIED" : (failing == 0 ? "PASS" : "FAIL"));
        if (compared == 0 || nonEmpty == 0 || failing > 0) System.exit(1);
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
