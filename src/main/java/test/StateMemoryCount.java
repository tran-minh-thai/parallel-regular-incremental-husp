package test;

import algorithms.AlgoPRIncHUSP;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Counts the state the tail-only regularity update keeps against the occurrence lists a list-based update keeps for the
 * same tracked set. Machine-independent: it counts stored values and never reads a clock or the heap.
 *
 * <pre>
 *   java -cp out test.StateMemoryCount &lt;out.tsv&gt; &lt;threads&gt; &lt;verifyTags|-&gt; &lt;k,k,...&gt; TAG [TAG ...]
 * </pre>
 *
 * For each dataset (declared delta and absolute bound from {@link DatasetCatalog}) and each batch count k, the data are
 * split as in the update-cost scenario ({@code fineRatios(k, 0.25)}) and P-RIncHUSP-rescan runs over the batches. After
 * seeding and after every batch, before any query, it records the tracked patterns |P|, the state values 3|P| (summed
 * utility, last occurrence, largest closed period) and the summed occurrence-list length S_occ that the rescan variant
 * holds for the same set (the two variants track the same set, checked by {@link RescanCheck}).
 *
 * <p>For the datasets in verifyTags, the occurrence count of every tracked pattern after the last batch is recomputed
 * from the definition by {@link BruteForce#occurrences}, which shares no matching code with the miner, and the sum must
 * equal S_occ. Exit status is non-zero on a mismatch, on an empty tracked set, or when a verification compared nothing.
 * {@code -Dfault=20} drops one new occurrence per pattern and batch, and must fail the verification.
 */
public class StateMemoryCount {

    public static void main(String[] a) throws Exception {
        Path out = Paths.get(a[0]);
        int threads = Integer.parseInt(a[1]);
        List<String> verify = a[2].equals("-") ? List.of() : List.of(a[2].split(","));
        String[] ks = a[3].split(",");
        AlgoPRIncHUSP.FAULT = Integer.getInteger("fault", 0);
        boolean failed = false;
        List<String> rows = new ArrayList<>();
        rows.add("dataset\tk\tbatch\tsequences\ttracked\twith_list\tocc_total\tstate_values\tocc_over_state\tocc_bytes_over_state_bytes");
        for (int t = 4; t < a.length; t++) {
            DatasetSpec spec = find(a[t]);
            List<List<int[]>> all = ExpUtil.loadAll(spec.seqFile, spec.euiFile);
            if (all.isEmpty()) throw new IllegalStateException(spec.seqFile + " holds no sequence the loader could read");
            ExpConfig.absoluteMode = true;
            ExpConfig.absoluteB = spec.absB;
            for (String kStr : ks) {
                int k = Integer.parseInt(kStr.trim());
                List<List<List<int[]>>> b = ExpUtil.split(all, ExpConfig.fineRatios(k, 0.25));
                AlgoPRIncHUSP m = ExpConfig.newProposedRescan(threads);
                try {
                    int totalN = 0;
                    for (List<List<int[]>> x : b) totalN += x.size();
                    m.hintTotalSequences(totalN);
                    m.initialBuild(b.get(0), spec.minUtilRatio, spec.maxRegRatio);
                    int n = b.get(0).size();
                    long[] st = m.occurrenceListStats();
                    rows.add(row(spec.tag, k, 0, n, st));
                    for (int i = 1; i < b.size(); i++) {
                        m.processBatch(b.get(i));
                        n += b.get(i).size();
                        st = m.occurrenceListStats();
                        rows.add(row(spec.tag, k, i, n, st));
                    }
                    if (st[0] == 0 || st[1] != st[0]) {
                        System.out.printf("FAIL %s k=%d: tracked %d, with a list %d%n", spec.tag, k, st[0], st[1]);
                        failed = true;
                    }
                    System.out.printf(Locale.ROOT, "%s k=%d: sequences %d, tracked %d, occurrence ids %d, state values %d, ratio %.3f%n",
                            spec.tag, k, n, st[0], st[2], 3 * st[0], st[0] == 0 ? 0.0 : st[2] / (3.0 * st[0]));
                    if (verify.contains(spec.tag)) {
                        Map<String, long[]> tracked = m.trackedState();
                        long brute = 0;
                        for (String key : tracked.keySet()) brute += BruteForce.occurrences(BruteForce.parse(key), all, n);
                        boolean ok = !tracked.isEmpty() && brute == st[2];
                        System.out.printf("  definition-level count over %d tracked patterns: %d against %d -> %s%n",
                                tracked.size(), brute, st[2], tracked.isEmpty() ? "UNVERIFIED (nothing compared)" : (ok ? "EQUAL" : "MISMATCH"));
                        if (!ok) failed = true;
                    }
                } finally {
                    m.close();
                }
            }
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
            for (String r : rows) w.print(r + "\n");
        }
        System.out.println(failed ? "FAIL" : "PASS");
        System.exit(failed ? 1 : 0);
    }

    private static String row(String tag, int k, int batch, int n, long[] st) {
        long state = 3 * st[0];
        return String.format(Locale.ROOT, "%s\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%.4f\t%.4f", tag, k, batch, n, st[0], st[1], st[2], state,
                state == 0 ? 0.0 : (double) st[2] / state,
                st[0] == 0 ? 0.0 : (4.0 * st[2]) / (16.0 * st[0]));   // 4-byte ids against long + two ints per pattern
    }

    private static DatasetSpec find(String tag) {
        for (DatasetSpec s : DatasetCatalog.officialSuite()) if (s.tag.equals(tag)) {
            if (!s.available) throw new IllegalStateException("dataset files for " + tag + " not found");
            if (s.absB <= 0) throw new IllegalStateException(tag + " has no declared absolute bound");
            return s;
        }
        throw new IllegalArgumentException(tag + " is not in the official suite, or its files are not found from "
                + System.getProperty("user.dir") + " (run from the repository root)");
    }
}
