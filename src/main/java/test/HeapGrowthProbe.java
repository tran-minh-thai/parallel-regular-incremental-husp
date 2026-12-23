package test;

import algorithms.AlgoPRIncHUSP;
import algorithms.IncrementalHUSPMiner;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JVM heap of ONE method while the database grows: one line per batch, a query after every batch.
 *
 * <pre>
 *   java -Xmx32g -Xss4m -Dthreads=16 -DselectorRate=1e8 -cp out test.HeapGrowthProbe \
 *        datasets/FIFA_seq.txt datasets/FIFA_eui.txt 0.04 6135 21 0.5 bud3rbw
 *        arguments: sequence file, utility file, delta, B, batches, share of the old part, policy of QueryScheduleProbe
 * </pre>
 * One method per JVM: a method that ran earlier in the same JVM would leave garbage in the peak of the next one. The heap is
 * {@code totalMemory() - freeMemory()}, the quantity of {@link PeakMemoryMeter}; it is the heap of the JVM, not the resident
 * set of the process. Columns, in MB:
 * <ul>
 *   <li>{@code update_peak}, {@code query_peak}: highest level while the batch was applied and while the query was answered,
 *       garbage not yet collected included, so they depend on the maximum heap size;</li>
 *   <li>{@code live}: level after a collection requested between batches, outside both peaks;</li>
 *   <li>{@code input}: the sequences received so far, as the harness holds them (array payloads, headers and references). The
 *       harness keeps the whole file loaded from the start, so {@code live} contains all of it at every batch;</li>
 *   <li>{@code state}: {@code live} minus the level before the method was built: what the method itself holds, its own copy of
 *       the data included;</li>
 *   <li>{@code copy}: the method's own flat copy of the sequences received so far (0 for a method that keeps references).</li>
 * </ul>
 * {@code input + state} is therefore the live heap of a program that had loaded only what arrived. No time is printed: the
 * collections between batches make any time of this run meaningless.
 */
public final class HeapGrowthProbe {
    private HeapGrowthProbe() {}

    private static final double MB = 1024.0 * 1024.0;

    public static void main(String[] a) throws Exception {
        String seq = a[0], eui = a[1];
        double delta = Double.parseDouble(a[2]);
        int absB = Integer.parseInt(a[3]), k = Integer.parseInt(a[4]);
        double dOld = Double.parseDouble(a[5]);
        String policy = a[6];
        int threads = Integer.getInteger("threads", Runtime.getRuntime().availableProcessors());
        ExpConfig.absoluteMode = true;
        ExpConfig.absoluteB = absB;
        List<List<int[]>> all = ExpUtil.loadAll(seq, eui);
        if (all.isEmpty()) throw new IllegalStateException(seq + " holds no sequence the loader could read");
        List<List<List<int[]>>> batches = ExpUtil.split(all, ExpConfig.fineRatios(k, dOld));
        String tag = ExpUtil.datasetTag(seq);
        System.out.printf("heap growth %s N=%d delta=%s B=%d batches=%d old=%s policy=%s threads=%d max_heap_mb=%d java=%s%n", tag,
                all.size(), a[2], absB, batches.size(), dOld, policy, threads, Runtime.getRuntime().maxMemory() / (1024 * 1024),
                System.getProperty("java.runtime.version"));
        System.out.println("HEAP,dataset,policy,batch,sequences,update_peak,query_peak,live,input,state,copy,tracked,answers");

        double before = liveMb();
        long inputBytes = 0;
        int n = 0;
        IncrementalHUSPMiner m = QueryScheduleProbe.build(policy, threads, absB);
        try (PeakMemoryMeter meter = new PeakMemoryMeter()) {
            for (int b = 0; b < batches.size(); b++) {
                List<List<int[]>> batch = batches.get(b);
                inputBytes += bytes(batch);
                n += batch.size();
                meter.markPhaseMB();                                   // restart the window at the live level
                if (b == 0) m.initialBuild(new ArrayList<>(batch), delta, 0.0);
                else m.processBatch(batch);
                double update = meter.markPhaseMB();
                if (b == 0) {                                          // the schedule queries after every batch, not after the old part
                    row(tag, policy, b, n, update, -1, liveMb(), inputBytes, before, m, -1);
                    continue;
                }
                Map<String, long[]> answer = m.getHighUtilityPatterns();
                double query = meter.markPhaseMB();
                row(tag, policy, b, n, update, query, liveMb(), inputBytes, before, m, answer.size());
            }
        }
        m.close();
        System.out.println("DONE");
    }

    private static void row(String tag, String policy, int b, int n, double update, double query, double live, long inputBytes,
                            double before, IncrementalHUSPMiner m, int answers) {
        long copy = m instanceof AlgoPRIncHUSP ? ((AlgoPRIncHUSP) m).dataCopyBytes() : 0;
        System.out.printf(Locale.ROOT, "HEAP,%s,%s,%d,%d,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f,%d,%d%n", tag, policy, b, n, update, query, live,
                inputBytes / MB, live - before, copy / MB, m.trackedCount(), answers);
    }

    /** Payload of the sequences as the loader holds them: one list per sequence, one int[] (16-byte header) per event. */
    private static long bytes(List<List<int[]>> part) {
        long s = 0;
        for (List<int[]> seq : part) {
            s += 24 + 16 + 4L * seq.size();                            // ArrayList, its array header, 4-byte references
            for (int[] ev : seq) s += (16 + 4L * ev.length + 7) / 8 * 8;
        }
        return s;
    }

    /** Heap level after collections, repeated until it stops falling by more than 1 MB (at most five). */
    private static double liveMb() {
        Runtime rt = Runtime.getRuntime();
        double last = Double.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            System.gc();
            double now = (rt.totalMemory() - rt.freeMemory()) / MB;
            if (last - now < 1.0) return Math.min(last, now);
            last = now;
        }
        return last;
    }
}
