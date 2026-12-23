package algorithms;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <h1>RIncHusp: Regular Incremental High-Utility Sequential Pattern miner</h1>
 *
 * Direct competing BASELINE: Ishita, Ahmed &amp; Leung (2022), "New approaches for mining
 * regular high utility sequential patterns", Applied Intelligence. A re-implementation from the
 * paper; the published method is approximate by design, see its Section 3.8.
 * <p>
 * Follows the paper's Algorithm 1 and Sections 3.5-3.7, checked against its worked example (test.RIncHuspExampleCheck):
 * <ul>
 *   <li><b>Seeding:</b> one SEQUENTIAL RHusp pass over {@code D_old} at minUtility ({@link AlgoRHUSP}) with the paper's
 *       candidate condition (Definitions 20-21: regular, and utility plus the remaining utility after the first occurrence at
 *       least minUtility); the tracked set is the regular high-utility patterns (HS) plus the regular semi-high ones (SHS,
 *       Definition 22): patterns generated in that pass with utility at least the buffer ratio times minUtility.</li>
 *   <li><b>Update:</b> each new sequence is matched against the tracked patterns of the prefix tree, and only tracked nodes
 *       accumulate utility and regularity; prefix nodes that carry no pattern stay empty (Fig. 1 of the paper).</li>
 *   <li><b>Pruning after each batch:</b> a tracked pattern stays if it is regular and its utility is at least the buffer ratio
 *       times the new minUtility (the two conditions after Lemma 3); otherwise it is dropped, and branches without a
 *       tracked pattern are removed (Fig. 2 drops &lt;bf&gt;).</li>
 * </ul>
 * <p>
 * <b>Design choices of the published method kept here.</b> It seeds once and updates the patterns it holds; a pattern that is
 * neither high nor semi-high after seeding is not generated later, and one that leaves both lists is dropped for good. The
 * paper states this as the trade it makes for speed (Section 3.8, "Error bound"). {@link AlgoPRIncHUSP} makes the other choice
 * and pays for a discovery phase at query time.
 * <p>
 * <b>Where the paper leaves the choice open, or this implementation differs in form only:</b>
 * <ul>
 *   <li><b>Projection.</b> The paper projects the database physically or by "optimization techniques" it does not name; here a
 *       projection is a list of end positions per sequence, each with the largest utility of an occurrence ending there.</li>
 *   <li><b>Utility of an update.</b> The paper updates "the utility" of a stored pattern found in a new sequence; here that is
 *       the largest utility over its occurrences in the sequence, the paper's own definition for repeated occurrences, so an
 *       updated utility equals the one a re-mine would compute ({@link #evalSequence}).</li>
 *   <li><b>Semi-high patterns outside the candidate condition.</b> The paper tests the utility of a pattern before the candidate
 *       condition (Algorithm 1, lines 7 and 11) and does not say where the modified RHusp tests the semi-high condition. Here
 *       only patterns that meet the candidate condition are kept. The paper's example is consistent with both readings.</li>
 *   <li><b>Rounding.</b> The paper writes 168 x 20% as about 34, 326 x 20% as 66 and 34 x 60% as about 21; the ceiling
 *       reproduces every threshold it prints, and is what every miner of this repository uses.</li>
 *   <li><b>maxReg.</b> An absolute number of sequences in its incremental example (3 while the database grows from 5 to 9
 *       sequences), a percentage in its experiments; both are supported ({@link #absoluteMaxReg}).</li>
 * </ul>
 * Runs on one thread; the paper describes no parallel version. The buffer threshold is the fixed ratio μ ({@link #bufferFactor}) times minUtility.
 */
public class AlgoRIncHUSP implements IncrementalHUSPMiner {

    private static final class Node {
        final int id;
        long utility; int maxReg = 0; int lastSeqId = -1;
        boolean tracked;                                   // carries an HS or SHS pattern (the others are prefix nodes)
        final Map<Integer, Node> iChildren = new HashMap<>();
        final Map<Integer, Node> sChildren = new HashMap<>();
        Node(int id) { this.id = id; }
    }

    private int nodeCounter = 1;
    private final Node root = new Node(0);
    private Node newNode() { return new Node(nodeCounter++); }
    private final List<List<int[]>> db = new ArrayList<>();
    private final AlgoRHUSP staticMiner = new AlgoRHUSP();

    /**
     * FIXED buffer factor of the original RIncHusp (θ = bufferFactor · minUtil); NOT adaptive.
     * Not the seed factor λ of P-RIncHUSP, which scales the threshold of a complete seeding instead of a buffer.
     */
    public double bufferFactor = 0.4;

    /** Test hook reproducing the earlier re-implementation, which the example check must catch: 1 = no pruning after a batch;
     *  2 = seeding mines the whole space at the buffer threshold instead of minUtility; 3 = seeding generates candidates by the
     *  PEU bound instead of the paper's utility + remUtility of the first occurrence. */
    public static int FAULT = 0;

    /**
     * Ablation, NOT the published method: seed with the PEU bound of the static miner instead of the paper's candidate
     * condition (Definitions 20-21); as in the paper, only patterns that pass the bound are reported. Everything else (fixed
     * buffer, tracked nodes only, pruning after each batch) is unchanged.
     * The PEU bound is tighter, so seeding generates a subset of the paper's candidates and costs less; the variant separates
     * the share of the seeding bound from the rest of the comparison. Runs only under its own label, never as "RIncHusp".
     */
    public boolean peuSeedBound = false;

    /** Absolute regularity bound; 0 = relative. With a constant bound the per-batch pruning that
     *  loses patterns under the relative rule becomes sound, so this baseline's remaining loss is
     *  the utility ceiling alone -- the honest comparison the reformulation calls for. */
    public int absoluteMaxReg = 0;
    @Override public void setAbsoluteMaxReg(int b) { this.absoluteMaxReg = b; }

    private double minUtilRatio, maxRegRatio;
    private long minUtil, totalUD;
    private int numSequences, maxReg;
    private double bufferThreshold;
    private boolean initialized = false;

    private final Map<String, long[]> highUtility = new HashMap<>();
    private int bufferedCount = 0;
    private double peakMB = 0;

    public AlgoRIncHUSP() { staticMiner.parallel = false; }

    @Override public String name() { return "RIncHusp"; }

    @Override
    public void initialBuild(List<List<int[]>> dOld, double minUtilRatio, double maxRegRatio) {
        this.minUtilRatio = minUtilRatio; this.maxRegRatio = maxRegRatio;
        db.addAll(dOld); numSequences = db.size();
        recomputeThresholds();
        // Initial seeding as in the paper: RHusp at minUtility, keeping also the generated patterns that reach the buffer
        // threshold (the SHS list of Definition 22). Mining the whole space at the buffer threshold instead would track
        // patterns the paper never generates.
        staticMiner.reportBelow = (long) Math.ceil(bufferFactor * minUtil);
        staticMiner.paperBound = !peuSeedBound && FAULT != 2 && FAULT != 3;   // the paper's candidate condition (Definitions 20-21)
        staticMiner.reportNonCandidates = !peuSeedBound;   // the ablation keeps the paper's rule: report candidates only
        Map<String, long[]> seeds = FAULT == 2 ? staticMiner.mine(db, staticMiner.reportBelow, maxReg) : staticMiner.mine(db, minUtil, maxReg);
        for (Map.Entry<String, long[]> e : seeds.entrySet())
            // Seed the TRUE last occurrence, never a placeholder. Seeding numSequences-1 here once
            // made the first post-seed recurrence compute its gap from the END of D_old instead of
            // from the pattern's real last occurrence: the boundary-spanning gap became max(tail
            // within D_old, distance into the new data) where the truth is their SUM, periods came
            // out understated, and patterns beyond the bound leaked into the answer -- up to 30 on
            // SIGN under the absolute bound, invisible to recall. This baseline can lose patterns by
            // design; it must never invent them.
            insertPath(parse(e.getKey()), e.getValue()[0], (int) e.getValue()[1], (int) e.getValue()[2]);
        initialized = true;
        classify();
        sampleMemory();
    }

    @Override
    public long processBatch(List<List<int[]>> deltaD) {
        long t0 = System.currentTimeMillis();
        if (!initialized) { initialBuild(deltaD, minUtilRatio, maxRegRatio); return System.currentTimeMillis() - t0; }

        int startSid = numSequences;
        db.addAll(deltaD); numSequences = db.size();
        recomputeThresholds();

        // FIXED buffer threshold of the original RIncHusp (approximate, not adaptive per batch)
        bufferThreshold = bufferFactor * minUtil;

        // update the stored patterns only, as published; utilities by the largest occurrence (see evalSequence)
        for (int i = 0; i < deltaD.size(); i++)
            evalSequence(deltaD.get(i), startSid + i);

        if (FAULT != 1) prune(root);                    // HS' and SHS' only (the paper's two conditions)
        classify();
        sampleMemory();
        return System.currentTimeMillis() - t0;
    }

    /**
     * Update the enumeration tree with ONE new sequence in the EXACT manner of the original RIncHusp
     * (Ishita2022 maintains a utility-list): for each existing pattern α matched in sequence
     * {@code seq}, add to the node's utility the value {@code u(α, seq)} = the occurrence yielding
     * the LARGEST UTILITY (max-measure) in that sequence, and update regularity. Since
     * {@code u(α,DB) = Σ_S u(α,S)} is additive over sequences, this incremental update yields the
     * EXACT utility of a re-mine. NO new nodes are created (seed-once).
     * <p>
     * To obtain the correct max-measure (not a greedy "first-match"), traverse EVERY matching
     * position and record the LARGEST prefix utility for each node in this sequence; prune dominated
     * states {@code (node, itemset, item)} to keep polynomial complexity.
     */
    private void evalSequence(List<int[]> seq, int seqId) {
        Map<Node, Long> best = new HashMap<>();   // matched node -> max-measure utility in this sequence
        Map<Long, Long> memo = new HashMap<>();   // (node,itemset,item) -> largest utility reached (dominance pruning)
        // start: s-children of the root may match at ANY position
        for (Map.Entry<Integer, Node> en : root.sChildren.entrySet()) {
            for (int e = 0; e < seq.size(); e++) {
                int[] ev = seq.get(e);
                for (int k = 0; k < ev.length / 2; k++)
                    if (ev[k * 2] == en.getKey())
                        explore(en.getValue(), seq, e, k, ev[k * 2 + 1], best, memo);
            }
        }
        // apply: add max-measure utility + update regularity for each matched node
        for (Map.Entry<Node, Long> en : best.entrySet()) {
            Node n = en.getKey();
            if (!n.tracked) continue;                      // prefix nodes carry no pattern state
            n.utility += en.getValue();
            int period = (n.lastSeqId == -1) ? (seqId + 1) : (seqId - n.lastSeqId);
            if (period > n.maxReg) n.maxReg = period;
            n.lastSeqId = seqId;
        }
    }

    /** Matched the path to {@code node}, last item at {@code (eIdx,iIdx)}, accumulated utility {@code acc}. */
    private void explore(Node node, List<int[]> seq, int eIdx, int iIdx, long acc,
                         Map<Node, Long> best, Map<Long, Long> memo) {
        long state = ((long) node.id << 32) | ((long) eIdx << 16) | iIdx;
        Long prev = memo.get(state);
        if (prev != null && prev >= acc) return;        // dominated state -> prune (utility is non-negative)
        memo.put(state, acc);
        Long b = best.get(node);
        if (b == null || acc > b) best.put(node, acc);
        // i-children: SAME itemset eIdx, item index > iIdx
        int[] ev = seq.get(eIdx);
        if (!node.iChildren.isEmpty())
            for (int k = iIdx + 1; k < ev.length / 2; k++) {
                Node c = node.iChildren.get(ev[k * 2]);
                if (c != null) explore(c, seq, eIdx, k, acc + ev[k * 2 + 1], best, memo);
            }
        // s-children: itemsets > eIdx, any item position
        if (!node.sChildren.isEmpty())
            for (int e = eIdx + 1; e < seq.size(); e++) {
                int[] ev2 = seq.get(e);
                for (int k = 0; k < ev2.length / 2; k++) {
                    Node c = node.sChildren.get(ev2[k * 2]);
                    if (c != null) explore(c, seq, e, k, acc + ev2[k * 2 + 1], best, memo);
                }
            }
    }

    private void insertPath(List<int[]> path, long util, int reg, int lastSeqId) {
        Node cur = root;
        for (int[] step : path) {                       // step = {extType, item}
            Map<Integer, Node> ch = (step[0] == PatternTree.I_EXT) ? cur.iChildren : cur.sChildren;
            cur = ch.computeIfAbsent(step[1], k -> newNode());
        }
        cur.utility = util; cur.maxReg = reg; cur.lastSeqId = lastSeqId; cur.tracked = true;
    }

    /** Drop every tracked pattern that is irregular or below the buffer threshold, then remove branches without a tracked
     *  pattern. Returns whether the subtree of {@code n} still holds a tracked pattern. */
    private boolean prune(Node n) {
        long keep = (long) Math.ceil(bufferFactor * minUtil);   // utilities are integers: u >= x iff u >= ceil(x)
        if (n.tracked) {
            int trueMaxReg = Math.max(n.maxReg, numSequences - n.lastSeqId);
            if (trueMaxReg > maxReg || n.utility < keep) { n.tracked = false; n.utility = 0; n.maxReg = 0; n.lastSeqId = -1; }
        }
        boolean any = n.tracked;
        for (java.util.Iterator<Node> it = n.sChildren.values().iterator(); it.hasNext(); ) if (prune(it.next())) any = true; else it.remove();
        for (java.util.Iterator<Node> it = n.iChildren.values().iterator(); it.hasNext(); ) if (prune(it.next())) any = true; else it.remove();
        return any;
    }

    /** Tracked patterns (HS and SHS): pattern -> {utility, regularity at the current size, last sequence (0-based)}. */
    public Map<String, long[]> trackedPatterns() {
        Map<String, long[]> out = new HashMap<>();
        collect(root, new ArrayList<>(), out);
        return out;
    }

    private void collect(Node n, List<int[]> path, Map<String, long[]> out) {
        if (n.tracked) out.put(pathStr(path), new long[]{n.utility, Math.max(n.maxReg, numSequences - n.lastSeqId), n.lastSeqId});
        for (Map.Entry<Integer, Node> e : n.sChildren.entrySet()) { path.add(new int[]{PatternTree.S_EXT, e.getKey()}); collect(e.getValue(), path, out); path.remove(path.size() - 1); }
        for (Map.Entry<Integer, Node> e : n.iChildren.entrySet()) { path.add(new int[]{PatternTree.I_EXT, e.getKey()}); collect(e.getValue(), path, out); path.remove(path.size() - 1); }
    }

    private void classify() {
        highUtility.clear(); bufferedCount = 0;
        dfsClassify(root, new ArrayList<>());
    }

    private void dfsClassify(Node n, List<int[]> path) {
        if (!path.isEmpty() && n.tracked) {
            int finalPer = (n.lastSeqId == -1) ? numSequences : (numSequences - n.lastSeqId);
            int trueMaxReg = Math.max(n.maxReg, finalPer);
            if (trueMaxReg <= maxReg) {
                if (n.utility >= minUtil) highUtility.put(pathStr(path), new long[]{n.utility, trueMaxReg});
                else if (n.utility >= bufferThreshold) bufferedCount++;
            }
        }
        for (Map.Entry<Integer, Node> e : n.sChildren.entrySet()) {
            path.add(new int[]{PatternTree.S_EXT, e.getKey()});
            dfsClassify(e.getValue(), path); path.remove(path.size() - 1);
        }
        for (Map.Entry<Integer, Node> e : n.iChildren.entrySet()) {
            path.add(new int[]{PatternTree.I_EXT, e.getKey()});
            dfsClassify(e.getValue(), path); path.remove(path.size() - 1);
        }
    }

    private void recomputeThresholds() {
        totalUD = 0;
        for (List<int[]> seq : db)
            for (int[] ev : seq)
                for (int k = 1; k < ev.length; k += 2) totalUD += ev[k];
        minUtil = (long) Math.ceil(minUtilRatio * totalUD);
        maxReg = absoluteMaxReg > 0 ? absoluteMaxReg : (int) (maxRegRatio * numSequences);
        if (bufferThreshold == 0) bufferThreshold = bufferFactor * minUtil;
    }

    // ---- convert pattern string <-> path ----
    private static List<int[]> parse(String patStr) {
        List<int[]> path = new ArrayList<>();
        String clean = patStr.replace("<", "").replace(">", "");
        String[] events = clean.replace(")(", "#").replace("(", "").replace(")", "").split("#");
        boolean firstEvent = true;
        for (String ev : events) {
            String t = ev.trim();
            if (t.isEmpty()) continue;
            String[] toks = t.split("[,\\s]+");
            boolean firstItem = true;
            for (String tok : toks) {
                try {
                    int item = Integer.parseInt(tok);
                    int extType = firstItem ? (firstEvent ? PatternTree.S_EXT : PatternTree.S_EXT)
                                            : PatternTree.I_EXT;
                    path.add(new int[]{extType, item});
                    firstItem = false;
                } catch (Exception ignored) {}
            }
            firstEvent = false;
        }
        return path;
    }

    private static String pathStr(List<int[]> path) {
        StringBuilder sb = new StringBuilder("<(");
        boolean firstInEvent = true;
        for (int i = 0; i < path.size(); i++) {
            int[] step = path.get(i);
            if (i > 0 && step[0] == PatternTree.S_EXT) { sb.append(")("); firstInEvent = true; }
            if (!firstInEvent) sb.append(' ');
            sb.append(step[1]); firstInEvent = false;
        }
        return sb.append(")>").toString();
    }

    private void sampleMemory() {
        Runtime rt = Runtime.getRuntime();
        double mb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0);
        if (mb > peakMB) peakMB = mb;
    }

    @Override public Map<String, long[]> getHighUtilityPatterns() { return highUtility; }
    @Override public int bufferedCount() { return bufferedCount; }
    @Override public double peakMemoryMB() { return peakMB; }
}
