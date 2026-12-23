package algorithms;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * <h1>P-RIncHUSP: Parallel Regular Incremental High-Utility Sequential Pattern miner</h1>
 *
 * Proposed algorithm. Mechanism: <b>SHS maintenance + promotion</b>, in two phases:
 * <ul>
 *   <li>{@link #initialBuild} (D_old): enumerate patterns by PEU bound (parallel over root branches),
 *       keeping only SHS/HS patterns (those with {@code totalUtility >= θ}) into the flat list
 *       {@code pats}. The enumeration tree exists only temporarily during recursion (VUL "scratch"
 *       reused per depth, so no per-node allocation), hence millions of useless PEU-promising nodes
 *       are not retained (a major optimization).</li>
 *   <li>{@link #processBatch} (ΔD): for each kept SHS/HS pattern, re-match on the new sequences
 *       (max-measure, same semantics as at build time) to add utility + update regularity; then
 *       reclassify (SHS reaching {@code minUtil} is promoted to HS). Each pattern is independent,
 *       so the work is parallel and contention-free.</li>
 * </ul>
 * Buffer threshold θ(t) = μ(t)·minUtil with adaptive μ ({@link AdaptiveBuffer}). No entirely new
 * pattern is generated outside the kept set (consistent with SHS maintenance); a pattern below θ in
 * D_old cannot be promoted.
 */
public class AlgoPRIncHUSP implements IncrementalHUSPMiner {

    static final int I_EXT = 0;   // join within the same itemset
    static final int S_EXT = 1;   // join in sequence order

    public int numThreads = Runtime.getRuntime().availableProcessors();
    public String label = "P-RIncHUSP";
    /** A/B switch: {@code true} = inverted-index prune in maintain(); {@code false} = original cross-product. */
    public boolean useInvertedIndex = true;
    /**
     * Maintain strategy. {@code false} (default) = per-pattern re-match (each kept pattern DP-matched
     * against its candidate sequences). {@code true} = content-driven: build a prefix trie over the
     * kept patterns and, per new sequence, traverse the trie guided by the sequence's items. Matching
     * a shared prefix once serves all patterns extending it, parallelized over disjoint ascending
     * sequence ranges. This is what the proposed miner uses.
     */
    public boolean trieMaintain = false;
    /**
     * Ablation of the tail-only regularity update, used with {@link #trieMaintain}: every kept pattern stores the ids of
     * ALL sequences it occurs in, each batch appends the new ones, and the regularity state (largest inner period, last
     * occurrence) of every pattern that occurs in the batch is recomputed by scanning its whole list, which is the update
     * the tail-only rule avoids. The chunked trie traversal and the utility path are those of {@link #trieMaintain}, so
     * the answer is the same and the time difference is the cost of storing and rescanning the lists. The lists of the
     * seeded patterns are built once after seeding, by one traversal of D_old inside the seeding phase. A pattern that
     * joins the tracked set after seeding (by discovery) carries no list, so a batch that follows such a query stops with
     * an IllegalStateException: the ablation is meant for schedules with one query after the last batch (scenario S5).
     */
    public boolean rescanRegularity = false;

    // Discovery stats: candidates enumerated over the increment, and those admitted to the result.
    public int discCandidates = 0, discAccepted = 0;

    /**
     * Which regularity threshold to prune with while seeding.
     * <ul>
     *   <li>{@code true}: ρ·N_final, the tightest bound that stays sound, so no pattern is lost.
     *       A gap inside {@code D_old} survives unchanged when later batches are appended, while the
     *       threshold itself grows with N, so a pattern can be irregular now and regular once the
     *       database is complete. Needs the final sequence count as a hint, and prunes little when
     *       {@code D_old} is a small fraction of the data. This is what the proposed configuration
     *       uses; see {@code ExpConfig.newProposed}.</li>
     *   <li>{@code false} (default): ρ·N_current, as in the sequential predecessor. It prunes harder
     *       and so keeps low δ on dense data affordable, but it drops exactly those patterns that
     *       become regular later, which costs recall. Kept for the ablation in S10.</li>
     * </ul>
     */
    public boolean seedPruneByFinalN = false;

    /**
     * Fork-join work-stealing for the D_old seeding enumeration (the 94-97% cost). Root-level
     * partitioning alone leaves threads idle under skewed subtree sizes (few productive branches on
     * BIBLE, one giant branch on FIFA); forking large subtrees lets idle workers steal them. A subtree
     * with a VUL smaller than {@link #seedGrain} occurrences runs SEQUENTIALLY (reusing depth-scratch,
     * no per-node allocation) so forking overhead is confined to the expensive upper levels.
     */
    public boolean forkSeed = false;
    /** Occurrence-count (VUL size) below which a subtree is enumerated sequentially instead of forked. */
    public int seedGrain = 128;

    /**
     * Seed {@code D_old} with the companion study's parallel static engine
     * ({@link AlgoRHUSPMinerParallel}: CSR layout, EUCS and LA-PEU bounds, RDLB scheduler) rather than
     * this class's own VUL/DEUCS enumeration. That engine is several times faster on the same input,
     * and seeding accounts for most of the total runtime, so it is the natural layer to build on: the
     * external engine produces the seed and the incremental maintenance here takes over from it.
     * <p>
     * The engine runs in {@code seedMode} at the buffer threshold and returns, for each pattern, the
     * {@code lastSeqId} and {@code maxInnerPeriod} needed to keep accumulating regularity across later
     * batches. Its output matches the in-house enumeration, since the semantics are the same.
     */
    public boolean seedWithEngine05 = false;

    /**
     * Recover the patterns seeding alone cannot reach, which is what makes the result exact rather
     * than merely high-coverage.
     * <p>
     * Incremental maintenance is cheap, but it can only promote patterns that were seeded in the first
     * place. A pattern whose utility in {@code D_old} falls below θ₀ is never tracked, so it stays
     * missing even when later batches push it past {@code minUtil}. With this flag set, querying the
     * result triggers a single reconciliation pass that recovers every such pattern.
     * <p>
     * That pass cannot miss one. A missed pattern α has {@code u(α,D_old) ≤ ⌈θ₀⌉ − 1}, because utilities are
     * integers, and {@code u(α,D) ≥ minUtil}; utility is additive over the partition, so
     * {@code u(α,ΔD) = u(α,D) − u(α,D_old) ≥ minUtil − ⌈θ₀⌉ + 1}. Mining the increments at that threshold
     * therefore surfaces it, provided the threshold is at least 1. It is whenever θ₀ does not exceed the current
     * minUtil, hence always for μ ≤ 1. Otherwise the query is answered by a full re-mine, see
     * {@link #thresholdFallbacks}.
     * <p>
     * The threshold is not a free parameter. Up to rounding, μ = 1 gives θ₀ = δ·U(D_old) and hence a discovery
     * threshold of δ·U(D) − δ·U(D_old) = δ·U(ΔD), so each part is mined at its own natural threshold.
     * That is the condition the partition lemma in {@link #discoverFrom} needs. It is also the cost
     * minimum in practice: seeding grows cheaper as θ₀ rises while discovery grows dearer, and the two
     * cross there.
     */
    public boolean discoverExact = false;

    /**
     * Mine each batch Δ_k once at its own natural threshold δ·U(Δ_k), so the result is exact after
     * every batch rather than only when queried.
     *
     * <p>This is the same partition lemma applied to a finer partition
     * ({@code D = D_old ⊎ Δ₁ ⊎ … ⊎ Δ_k}). Weighed against {@link #discoverExact}, which uses the
     * coarsest two-part split:
     * <ul>
     *   <li>{@code discoverExact} mines the whole increment once and so produces the fewest
     *       candidates, but the answer is exact only at query time, and querying after every batch
     *       re-mines an increment that keeps growing.</li>
     *   <li>{@code partitionMine} mines each sequence exactly once, ever, and leaves the answer exact
     *       after every batch. But k parts mined at the same δ yield roughly k times the candidates
     *       of a single part, since a small part has a small absolute threshold and so admits patterns
     *       that are locally strong yet globally negligible.</li>
     * </ul>
     * Both are complete: coarser partitions cost less, finer ones give per-batch exactness.
     */
    public boolean partitionMine = false;

    /**
     * Drop a tracked pattern once its FIXED period exceeds ρ·N_final, at which point it can never be
     * regular again and is dead weight.
     *
     * <p>Retention and output use different criteria today. A pattern below minUtil is kept because a
     * later batch can lift it, which is correct. Applying the same reasoning to regularity is not,
     * because {@code maxPer_N = max(π, τ_N)} and π (the leading gap plus the inner gaps) is
     * NON-DECREASING as sequences are appended: a new occurrence turns the current tail into an inner
     * gap. So for every future {@code N' ≤ N_final}, {@code maxPer_{N'} ≥ π_{N'} ≥ π_now > ρ·N_final
     * ≥ ρ·N'}. Such a pattern is irregular then and at every point after, so holding it only costs
     * heap. This is the bound that makes seed pruning safe, applied to RETENTION as well.
     *
     * <p>The effect is largest where the increment dominates. Discovery enumerates ΔD in window mode,
     * which necessarily prunes on consecutive-occurrence gaps only, because a pattern's leading gap
     * inside ΔD is not its leading gap in the database. The true π is known once the fresh candidates
     * are re-matched over the whole database in ascending sequence order, which is where this test
     * belongs. Under the increasing split ΔD starts at 0.10·N while ρ·N_final is 0.03·N, so every
     * pattern occurring only in ΔD is already irregular when it arrives.
     *
     * <p>The field default is false, but this is NOT off in the reported runs: under a declared
     * absolute bound {@code ExpConfig.newProposed} turns it on, and the published run is
     * maxReg=ABSOLUTE, so every reported number was measured with it active. An earlier comment
     * here claimed the opposite ("off by default, so the reported run stays reproducible"), which
     * was written before the absolute reformulation and is NOW WRONG.
     * <p>It does not change the ANSWER, since every pattern it drops is one classify() already
     * withholds; that is verified against the oracle rather than assumed.
     */
    public boolean evictPermanentlyIrregular = false;


    /**
     * Heap budget in MB for the tracked set; 0 (default) leaves it unbounded.
     *
     * <p>This is the only remaining knob, and it states a fact about the machine rather than a claim
     * about the data. The retention thresholds tried before it (the final size, a growth factor over
     * the initial load, a lookahead in batches) all required the same unknown quantity: how much data
     * is still to come. The budget does not. Instead of the caller declaring a bound and the memory
     * following from it, the memory is fixed and the bound EMERGES from what fits.
     *
     * <p>Under pressure, patterns are given up in order of DESCENDING fixed period. The fixed period
     * is how much the database must still grow before a pattern can be regular, so this order ranks
     * patterns by how far off that point is. The ranking is computed from the data at hand and holds
     * for any future the feed might have. Patterns currently qualifying are never evicted, since they
     * are part of the answer rather than a cache.
     *
     * <p>The smallest fixed period ever evicted defines the emergent bound B: everything with a
     * fixed period below it is still held, so the result is <b>complete for the class
     * {@code maxPer <= B}</b>, which is provable and checkable against an oracle. B is REPORTED to
     * the caller rather than asked of them ({@link #emergentBound()}), and later batches are mined
     * only to depth B, since anything deeper would be evicted on arrival. B only tightens over a run.
     *
     * <p>The budget binds the tracked set from the first classification onward. The transient inside
     * the seeding enumeration is not yet bounded, since it lives in the delegated static engine. The
     * per-phase memory columns measure that residual exposure.
     */
    public int memoryBudgetMB = 0;

    /**
     * Let seeding and discovery prune on the FLOOR max(inner period, current trailing gap) inside the
     * enumeration, instead of only evicting by it afterwards. Sound exactly when the mining bound is
     * a genuine ceiling: rho * N_final under a horizon, the declared absolute bound, or the emergent
     * bound under a budget. In those cases dropping a pattern means leaving the declared class, which
     * is what the class already states. It is the same lemma the eviction uses, moved from "generate,
     * then discard" to "never generate", so the candidates are never materialized at all.
     * <p>The field default is false, but under a declared absolute bound
     * {@code ExpConfig.newProposed} turns it on, and the published run is maxReg=ABSOLUTE, so every
     * reported number was measured with it active. An earlier comment here claimed it was "off by
     * default so every reported configuration is unchanged", which was written before the absolute
     * reformulation and is NOW WRONG. The S10 ablation path (seedPruneByFinalN=false) still never
     * engages it, because the miner requires a sound ceiling.
     */
    public boolean floorPruneSeeds = false;

    /** Absolute regularity bound; 0 = relative mode. See {@link IncrementalHUSPMiner#setAbsoluteMaxReg}. */
    public int absoluteMaxReg = 0;
    @Override public void setAbsoluteMaxReg(int b) { this.absoluteMaxReg = b; }

    private int horizonMaxReg = Integer.MAX_VALUE;    // bound from the growth/hint chain, fixed at seeding
    private int minEvictedFloor = Integer.MAX_VALUE;  // smallest FLOOR ever given up under the budget


    // ----- State persistent across batches -----
    private final QSeqDatabase data = new QSeqDatabase();
    private final DEUCS deucs = new DEUCS();
    public final AdaptiveBuffer buffer = new AdaptiveBuffer();   // public: μ configuration/ablation

    // ----- Enumeration context (staticBuild on D_old OR discovery on ΔD) -----
    // The tree walk (enumerate/extend/localCandidates) reads these instead of the build-time fields,
    // so the same machinery serves both call sites. Set before each (single-orchestrator) run.
    private DEUCS enumDeucs;             // candidate-generation structure for the current enumeration
    private double enumThreshold;        // record/prune threshold (θ₀ at seeding; θ_disc at discovery)
    private int enumMaxReg;              // regularity prune bound (seedMaxReg at seeding; maxReg at discovery)
    private boolean enumUseIntraGap;     // false: prune on maxInnerPeriod (full-DB seeding, counts the gap
                                         // from seq 0); true: prune on maxIntraGap only (window enumeration
                                         // at discovery: consecutive-occurrence gaps inside [lo,hi) are
                                         // true global gaps, so the prune stays sound and anti-monotone)
    private int enumCap;                 // candidate cap for the current enumeration (MAX_VALUE at seeding)
    private final java.util.concurrent.atomic.AtomicInteger enumCount = new java.util.concurrent.atomic.AtomicInteger();

    /** Thrown inside enumeration workers when {@link #enumCap} is exceeded; caught in discover(). */
    private static final class CapExceeded extends RuntimeException {
        // Never serialised; declared only because the supertype is Serializable.
        private static final long serialVersionUID = 1L;
        CapExceeded() { super(null, null, false, false); }
    }

    // ----- discoverExact state -----
    private final List<List<int[]>> increments = new ArrayList<>();   // raw ΔD (everything after D_old)
    private double seedThreshold0 = 0;                                // θ₀ actually used at seeding
    private boolean reconciled = false;
    public long discMs = 0;                                           // wall-clock spent in reconcile()

    /** Tracked SHS/HS pattern set (flat, no persistent tree). Utility/regularity updated each batch. */
    private Pat[] pats = new Pat[0];
    private final ConcurrentLinkedQueue<Pat> patsQueue = new ConcurrentLinkedQueue<>();

    private double minUtilRatio, maxRegRatio;
    private long minUtil;
    private int maxReg;
    private int seedMaxReg;                           // seeding-time regularity threshold = ρ·N_final (safe pruning)
    private int hintedTotalN = 0;                     // total N (if hinted by harness); see hintTotalSequences
    private double bufferThreshold;                  // θ(t) = μ(t)·minUtil

    private final Map<String, long[]> highUtility = new ConcurrentHashMap<>();
    // SHS (buffered) count only. We never enumerate the buffered patterns, so store an int, NOT a
    // Set<String>. Materializing a formatPattern() String per SHS pattern (rebuilt every batch in
    // classify) was the dominant memory sink when the SHS set explodes on dense data + skewed batch
    // distributions (millions of Strings), and is pure waste since only the COUNT is ever read.
    private int bufferedN = 0;
    private final LongAdder exploredNodes = new LongAdder();
    // Instrumentation: incremental re-match calls + misses; guarded by COUNT so
    // normal timing pays no LongAdder overhead (the count/time confound when calls differ by 5x).
    public static boolean COUNT = false;
    public final LongAdder matchCalls = new LongAdder();
    public final LongAdder matchMisses = new LongAdder();
    private double peakMB = 0;
    private boolean initialized = false;

    /** Shared ForkJoinPool for the whole algorithm lifetime (lazily created, size = numThreads). */
    private ForkJoinPool pool;

    /** Largest period of an ascending sequence list over [0, n), with virtual boundaries -1 and n. */
    private static int supersetGap(int[] seqs, int n) {
        int prev = -1, gap = 0;
        for (int s : seqs) { if (s - prev > gap) gap = s - prev; prev = s; }
        return Math.max(gap, n - prev);
    }

    /** Per-thread workspace: VUL scratch per depth + path buffers (no per-node allocation). */
    private final ThreadLocal<Workspace> ws = ThreadLocal.withInitial(Workspace::new);

    // ----- Content-driven maintain (trieMaintain): prefix trie over pats, built once (pats fixed after seeding) -----
    private TNode trieRoot;
    private int trieForPats = -1;                    // pats.length the trie was built for (rebuild if it grows)
    private final ThreadLocal<TrieWs> trieWs = ThreadLocal.withInitial(TrieWs::new);

    /** Trie node: children keyed by item, split into i-extension / s-extension; patIdx>=0 marks a kept pattern. */
    static final class TNode {
        final int id; int patIdx = -1;
        java.util.HashMap<Integer, TNode> iCh, sCh;
        TNode(int id) { this.id = id; }
    }

    /** Per-thread traversal scratch: dominance memo + per-sequence pattern-utility map (reused, cleared). */
    static final class TrieWs {
        final LongLongHashMap memo = new LongLongHashMap(256);
        final IntLongHashMap best = new IntLongHashMap(64);
    }

    @Override public String name() { return label; }

    /** A kept SHS/HS pattern: path (ext/item) + accumulated utility and regularity. */
    static class Pat {
        final int[] ext, item;            // ext[0]=S_EXT; item[k] = k-th item
        long utility; int lastSeqId; int maxInnerPeriod;
        Pat(int[] ext, int[] item, long utility, int lastSeqId, int maxInnerPeriod) {
            this.ext = ext; this.item = item;
            this.utility = utility; this.lastSeqId = lastSeqId; this.maxInnerPeriod = maxInnerPeriod;
        }
        int trueMaxPer(int n) { return lastSeqId == -1 ? Integer.MAX_VALUE : Math.max(maxInnerPeriod, n - lastSeqId); }
    }

    /** A kept pattern with its full ascending occurrence list, used only by {@link #rescanRegularity}. */
    static final class OccPat extends Pat {
        int[] occ = new int[4]; int occN = 0;
        OccPat(Pat p) { super(p.ext, p.item, p.utility, p.lastSeqId, p.maxInnerPeriod); }
        void append(int s) { if (occN == occ.length) occ = java.util.Arrays.copyOf(occ, occN * 2); occ[occN++] = s; }
        /** Largest inner period (the first gap counted from the virtual boundary, as in maintainTrie) and the last
         *  occurrence, recomputed from the whole list. */
        void rescan() {
            int maxP = 0, prev = -1;
            for (int k = 0; k < occN; k++) {
                int sq = occ[k], g = prev == -1 ? sq + 1 : sq - prev;
                if (g > maxP) maxP = g;
                prev = sq;
            }
            maxInnerPeriod = maxP; lastSeqId = prev;
        }
    }

    /** Per-thread reusable buffers for enumeration (avoid allocation in the hot loop). */
    static final class Workspace {
        VerticalUtilityList[] vul = new VerticalUtilityList[16];
        int[] ext = new int[16];
        int[] item = new int[16];
        // reused maps for localCandidates (clear instead of allocating per node); reduces GC churn under multithreading
        final IntHashSet promising = new IntHashSet(16);
        final IntLongHashMap lapeu = new IntLongHashMap(16);
        // per-sequence end-position dedup when building multi-position VUL (buildInto); 2 frontiers for matchPatternUtil DP
        final IntLongHashMap posMap = new IntLongHashMap(16);
        IntLongHashMap frontA = new IntLongHashMap(16), frontB = new IntLongHashMap(16);
        VerticalUtilityList vul(int d) {
            if (d >= vul.length) grow(d);
            VerticalUtilityList v = vul[d];
            if (v == null) { v = new VerticalUtilityList(64); vul[d] = v; }
            return v;
        }
        private void grow(int d) {
            int n = Math.max(d + 1, vul.length * 2);
            vul = java.util.Arrays.copyOf(vul, n);
            ext = java.util.Arrays.copyOf(ext, n);
            item = java.util.Arrays.copyOf(item, n);
        }
    }

    // =====================================================================
    //  INITIALIZATION: enumerate D_old, keep SHS/HS patterns (totalUtility >= θ)
    // =====================================================================
    @Override
    public void initialBuild(List<List<int[]>> dOld, double minUtilRatio, double maxRegRatio) {
        if (fusedSeed && !initialized && deferredPrefix == null) {
            // Fused seed: nothing is mined here. The seed runs at the first query, over the whole prefix,
            // and doubles as that query's full mine (see fusedSeedAnswer).
            this.minUtilRatio = minUtilRatio; this.maxRegRatio = maxRegRatio;
            deferredPrefix = new ArrayList<>(dOld);
            reconciled = false;
            return;
        }
        seedNow(dOld, minUtilRatio, maxRegRatio);
    }

    private void seedNow(List<List<int[]>> dOld, double minUtilRatio, double maxRegRatio) {
        this.minUtilRatio = minUtilRatio; this.maxRegRatio = maxRegRatio;
        if (!seedWithEngine05) {          // DEUCS only serves the in-house enumeration
            deucs.incUpdate(dOld);
            deucs.buildAdjacency();      // adjacency index for fast candidate generation
        }
        if (adaptiveQuery || costCapped) allRaw.addAll(dOld);
        data.appendBatch(dOld);
        recomputeThresholds(0, 0, dOld.size(), 0);   // first batch: μ = μ_min
        // Seeding-time regularity pruning. Only a bound that holds for EVERY future batch may be used
        // here, because the fixed period grows while maxReg = ρ·N_t also rises: a pattern irregular now
        // can be regular later. ρ·N_final is the tightest such bound, so it prunes hardest without
        // losing a pattern regular at the final database.
        //
        // WITHOUT a final size there is no valid ceiling, and the answer is then to prune NOTHING.
        // Not pruning cannot lose a pattern; it only costs memory. Falling back to ρ·N_current would
        // prune against a bound that later rises, which is exactly the baseline's defect and the
        // reason its recall collapses to 0.017, which is a correctness loss rather than a memory saving. So exactness
        // never depends on knowing the final size; only the memory does.
        //
        // seedPruneByFinalN=false is the S10 ablation, which deliberately reproduces that defect.
        // The hint is usable as long as it still covers the database. Equality is the single-batch
        // case, where ρ·N_current already IS ρ·N_final and pruning there is both sound and tightest.
        // Under an absolute bound there is no horizon to assume: B itself is the ceiling on every
        // future test, known on day one, and the whole hint/growth chain becomes moot.
        horizonMaxReg = absoluteMaxReg > 0
                ? absoluteMaxReg
                : seedPruneByFinalN
                    ? (hintedTotalN >= data.numSequences
                            ? (int) (maxRegRatio * hintedTotalN)   // sound and tight
                            : Integer.MAX_VALUE)                   // sound, no pruning
                    : maxReg;                                  // ρ·N_current, approximate, ablation only
        seedMaxReg = horizonMaxReg;
        seedThreshold0 = bufferThreshold;      // θ₀; the discovery bound is derived from exactly this
        if (seedWithEngine05) seedWithParallelEngine(dOld);
        else staticBuild();
        pats = patsQueue.toArray(new Pat[0]);
        patsQueue.clear();
        if (rescanRegularity) buildOccurrenceLists(data.numSequences);
        deucs.release();            // DEUCS only serves seeding; the incremental phase does not need it -> release (less residual memory)
        initialized = true;
        classify();
        sampleMemory();
    }

    /*
     * Seeding has two interchangeable paths, selected by {@link #seedWithEngine05}.
     *
     * In-house enumeration walks D_old itself, parallel over root branches (prefix equivalence
     * classes): each thread takes one branch by sequential DFS, reusing VUL scratch space per depth,
     * so there is no contention and no per-node allocation. Patterns whose totalUtility reaches θ go
     * into patsQueue.
     *
     * The method below instead delegates to the standalone parallel miner, which is the path all
     * reported numbers use.
     */

    /**
     * Seed D_old by delegating to {@link AlgoRHUSPMinerParallel}. It runs in {@code seedMode} at the
     * buffer threshold θ and the seeding regularity bound, and each pattern it returns becomes a
     * {@link Pat} carrying the state incremental maintenance needs: utility, lastSeqId and
     * maxInnerPeriod.
     */
    private void seedWithParallelEngine(List<List<int[]>> dOld) {
        java.util.function.Supplier<AlgoRHUSPMinerParallel> mk = () -> {
            AlgoRHUSPMinerParallel e = new AlgoRHUSPMinerParallel();
            e.numThreads = numThreads;
            e.parallelStrategy = AlgoRHUSPMinerParallel.STRAT_RDLB;
            e.denseBuffers = true;
            e.useEUCS = true;
            e.boundMode = AlgoRHUSPMinerParallel.BOUND_LA_PEU;
            e.useRegPruning = true;
            e.seedMode = true;                                   // keep seeds with a large trailing gap
            e.floorPrune = floorPruneSeeds && soundCeilingBound();
            e.forcedMinUtil = (long) Math.ceil(bufferThreshold); // θ = μ_min · minUtil
            // The seed measures memory only as every other run of the policy does: a measuring engine collects garbage
            // before its timer (MemMeter.reset), which would put a collection inside the seed's clock, and the fused seed's
            // time is F_hat of the first attempt. seedMeasuresMemory keeps the earlier behaviour as a control.
            // FAULT 19: the seed measures memory regardless.
            e.measureMemory = measureMemoryOnQuery || seedMeasuresMemory || FAULT == 19;
            return e;
        };
        int[] seededAt = new int[1];
        AlgoRHUSPMinerParallel eng = runEngineWithinBudget(mk, dOld, seedMaxReg, seededAt);
        if (seededAt[0] < seedMaxReg) { capClassBound(seededAt[0]); seedMaxReg = seededAt[0]; }

        for (Map.Entry<String, AlgoRHUSPMinerParallel.PatternResult> e : eng.finalPatterns.entrySet()) {
            AlgoRHUSPMinerParallel.PatternResult r = e.getValue();
            if (r.lastSeqId < 0) continue;
            int[][] path = parsePath(e.getKey());
            patsQueue.add(new Pat(path[0], path[1], r.utility, r.lastSeqId, r.maxInnerPeriod));
        }
    }

    /** Parse {@code "<(1 2)(3)>"} into {ext[], item[]}: first item of an event = S_EXT, later = I_EXT. */
    private static int[][] parsePath(String key) {
        String body = key.replace("<", "").replace(">", "").trim();
        String[] events = body.replace(")(", ")#(").split("#");
        List<Integer> exts = new ArrayList<>(), items = new ArrayList<>();
        for (String ev : events) {
            String inner = ev.replace("(", "").replace(")", "").trim();
            if (inner.isEmpty()) continue;
            boolean first = true;
            for (String tok : inner.split("[,\\s]+")) {
                if (tok.isEmpty()) continue;
                items.add(Integer.parseInt(tok));
                exts.add(first ? S_EXT : I_EXT);
                first = false;
            }
        }
        int n = items.size();
        int[] ext = new int[n], item = new int[n];
        for (int i = 0; i < n; i++) { ext[i] = exts.get(i); item[i] = items.get(i); }
        return new int[][]{ext, item};
    }

    private void staticBuild() {
        enumDeucs = deucs; enumThreshold = bufferThreshold; enumMaxReg = seedMaxReg;
        enumUseIntraGap = false; enumCap = Integer.MAX_VALUE; enumCount.set(0);
        if (forkSeed && numThreads > 1) enumerateForked(0, data.numSequences);
        else enumerateRange(0, data.numSequences);
    }

    /**
     * Work-stealing variant of {@link #enumerateRange}: build the surviving root branches on the
     * calling thread, then hand each to the pool as a {@link EnumTask}. Large subtrees fork their
     * children (independent VULs) so idle workers steal them; small subtrees (VUL &lt; {@link #seedGrain})
     * fall back to the sequential scratch-reusing {@link #enumerate}. Identical output to enumerateRange.
     */
    private void enumerateForked(int lo, int hi) {
        VerticalUtilityList rootVul = syntheticRoot(lo, hi);
        Workspace w = ws.get();
        List<EnumTask> roots = new ArrayList<>();
        for (Integer i : enumDeucs.SWU.keySet()) {
            if (enumDeucs.swu(i) < enumThreshold) continue;
            int item = i;
            VerticalUtilityList v = new VerticalUtilityList(64);
            buildInto(w, rootVul, item, false, v);
            if (v.isEmpty() || v.peuUpperBound < enumThreshold) continue;
            if ((enumUseIntraGap ? v.maxIntraGap : v.maxInnerPeriod) > enumMaxReg) continue;
            roots.add(new EnumTask(new int[]{S_EXT}, new int[]{item}, v));
        }
        if (roots.isEmpty()) return;
        pool().invoke(new RecursiveAction() {
            protected void compute() { ForkJoinTask.invokeAll(roots); }
        });
    }

    /** One enumeration subtree (its full path + own VUL). Large → fork children; small → sequential. */
    private final class EnumTask extends RecursiveAction {
        // Never serialised; declared only because the supertype is Serializable.
        private static final long serialVersionUID = 1L;
        final int[] ext, item;
        final transient VerticalUtilityList vul;
        EnumTask(int[] ext, int[] item, VerticalUtilityList vul) { this.ext = ext; this.item = item; this.vul = vul; }

        protected void compute() {
            final int depth = item.length - 1;
            final Workspace w = ws.get();
            if (vul.size < seedGrain) {                    // small subtree: sequential (scratch reuse, no fork)
                w.vul(depth);                              // ensure w.ext/w.item capacity up to depth
                System.arraycopy(ext, 0, w.ext, 0, depth + 1);
                System.arraycopy(item, 0, w.item, 0, depth + 1);
                enumerate(w, vul, depth, item[depth]);
                return;
            }
            exploredNodes.increment();                     // large subtree: record here, fork children
            if (vul.totalUtility >= enumThreshold && vul.lastSeqId != -1) {
                patsQueue.add(new Pat(ext, item, vul.totalUtility, vul.lastSeqId, vul.maxInnerPeriod));
                if (enumCount.incrementAndGet() > enumCap) throw new CapExceeded();
            }
            List<EnumTask> kids = new ArrayList<>();
            addChildren(w, kids, true);                    // i-extensions
            addChildren(w, kids, false);                   // s-extensions
            if (!kids.isEmpty()) invokeAll(kids);
        }

        /** Build child tasks for one extension type (mirrors enumerate/extend with independent VULs). */
        private void addChildren(Workspace w, List<EnumTask> kids, boolean iExt) {
            int lastItem = item[item.length - 1];
            for (int z : localCandidates(w, lastItem, vul, iExt)) {
                VerticalUtilityList child = new VerticalUtilityList(Math.max(16, vul.size));
                buildInto(w, vul, z, iExt, child);
                if (child.isEmpty() || child.peuUpperBound < enumThreshold) continue;
                if ((enumUseIntraGap ? child.maxIntraGap : child.maxInnerPeriod) > enumMaxReg) continue;
                int[] cext = java.util.Arrays.copyOf(ext, ext.length + 1);  cext[ext.length] = iExt ? I_EXT : S_EXT;
                int[] citem = java.util.Arrays.copyOf(item, item.length + 1); citem[item.length] = z;
                kids.add(new EnumTask(cext, citem, child));
            }
        }
    }

    /** Enumerate patterns with PEU bound >= {@link #enumThreshold} over sequences [lo,hi), parallel
     *  over root branches; SHS/HS hits go to {@code patsQueue}. Context: {@link #enumDeucs}/{@link #enumMaxReg}. */
    private void enumerateRange(int lo, int hi) {
        VerticalUtilityList rootVul = syntheticRoot(lo, hi);
        List<Integer> anchors = new ArrayList<>();
        for (Integer i : enumDeucs.SWU.keySet()) if (enumDeucs.swu(i) >= enumThreshold) anchors.add(i);
        final int A = anchors.size();
        runParallelIndexed(A, i -> {
            Workspace w = ws.get();
            int item = anchors.get(i);
            VerticalUtilityList v = w.vul(0); v.reset();
            buildInto(w, rootVul, item, false, v);
            if (v.isEmpty() || v.peuUpperBound < enumThreshold) return;
            if ((enumUseIntraGap ? v.maxIntraGap : v.maxInnerPeriod) > enumMaxReg) return;   // regularity pruning (anti-monotone); see extend()
            w.ext[0] = S_EXT; w.item[0] = item;
            enumerate(w, v, 0, item);
        });
    }

    /** Record the pattern if SHS/HS, then extend candidates (PEU-pruned); sequential recursion within one branch. */
    private void enumerate(Workspace w, VerticalUtilityList vul, int depth, int lastItem) {
        exploredNodes.increment();
        if (vul.totalUtility >= enumThreshold && vul.lastSeqId != -1) {
            int len = depth + 1;
            patsQueue.add(new Pat(java.util.Arrays.copyOf(w.ext, len), java.util.Arrays.copyOf(w.item, len),
                    vul.totalUtility, vul.lastSeqId, vul.maxInnerPeriod));
            if (enumCount.incrementAndGet() > enumCap) throw new CapExceeded();   // safety valve (discovery only)
        }
        for (int z : localCandidates(w, lastItem, vul, true))  extend(w, vul, depth, z, true);
        for (int z : localCandidates(w, lastItem, vul, false)) extend(w, vul, depth, z, false);
    }

    /** Build the child VUL into depth-d scratch (reused); recurse if PEU bound >= θ. */
    private void extend(Workspace w, VerticalUtilityList parentVul, int depth, int z, boolean iExt) {
        int d = depth + 1;
        VerticalUtilityList child = w.vul(d);   // ensure ext/item have room up to d
        child.reset();
        buildInto(w, parentVul, z, iExt, child);
        if (child.isEmpty() || child.peuUpperBound < enumThreshold) return;   // prune by PEU bound
        // ANTI-MONOTONE regularity pruning: extension shrinks the set of sequences containing the
        // pattern -> inner periods only increase, so if the prefix is irregular (maxInnerPeriod>maxReg)
        // every extension is also irregular -> cut early.
        // (The final period depends on N and is checked in classify; here only the inner period is used for safe pruning.)
        if ((enumUseIntraGap ? child.maxIntraGap : child.maxInnerPeriod) > enumMaxReg) return;
        w.ext[d] = iExt ? I_EXT : S_EXT;
        w.item[d] = z;
        enumerate(w, child, d, z);
    }

    // =====================================================================
    //  INCREMENTAL: re-match each SHS/HS pattern on new sequences, then promote
    // =====================================================================
    @Override
    public long processBatch(List<List<int[]>> deltaD) {
        long t0 = System.currentTimeMillis();
        if (deferredPrefix != null) {                  // fused seed pending: the batch joins the prefix to be seeded
            if (FAULT != 9) deferredPrefix.addAll(deltaD);   // FAULT 9: the fused seed loses the batches before the first query
            reconciled = false;
            return System.currentTimeMillis() - t0;
        }
        if (!initialized) { initialBuild(deltaD, minUtilRatio, maxRegRatio); return System.currentTimeMillis() - t0; }

        if (discoverExact) { increments.addAll(deltaD); reconciled = false; }   // ΔD kept raw; new data ⇒ must re-reconcile
        if (boundSelector && discoverExact) noteWindow(deltaD);
        if (adaptiveQuery || costCapped) { allRaw.addAll(deltaD); incrementUtility += AdaptiveBuffer.batchUtility(deltaD); }
        long prevUD = data.totalDbUtility; int prevN = data.numSequences;
        long batchUtil = AdaptiveBuffer.batchUtility(deltaD);
        int[] range = data.appendBatch(deltaD);        // append at tail -> [lo,hi); update totalDbUtility/numSequences
        recomputeThresholds(batchUtil, prevUD, deltaD.size(), prevN);

        maintain(range[0], range[1]);                  // re-match each pattern on new sequences (parallel over patterns)
        if (partitionMine) {                           // mine Δ_k ONCE at its own natural threshold δ·U(Δ_k)
            long t = System.currentTimeMillis();
            discoverFrom(deltaD, minUtilRatio * batchUtil);
            discMs += System.currentTimeMillis() - t;
        }
        classify();                                    // promote SHS->HS / reclassify

        sampleMemory();
        return System.currentTimeMillis() - t0;
    }

    /**
     * Incremental maintenance: for each kept pattern, re-match on the new sequences {@code [lo,hi)}
     * (max-measure, same semantics as at build time) to add utility + update periods. Since
     * {@code u(α,DB)=Σ_S u(α,S)} is additive over sequences, this is an exact update without
     * re-scanning history. Each pattern is independent, so the work is parallel.
     */
    private void maintain(int lo, int hi) {
        if (trieMaintain) { if (rescanRegularity) maintainTrieRescan(lo, hi); else maintainTrie(lo, hi); return; }
        final Pat[] arr = pats;
        if (!useInvertedIndex) {                            // original |pats| x |Δseq| cross-product (A/B baseline)
            runParallelIndexed(arr.length, idx -> {
                Pat p = arr[idx];
                for (int s = lo; s < hi; s++) matchAndUpdate(p, s);
            });
            return;
        }
        // Inverted index over the new sequences [lo,hi): item -> ascending seqIds containing it.
        // Prunes the cross-product: each pattern is re-matched only against sequences that contain
        // EVERY one of its items (intersection of posting lists; a necessary order-free condition for
        // occurrence), instead of every new sequence. Exact: a sequence missing any pattern item cannot
        // contain the pattern, so it would have returned MIN_VALUE and left utility/regularity unchanged.
        // Ascending seqId order preserves the consecutive-occurrence gap computation in matchAndUpdate.
        final Map<Integer, Posting> inv = buildInvertedIndex(lo, hi);
        runParallelIndexed(arr.length, idx -> {
            Pat p = arr[idx];
            int[] cand = candidateSeqs(p, inv);
            if (cand == null) return;                      // some pattern item absent from the whole batch
            for (int s : cand) matchAndUpdate(p, s);
        });
    }

    /** Re-match pattern {@code p} on sequence {@code s}; if it occurs, add utility + update regularity.
     *  Only the owning thread (one pattern = one task) touches {@code p}, so the mutation is race-free. */
    private void matchAndUpdate(Pat p, int s) {
        long u = matchPatternUtil(p.ext, p.item, s);
        if (u != Long.MIN_VALUE) {                         // pattern occurs in sequence s
            int gap = (p.lastSeqId == -1) ? (s + 1) : (s - p.lastSeqId);
            if (gap > p.maxInnerPeriod) p.maxInnerPeriod = gap;
            p.utility += u;
            p.lastSeqId = s;
        }
    }

    // =====================================================================
    //  CONTENT-DRIVEN MAINTAIN (trieMaintain): trie over pats, traverse per new sequence
    // =====================================================================

    /** Build the prefix trie from {@code pats} (once; pats is fixed after seeding). ext[0]=S_EXT (a
     *  root s-child); for k>=1, ext[k] chooses the i-/s-child map. Terminal node carries the pat index. */
    private void buildTrie() {
        int[] counter = {0};
        TNode root = new TNode(counter[0]++);
        for (int i = 0; i < pats.length; i++) {
            Pat p = pats[i];
            TNode cur = root;
            for (int k = 0; k < p.item.length; k++) {
                boolean iExt = (k > 0) && (p.ext[k] == I_EXT);
                java.util.HashMap<Integer, TNode> m = iExt
                        ? (cur.iCh != null ? cur.iCh : (cur.iCh = new java.util.HashMap<>()))
                        : (cur.sCh != null ? cur.sCh : (cur.sCh = new java.util.HashMap<>()));
                TNode c = m.get(p.item[k]);
                if (c == null) { c = new TNode(counter[0]++); m.put(p.item[k], c); }
                cur = c;
            }
            cur.patIdx = i;
        }
        trieRoot = root; trieForPats = pats.length;
    }

    /**
     * Content-driven incremental maintenance. Phase 1 (parallel over DISJOINT ASCENDING sequence
     * chunks): each thread traverses the trie per sequence, recording per-pattern max-measure utility;
     * it folds occurrences into O(1)-per-pattern accumulators (first/last/maxGap-within-chunk/utilSum).
     * Phase 2 (parallel over patterns): merge the T chunk accumulators in ascending thread order, so the
     * cross-chunk gap is (next chunk's first occurrence − previous chunk's last), so regularity is exact
     * without materializing the full occurrence list. Result identical to the per-pattern re-match.
     */
    private void maintainTrie(int lo, int hi) {
        long[] pt = Prof.start();
        if (trieRoot == null || trieForPats != pats.length) buildTrie();
        Prof.stop("maint.buildTrie", pt);
        final int nSeq = hi - lo;
        if (nSeq <= 0) return;
        final int P = pats.length;
        // Up to 4 chunks per thread so the pool can balance sequences of uneven length, but never more than
        // the per-pattern accumulators allow (21 bytes per pattern per chunk, at most 64 MB in all).
        final int maxByMemory = (int) Math.max(1, (64L << 20) / (21L * Math.max(1, P)));
        final int T = Math.max(1, Math.min(nSeq, Math.min(4 * Math.max(1, numThreads), Math.max(numThreads, maxByMemory))));

        final boolean[][] occ = new boolean[T][];
        final int[][] first = new int[T][], last = new int[T][], maxGap = new int[T][];
        final long[][] uSum = new long[T][];
        final long[] cStart = CHUNK_LOG ? new long[T] : null, cEnd = CHUNK_LOG ? new long[T] : null;
        final long[] cThread = CHUNK_LOG ? new long[T] : null;

        long[] p1 = Prof.start();
        final long phase1Start = CHUNK_LOG ? System.nanoTime() : 0L;
        runParallelIndexed(T, t -> {
            final long chunkStart = CHUNK_LOG ? System.nanoTime() : 0L;
            final int cLo = lo + (int) ((long) nSeq * t / T);
            final int cHi = lo + (int) ((long) nSeq * (t + 1) / T);
            final boolean[] oc = new boolean[P];
            final int[] fs = new int[P], ls = new int[P], mg = new int[P];
            final long[] us = new long[P];
            final TrieWs w = trieWs.get();
            for (int s = cLo; s < cHi; s++) {              // ascending within the chunk
                traverse(s, w);
                final IntLongHashMap best = w.best;
                for (int sl = 0; sl < best.slotCount(); sl++) {
                    if (!best.occupied(sl)) continue;
                    int pi = best.keyAt(sl); long u = best.valAt(sl);
                    if (!oc[pi]) { oc[pi] = true; fs[pi] = s; ls[pi] = s; us[pi] = u; }
                    else { int g = s - ls[pi]; if (g > mg[pi]) mg[pi] = g; ls[pi] = s; us[pi] += u; }
                }
            }
            occ[t] = oc; first[t] = fs; last[t] = ls; maxGap[t] = mg; uSum[t] = us;
            if (CHUNK_LOG) { cStart[t] = chunkStart; cEnd[t] = System.nanoTime(); cThread[t] = Thread.currentThread().getId(); }
        });
        Prof.stop("maint.chunkScan", p1);
        if (CHUNK_LOG) logChunks(lo, nSeq, T, phase1Start, System.nanoTime(), cStart, cEnd, cThread);

        long[] p2 = Prof.start();
        runParallelIndexed(P, pi -> {
            Pat p = pats[pi];
            int prevLast = p.lastSeqId, maxP = p.maxInnerPeriod, newLast = p.lastSeqId;
            long add = 0; boolean any = false;
            for (int t = 0; t < T; t++) {
                if (!occ[t][pi]) continue;
                int f = first[t][pi], l = last[t][pi], g = maxGap[t][pi];
                int gapIn = (prevLast == -1) ? (f + 1) : (f - prevLast);   // cross-chunk (or first-ever) gap
                if (FAULT == 22 && any) gapIn = 0;                        // FAULT 22: the gap between two chunks is lost
                if (gapIn > maxP) maxP = gapIn;
                if (g > maxP) maxP = g;                                    // largest gap WITHIN the chunk
                prevLast = l; newLast = l; add += uSum[t][pi]; any = true;
            }
            if (any) { p.utility += add; p.maxInnerPeriod = maxP; p.lastSeqId = newLast; }
        });
        Prof.stop("maint.mergeChunks", p2);
    }

    /**
     * Per-chunk timing of the maintenance traversal, for measuring load imbalance between chunks. Off unless the JVM runs with
     * {@code -Dmaint.chunkLog=true}; the flag is a static final constant, so with it off the timing code is never executed.
     * One line per chunk and one per batch are kept in memory and printed at {@link #close}, outside every phase clock:
     * <pre>
     *   CHUNK  instance batch T chunk thread sequences items start_ns duration_ns
     *   PHASE1 instance batch T sequences items wall_ns
     * </pre>
     * {@code instance} numbers the miners of one JVM in creation order, {@code batch} counts the maintained batches of that
     * miner from 1, {@code start_ns} is relative to the start of the batch's traversal, and {@code items} counts the item
     * occurrences of the chunk's sequences (the traversal's input size).
     */
    public static final boolean CHUNK_LOG = Boolean.getBoolean("maint.chunkLog");
    private static final java.util.concurrent.atomic.AtomicInteger INSTANCES = new java.util.concurrent.atomic.AtomicInteger();
    private int chunkLogInstance = -1, chunkLogBatch = 0;
    private StringBuilder chunkLogLines;

    private void logChunks(int lo, int nSeq, int T, long phase1Start, long phase1End, long[] cStart, long[] cEnd, long[] cThread) {
        if (chunkLogLines == null) { chunkLogLines = new StringBuilder(); chunkLogInstance = INSTANCES.incrementAndGet(); }
        chunkLogBatch++;
        final int[] eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        long allItems = 0;
        for (int t = 0; t < T; t++) {
            int cLo = lo + (int) ((long) nSeq * t / T), cHi = lo + (int) ((long) nSeq * (t + 1) / T);
            long items = eventItemStart[seqEventStart[cHi]] - eventItemStart[seqEventStart[cLo]];
            allItems += items;
            chunkLogLines.append("CHUNK\t").append(chunkLogInstance).append('\t').append(chunkLogBatch).append('\t').append(T)
                    .append('\t').append(t).append('\t').append(cThread[t]).append('\t').append(cHi - cLo).append('\t').append(items)
                    .append('\t').append(cStart[t] - phase1Start).append('\t').append(cEnd[t] - cStart[t]).append('\n');
        }
        chunkLogLines.append("PHASE1\t").append(chunkLogInstance).append('\t').append(chunkLogBatch).append('\t').append(T)
                .append('\t').append(nSeq).append('\t').append(allItems).append('\t').append(phase1End - phase1Start).append('\n');
    }

    // =====================================================================
    //  RESCAN ABLATION (rescanRegularity): full occurrence lists, regularity rescanned at every batch
    // =====================================================================

    /** Number of chunks for a traversal of {@code nSeq} sequences, by the rule of maintainTrie. */
    private int chunkCount(int nSeq, int P) {
        final int maxByMemory = (int) Math.max(1, (64L << 20) / (21L * Math.max(1, P)));
        return Math.max(1, Math.min(nSeq, Math.min(4 * Math.max(1, numThreads), Math.max(numThreads, maxByMemory))));
    }

    /**
     * Traverse the trie over sequences {@code [lo,hi)} in T disjoint ascending chunks (in parallel) and return, per chunk,
     * the occurrences grouped by pattern: for chunk t, the ids of pattern pi are {@code ids[t][off[t][pi] .. off[t][pi+1])},
     * ascending, and {@code uSum[t][pi]} is the summed max-measure utility, as in maintainTrie.
     */
    private void chunkOccurrences(int lo, int hi, int T, int[][] off, int[][] ids, long[][] uSum) {
        final int nSeq = hi - lo, P = pats.length;
        runParallelIndexed(T, t -> {
            final int cLo = lo + (int) ((long) nSeq * t / T);
            final int cHi = lo + (int) ((long) nSeq * (t + 1) / T);
            final long[] us = new long[P];
            final int[] cnt = new int[P + 1];
            int[] pp = new int[64], ps = new int[64];
            int m = 0;
            final TrieWs w = trieWs.get();
            for (int s = cLo; s < cHi; s++) {
                traverse(s, w);
                final IntLongHashMap best = w.best;
                for (int sl = 0; sl < best.slotCount(); sl++) {
                    if (!best.occupied(sl)) continue;
                    int pi = best.keyAt(sl);
                    us[pi] += best.valAt(sl);
                    if (m == pp.length) { pp = java.util.Arrays.copyOf(pp, 2 * m); ps = java.util.Arrays.copyOf(ps, 2 * m); }
                    pp[m] = pi; ps[m] = s; m++;
                    cnt[pi + 1]++;
                }
            }
            for (int i = 0; i < P; i++) cnt[i + 1] += cnt[i];
            final int[] fill = java.util.Arrays.copyOf(cnt, P), out = new int[m];
            for (int k = 0; k < m; k++) out[fill[pp[k]]++] = ps[k];   // stable: ids of one pattern stay ascending
            off[t] = cnt; ids[t] = out; uSum[t] = us;
        });
    }

    /** Give every seeded pattern its occurrence list over sequences {@code [0,n)} (inside the seeding phase). */
    private void buildOccurrenceLists(int n) {
        if (trieRoot == null || trieForPats != pats.length) buildTrie();
        final int P = pats.length;
        if (n <= 0 || P == 0) return;
        final int T = chunkCount(n, P);
        final int[][] off = new int[T][], ids = new int[T][];
        final long[][] uSum = new long[T][];
        chunkOccurrences(0, n, T, off, ids, uSum);
        runParallelIndexed(P, pi -> {
            OccPat op = new OccPat(pats[pi]);
            for (int t = (FAULT == 21 ? 1 : 0); t < T; t++)          // FAULT 21: the lists miss the first chunk of D_old
                for (int k = off[t][pi]; k < off[t][pi + 1]; k++) op.append(ids[t][k]);
            pats[pi] = op;
        });
    }

    /** As maintainTrie, but the regularity state of a pattern that occurs in the batch is recomputed from its whole
     *  occurrence list after the new occurrences are appended. */
    private void maintainTrieRescan(int lo, int hi) {
        long[] pt = Prof.start();
        if (trieRoot == null || trieForPats != pats.length) buildTrie();
        Prof.stop("maint.buildTrie", pt);
        final int nSeq = hi - lo;
        if (nSeq <= 0) return;
        final int P = pats.length;
        final int T = chunkCount(nSeq, P);
        final int[][] off = new int[T][], ids = new int[T][];
        final long[][] uSum = new long[T][];
        long[] p1 = Prof.start();
        chunkOccurrences(lo, hi, T, off, ids, uSum);
        Prof.stop("maint.chunkScan", p1);
        long[] p2 = Prof.start();
        runParallelIndexed(P, pi -> {
            if (!(pats[pi] instanceof OccPat))
                throw new IllegalStateException("rescanRegularity: a tracked pattern has no occurrence list (it joined after seeding)");
            OccPat p = (OccPat) pats[pi];
            long add = 0; int appended = 0;
            for (int t = 0; t < T; t++) {
                add += uSum[t][pi];
                for (int k = off[t][pi]; k < off[t][pi + 1]; k++) { p.append(ids[t][k]); appended++; }
            }
            if (appended == 0) return;
            if (FAULT == 20) p.occN--;                               // FAULT 20: the last new occurrence is dropped
            p.utility += add;
            p.rescan();
        });
        Prof.stop("maint.mergeChunks", p2);
    }

    /** Tracked patterns after the last batch: canonical key -> {utility, last occurrence, largest inner period}. For checks;
     *  read it before the query, since the query's discovery changes the tracked set. */
    public Map<String, long[]> trackedState() {
        Map<String, long[]> out = new java.util.HashMap<>();
        for (Pat p : pats) out.put(formatPattern(p.ext, p.item), new long[]{p.utility, p.lastSeqId, p.maxInnerPeriod});
        return out;
    }

    /** {tracked patterns, tracked patterns holding an occurrence list, summed length of those lists}. Read it after a batch
     *  and before the query. Lists exist only with {@link #rescanRegularity}; under the tail-only update the last two are 0.
     *  The length counts stored sequence ids, not the array capacity. */
    public long[] occurrenceListStats() {
        long withList = 0, total = 0;
        for (Pat p : pats) if (p instanceof OccPat) { withList++; total += ((OccPat) p).occN; }
        return new long[]{pats.length, withList, total};
    }

    /** Fill {@code w.best} = {patIdx -> exact max-measure utility of that pattern in sequence s}. */
    private void traverse(int s, TrieWs w) {
        w.best.clear(); w.memo.clear();
        final int[] eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart, items = data.items;
        final long[] utils = data.utils;
        final int firstEv = seqEventStart[s], evCount = seqEventStart[s + 1] - firstEv;
        if (trieRoot.sCh == null) return;
        for (int e = 0; e < evCount; e++) {                // a root s-child may match at ANY position
            int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
            for (int pos = p0; pos < p1; pos++) {
                TNode c = trieRoot.sCh.get(items[pos]);
                if (c == null) continue;
                if (FAULT == 23) exploreMemoOnNodeOnly(c, e, pos - p0, utils[pos], w, firstEv, evCount);
                else explore(c, e, pos - p0, utils[pos], w, firstEv, evCount);
            }
        }
    }

    /** DFS with dominance memo (exact max-measure): record best utility at each pattern node, extend
     *  by i-children (same event, later item) and s-children (later events). */
    private void explore(TNode node, int e, int j, long acc, TrieWs w, int firstEv, int evCount) {
        long key = ((long) node.id << 32) | ((long) e << 16) | j;
        if (w.memo.dominated(key, acc)) return;
        if (node.patIdx >= 0) w.best.putMax(node.patIdx, acc);
        final int[] eventItemStart = data.eventItemStart, items = data.items;
        final long[] utils = data.utils;
        final int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
        if (node.iCh != null) {                            // i-children: same event, item index > j
            for (int pos = p0 + j + 1; pos < p1; pos++) {
                TNode c = node.iCh.get(items[pos]);
                if (c != null) explore(c, e, pos - p0, acc + utils[pos], w, firstEv, evCount);
            }
        }
        if (node.sCh != null) {                            // s-children: later events, any item
            for (int e2 = e + 1; e2 < evCount; e2++) {
                int ge2 = firstEv + e2, q0 = eventItemStart[ge2], q1 = eventItemStart[ge2 + 1];
                for (int pos = q0; pos < q1; pos++) {
                    TNode c = node.sCh.get(items[pos]);
                    if (c != null) explore(c, e2, pos - q0, acc + utils[pos], w, firstEv, evCount);
                }
            }
        }
    }

    /** FAULT 23 only: {@link #explore} with a dominance memo keyed on the trie node alone instead of (node, event, item
     *  position), so a state is pruned by a better state of the same prefix ending in another event. Never runs otherwise.
     *  (Dropping only the item position would change nothing: the items of an event are distinct, so a node reaches one
     *  position per event.) */
    private void exploreMemoOnNodeOnly(TNode node, int e, int j, long acc, TrieWs w, int firstEv, int evCount) {
        long key = (long) node.id << 32;
        if (w.memo.dominated(key, acc)) return;
        if (node.patIdx >= 0) w.best.putMax(node.patIdx, acc);
        final int[] eventItemStart = data.eventItemStart, items = data.items;
        final long[] utils = data.utils;
        final int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
        if (node.iCh != null)
            for (int pos = p0 + j + 1; pos < p1; pos++) {
                TNode c = node.iCh.get(items[pos]);
                if (c != null) exploreMemoOnNodeOnly(c, e, pos - p0, acc + utils[pos], w, firstEv, evCount);
            }
        if (node.sCh != null)
            for (int e2 = e + 1; e2 < evCount; e2++) {
                int ge2 = firstEv + e2, q0 = eventItemStart[ge2], q1 = eventItemStart[ge2 + 1];
                for (int pos = q0; pos < q1; pos++) {
                    TNode c = node.sCh.get(items[pos]);
                    if (c != null) exploreMemoOnNodeOnly(c, e2, pos - q0, acc + utils[pos], w, firstEv, evCount);
                }
            }
    }

    /**
     * Inverted index over new sequences {@code [lo,hi)}: item -> ascending array of seqIds that contain
     * the item. Two passes (count, then fill) so each posting list is exactly sized and in ascending
     * seqId order. Keyed by item -> at most |alphabet| entries, independent of batch size.
     */
    /** Posting list: ascending seqIds in {@code a[0..n)}; capacity may exceed n when it grows by appends. */
    static final class Posting {
        int[] a; int n;
        Posting(int[] a, int n) { this.a = a; this.n = n; }
        void add(int s) { if (n == a.length) a = java.util.Arrays.copyOf(a, Math.max(4, n * 2)); a[n++] = s; }
    }

    /** Inverted index of the WHOLE database, extended with the sequences appended since its last use. */
    private final Map<Integer, Posting> invAll = new java.util.HashMap<>();
    private int invAllUpTo = 0;

    /**
     * The database is append-only and posting lists hold ascending seqIds, so the index of [0, n) is the
     * index of [0, invAllUpTo) with the new sequences appended at the tail of each list; nothing is rebuilt.
     */
    private Map<Integer, Posting> wholeDatabaseIndex() {
        final int n = data.numSequences;
        final int[] items = data.items, eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        IntHashSet seen = new IntHashSet(64);
        for (int s = invAllUpTo; s < n; s++) {
            if (FAULT == 8 && s == n - 1) continue;          // FAULT 8: the last appended sequence never enters the index
            distinctItems(s, items, eventItemStart, seqEventStart, seen);
            for (int z : seen.toArray()) invAll.computeIfAbsent(z, k -> new Posting(new int[4], 0)).add(s);
        }
        invAllUpTo = n;
        return invAll;
    }

    private Map<Integer, Posting> buildInvertedIndex(int lo, int hi) {
        final int[] items = data.items, eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        Map<Integer, Integer> count = new java.util.HashMap<>();
        IntHashSet seen = new IntHashSet(64);
        for (int s = lo; s < hi; s++) {
            distinctItems(s, items, eventItemStart, seqEventStart, seen);
            for (int z : seen.toArray()) count.merge(z, 1, Integer::sum);
        }
        Map<Integer, Posting> post = new java.util.HashMap<>(count.size() * 2);
        Map<Integer, Integer> fill = new java.util.HashMap<>(count.size() * 2);
        for (Map.Entry<Integer, Integer> e : count.entrySet()) post.put(e.getKey(), new Posting(new int[e.getValue()], e.getValue()));
        for (int s = lo; s < hi; s++) {                    // ascending s -> ascending posting lists
            distinctItems(s, items, eventItemStart, seqEventStart, seen);
            for (int z : seen.toArray()) {
                int f = fill.getOrDefault(z, 0);
                post.get(z).a[f] = s;
                fill.put(z, f + 1);
            }
        }
        return post;
    }

    /** Collect the distinct items of sequence {@code s} into the reused set {@code out}. */
    private static void distinctItems(int s, int[] items, int[] eventItemStart, int[] seqEventStart, IntHashSet out) {
        out.clear();
        int firstEv = seqEventStart[s], lastEv = seqEventStart[s + 1];
        for (int ge = firstEv; ge < lastEv; ge++)
            for (int pos = eventItemStart[ge]; pos < eventItemStart[ge + 1]; pos++)
                out.add(items[pos]);
    }

    /**
     * Candidate sequences for pattern {@code p} = INTERSECTION of the posting lists of its distinct
     * items (sequences containing EVERY pattern item, the tightest order-free necessary condition).
     * Returns null if any item is absent from the batch. Iterates the shortest list and keeps entries
     * present in all others (binary search); the result stays in ascending seqId order.
     */
    private int[] candidateSeqs(Pat p, Map<Integer, Posting> inv) {
        Posting[] lists = new Posting[p.item.length];
        int m = 0;
        outer:
        for (int k = 0; k < p.item.length; k++) {
            Posting lst = inv.get(p.item[k]);
            if (lst == null) return null;                  // required item absent from the whole batch
            for (int j = 0; j < m; j++) if (lists[j] == lst) continue outer;   // duplicate item -> same list
            lists[m++] = lst;
        }
        int shortest = 0;
        for (int j = 1; j < m; j++) if (lists[j].n < lists[shortest].n) shortest = j;
        Posting base = lists[shortest];
        if (m == 1) return base.a.length == base.n ? base.a : java.util.Arrays.copyOf(base.a, base.n);
        int[] out = new int[base.n];
        int n = 0;
        for (int i = 0; i < base.n; i++) {
            int s = base.a[i];
            boolean all = true;
            for (int j = 0; j < m; j++) {
                if (j == shortest) continue;
                if (java.util.Arrays.binarySearch(lists[j].a, 0, lists[j].n, s) < 0) { all = false; break; }
            }
            if (all) out[n++] = s;
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /**
     * Exact max-measure utility of pattern {@code (ext,item)} in sequence {@code seqId} via a
     * frontier-based dynamic program: at each step keep all non-dominated end positions (max utility
     * per position) rather than a single greedy state, which matches the oracle semantics. Returns
     * {@link Long#MIN_VALUE} if absent.
     */
    private long matchPatternUtil(int[] ext, int[] item, int seqId) {
        if (COUNT) matchCalls.increment();
        final int[] items = data.items, eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        final long[] utils = data.utils;
        final int firstEv = seqEventStart[seqId];
        final int evCount = seqEventStart[seqId + 1] - firstEv;
        final int L = item.length;
        final boolean keepFirst = FAULT == 24;   // FAULT 24: a position keeps the first utility reaching it, not the largest
        Workspace w = ws.get();
        IntLongHashMap cur = w.frontA, nxt = w.frontB;
        cur.clear();
        // step 0: item[0] at every position (s-ext from root)
        int it0 = item[0];
        for (int e = 0; e < evCount; e++) {
            int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
            for (int j = 0; j < p1 - p0; j++) if (items[p0 + j] == it0) cur.putMax((e << J_BITS) | j, utils[p0 + j]);
        }
        if (cur.isEmpty()) { if (COUNT) matchMisses.increment(); return Long.MIN_VALUE; }
        for (int k = 1; k < L; k++) {
            boolean iExt = (ext[k] == I_EXT);
            int itk = item[k];
            nxt.clear();
            for (int sl = 0; sl < cur.slotCount(); sl++) {
                if (!cur.occupied(sl)) continue;
                int key = cur.keyAt(sl); long acc = cur.valAt(sl);
                int pe = key >>> J_BITS, pj = key & J_MASK;
                int startE = iExt ? pe : pe + 1;
                int endE   = iExt ? Math.min(pe + 1, evCount) : evCount;
                for (int e = startE; e < endE; e++) {
                    int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
                    int startJ = (iExt && e == pe) ? pj + 1 : 0;
                    for (int j = startJ; j < p1 - p0; j++)
                        if (items[p0 + j] == itk) {
                            int pk = (e << J_BITS) | j;
                            if (!keepFirst || nxt.get(pk, Long.MIN_VALUE) == Long.MIN_VALUE) nxt.putMax(pk, acc + utils[p0 + j]);
                        }
                }
            }
            if (nxt.isEmpty()) { if (COUNT) matchMisses.increment(); return Long.MIN_VALUE; }
            IntLongHashMap tmp = cur; cur = nxt; nxt = tmp;     // swap frontiers
        }
        long best = Long.MIN_VALUE;
        for (int sl = 0; sl < cur.slotCount(); sl++) if (cur.occupied(sl) && cur.valAt(sl) > best) best = cur.valAt(sl);
        w.frontA = cur; w.frontB = nxt;                          // store back references (post-swap)
        return best;
    }

    // =====================================================================
    //  MATCHING / CANDIDATE GENERATION (used in the D_old enumeration phase)
    // =====================================================================

    /** Synthetic root VUL for seqIds in [lo,hi): (seqId, eventIdx=-1, itemIdx=-1, matchUtility=0). */
    private VerticalUtilityList syntheticRoot(int lo, int hi) {
        VerticalUtilityList vul = new VerticalUtilityList(hi - lo);
        for (int s = lo; s < hi; s++) vul.add(s, -1, -1, 0, 0);
        return vul;
    }

    private static final int J_BITS = 12, J_MASK = (1 << J_BITS) - 1;   // position encoding (e<<12)|j; j<4096

    /**
     * Build a multi-position child VUL: for each sequence, keep all non-dominated end positions of the
     * pattern extended by {@code z} (dedup by position, keep max utility). Required for the exact
     * max-measure: a parent position with lower utility may still yield a better extension at a later
     * step. {@code out.finalizeAggregates} at the end computes aggregate = Σ max per sequence (matches
     * oracle semantics).
     */
    private void buildInto(Workspace w, VerticalUtilityList parent, int z, boolean iExt, VerticalUtilityList out) {
        final int[] items = data.items, eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        final long[] utils = data.utils, rems = data.rems;
        final IntLongHashMap pos = w.posMap;
        int idx = 0;
        while (idx < parent.size) {
            final int s = parent.seqIds[idx];
            final int firstEv = seqEventStart[s];
            final int evCount = seqEventStart[s + 1] - firstEv;
            pos.clear();
            // gather all parent entries of sequence s (contiguous since parent is ordered by ascending seqId); for each position of z keep the MAX utility
            while (idx < parent.size && parent.seqIds[idx] == s) {
                int pe = parent.eventIdxs[idx], pj = parent.itemIdxs[idx];
                long pu = parent.matchUtils[idx];
                int startE = iExt ? pe : pe + 1;
                int endE   = iExt ? Math.min(pe + 1, evCount) : evCount;
                for (int e = startE; e < endE; e++) {
                    int ge = firstEv + e, p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
                    int startJ = (iExt && e == pe) ? pj + 1 : 0;
                    for (int j = startJ; j < p1 - p0; j++)
                        if (items[p0 + j] == z) pos.putMax((e << J_BITS) | j, pu + utils[p0 + j]);
                }
                idx++;
            }
            // emit the non-dominated end positions of sequence s
            for (int sl = 0; sl < pos.slotCount(); sl++) {
                if (!pos.occupied(sl)) continue;
                int key = pos.keyAt(sl), e = key >>> J_BITS, j = key & J_MASK;
                out.add(s, e, j, pos.valAt(sl), rems[eventItemStart[firstEv + e] + j]);
            }
        }
        out.finalizeAggregates();
    }

    private static final int[] EMPTY_INT = new int[0];

    /** Local candidate set C(α): {z adjacent to lastItem with weight >= θ} further filtered by LAPEU bound >= θ. */
    private int[] localCandidates(Workspace w, int lastItem, VerticalUtilityList vul, boolean iExt) {
        List<long[]> neighbors = (iExt ? enumDeucs.adjInEvent : enumDeucs.adjAfter).get(lastItem);
        if (neighbors == null) return EMPTY_INT;
        IntHashSet promising = w.promising; promising.clear();   // reuse (no per-node allocation)
        for (long[] ny : neighbors)
            if (ny[1] >= enumThreshold) promising.add((int) ny[0]);
        if (promising.isEmpty()) return EMPTY_INT;

        final int[] items = data.items, eventItemStart = data.eventItemStart, seqEventStart = data.seqEventStart;
        final long[] utils = data.utils, rems = data.rems;
        IntLongHashMap lapeu = w.lapeu; lapeu.clear();           // reuse
        for (int idx = 0; idx < vul.size; idx++) {
            final int eSeqId = vul.seqIds[idx], eEventIdx = vul.eventIdxs[idx], eItemIdx = vul.itemIdxs[idx];
            final long eMatchUtil = vul.matchUtils[idx];
            final int firstEv = seqEventStart[eSeqId];
            final int evCount = seqEventStart[eSeqId + 1] - firstEv;
            int startE = iExt ? eEventIdx : eEventIdx + 1;
            int endE   = iExt ? Math.min(eEventIdx + 1, evCount) : evCount;
            for (int k = startE; k < endE; k++) {
                int ge = firstEv + k;
                int p0 = eventItemStart[ge], p1 = eventItemStart[ge + 1];
                int startJ = (iExt && k == eEventIdx) ? eItemIdx + 1 : 0;
                for (int j = startJ; j < p1 - p0; j++) {
                    int pos = p0 + j;
                    int z = items[pos];
                    if (promising.contains(z))
                        lapeu.addTo(z, eMatchUtil + utils[pos] + rems[pos]);
                }
            }
        }
        int[] prom = promising.toArray();
        int cnt = 0;
        for (int z : prom) if (lapeu.get(z, 0L) >= enumThreshold) prom[cnt++] = z;
        int[] cand = java.util.Arrays.copyOf(prom, cnt);
        java.util.Arrays.sort(cand);
        return cand;
    }

    // =====================================================================
    //  CLASSIFICATION: promote SHS->HS
    // =====================================================================
    /** A maximum period equal to the bound is regular. */
    private boolean regular(int maxPer) { return FAULT == 27 ? maxPer < maxReg : maxPer <= maxReg; }

    private void classify() {
        highUtility.clear();
        bufferedN = 0;
        final int n = data.numSequences;
        // A seeded pattern's fixed period grows as batches land: a new occurrence turns the current
        // tail into an inner gap. Once it passes ρ·N_final the pattern is irregular at this batch and
        // at every later one, so it is dropped here rather than carried to the end. Patterns still
        // short on UTILITY stay, and that is the retention this must not disturb.
        if (evictPermanentlyIrregular) {
            int bound = finalMaxReg();
            if (bound != Integer.MAX_VALUE) {
                // The test is the FLOOR max(pi, n - lastSeqId) (0-based ids), not pi alone. Silence raises it: on the
                // next recurrence the current gap crystallizes into an inner period at least that
                // long, and with no recurrence the tail itself keeps growing. Either way the floor
                // is monotone, so a pattern whose floor has passed the bound is irregular in every
                // future, recurrence or not -- and there is nothing to wait for.
                int w = 0;
                for (int i = 0; i < pats.length; i++) if (pats[i].trueMaxPer(n) <= bound) pats[w++] = pats[i];
                if (w < pats.length) {
                    evictedIrregular += pats.length - w;
                    pats = java.util.Arrays.copyOf(pats, w);
                    trieRoot = null;                    // the maintenance trie indexes pats
                }
            }
        }
        for (Pat p : pats) {
            if (p.lastSeqId == -1) continue;
            int trueMaxPer = p.trueMaxPer(n);
            if (!regular(trueMaxPer)) continue;                 // irregular -> discard from output (Corollary 2)
            if (p.utility >= minUtil)
                highUtility.put(formatPattern(p.ext, p.item), new long[]{p.utility, trueMaxPer});
            else if (p.utility >= bufferThreshold) bufferedN++; // count only; do NOT materialize a String per SHS
        }
        enforceMemoryBudget(n);
    }

    /**
     * Give up tracked patterns, worst-first, until the heap is back inside the budget.
     *
     * <p>The retention thresholds tried before this one all required a number about the future that
     * nobody can supply. This one requires none. The fixed period IS how much the database must still
     * grow before a pattern can be regular, so ordering by it descending ranks patterns by how far
     * off that point is, and the order holds whatever the feed does next. The budget then says where
     * to stop, and it states a fact about the machine rather than a claim about the data.
     *
     * <p>Currently-qualifying patterns are never touched. They are the answer; dropping one would
     * change the result rather than the footprint, and this must only ever cost memory.
     *
     * <p>The reading is deliberately taken after the answer is built, when the transient enumeration
     * structures are gone and what remains is close to the resident set. It cannot be exact, since a
     * collection may not have run, so the budget behaves as a high-water mark to stay under rather
     * than a hard allocation ceiling.
     */
    private void enforceMemoryBudget(int n) {
        if (memoryBudgetMB <= 0 || pats.length == 0) return;
        Runtime rt = Runtime.getRuntime();
        if ((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0) <= memoryBudgetMB) return;

        Pat[] keep = pats.clone();
        // Descending FLOOR max(pi, n - lastSeqId) (0-based ids): the fixed period says how much growth a pattern
        // needs, and the silence since its last occurrence is the floor of every inner period a
        // recurrence could now create -- so together they rank exactly how far each pattern's
        // chance lies, under every future the feed might have.
        java.util.Arrays.sort(keep, (a, b) -> Integer.compare(b.trueMaxPer(n), a.trueMaxPer(n)));
        int survivors = keep.length;
        for (int i = 0; i < keep.length && survivors > highUtility.size(); i++) {
            Pat p = keep[i];
            boolean answering = p.lastSeqId != -1 && p.trueMaxPer(n) <= maxReg && p.utility >= minUtil;
            if (answering) continue;                       // part of the result, not a cache
            keep[i] = null;
            survivors--;
            int f = p.trueMaxPer(n);
            if (f < minEvictedFloor) minEvictedFloor = f;
            if ((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0) <= memoryBudgetMB) break;
        }
        if (survivors == keep.length) return;              // nothing could be given up

        Pat[] next = new Pat[survivors];
        int w = 0;
        for (Pat p : keep) if (p != null) next[w++] = p;
        evictedIrregular += pats.length - survivors;
        pats = next;
        trieRoot = null;                                   // the maintenance trie indexes pats
    }

    /** Canonical pattern key {@code <(i i)(i)>}: items in the same itemset separated by a space, a new itemset by ")(". */
    private static String formatPattern(int[] ext, int[] item) {
        StringBuilder sb = new StringBuilder("<(");
        for (int k = 0; k < item.length; k++) {
            if (k > 0 && ext[k] == S_EXT) sb.append(")(");
            else if (k > 0) sb.append(' ');
            sb.append(item[k]);
        }
        return sb.append(")>").toString();
    }

    private void recomputeThresholds(long batchUtil, long prevUD, int batchSize, int prevN) {
        minUtil = (long) Math.ceil(minUtilRatio * data.totalDbUtility);
        maxReg  = absoluteMaxReg > 0 ? absoluteMaxReg : (int) (maxRegRatio * data.numSequences);
        // Mine later batches only as deep as the budget has shown it can keep. Anything past the
        // emergent bound would be evicted on arrival, so enumerating it is pure cost. Monotone by
        // construction: the bound is a running minimum, so it can only tighten.
        if (memoryBudgetMB > 0) seedMaxReg = Math.min(horizonMaxReg, emergentBound());
        double bufferFactor = buffer.computeBufferFactor(batchUtil, prevUD, batchSize, prevN, minUtilRatio);
        bufferThreshold = bufferFactor * minUtil;
    }

    // =====================================================================
    //  PARALLELISM (coarse-grained) + UTILITIES
    // =====================================================================
    private ForkJoinPool pool() {
        if (pool == null) pool = new ForkJoinPool(Math.max(1, numThreads));
        return pool;
    }

    private void runParallelIndexed(int n, IntConsumer body) {
        if (numThreads <= 1 || n <= 1) { for (int i = 0; i < n; i++) body.accept(i); return; }
        try { pool().submit(() -> IntStream.range(0, n).parallel().forEach(body)).get(); }
        catch (Exception e) { propagate(e); }
    }

    private static void propagate(Exception e) {
        Throwable c = (e.getCause() != null) ? e.getCause() : e;
        if (c instanceof RuntimeException) throw (RuntimeException) c;
        if (c instanceof Error) throw (Error) c;
        throw new RuntimeException(c);
    }

    @Override public void close() {
        if (pool != null) { pool.shutdown(); pool = null; }
        if (CHUNK_LOG && chunkLogLines != null) {
            System.out.print("# chunk log of " + label + " (instance " + chunkLogInstance + ", " + numThreads + " threads)\n" + chunkLogLines);
            System.out.flush();
            chunkLogLines = null;
        }
    }

    @Override public void hintTotalSequences(int totalN) { this.hintedTotalN = totalN; }

    private void sampleMemory() {
        Runtime rt = Runtime.getRuntime();
        double mb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0);
        if (mb > peakMB) peakMB = mb;
    }

    /**
     * What happens to the anchor after a query. The anchor is the prefix whose tracked set is known to
     * cover every regular pattern of utility at least θ₀ on it; discovery mines everything after it.
     * <ul>
     *   <li>{@link #ANCHOR_KEEP} (default, the reported behaviour): the anchor stays at the seeding
     *       prefix, so every query re-mines the whole increment since seeding.</li>
     *   <li>{@link #ANCHOR_RESET}: after the query the answer is exact, so the set of regular patterns
     *       with utility at least minUtil on the current prefix is exactly the answer. That makes the
     *       current prefix a valid anchor with θ₀ = minUtil: the tracked set shrinks to the answer, the
     *       raw increment is dropped, and the next query mines only the data since this one.</li>
     * </ul>
     * Both are exact; they differ in cost only. Measured: resetting makes later windows small, their
     * discovery threshold small and their candidate sets explode, so ANCHOR_RESET is kept for the
     * exactness tests and is not the policy of the measurement campaign.
     */
    public static final int ANCHOR_KEEP = 0, ANCHOR_RESET = 1;
    public int anchorPolicy = ANCHOR_KEEP;

    /**
     * Use the integer discovery threshold {@code minUtil - ceil(θ₀) + 1} (default) instead of {@code minUtil - θ₀}.
     * A pattern the anchor does not cover has anchor utility at most ceil(θ₀) - 1, because utilities
     * are integers, so its increment utility is at least the tighter value. With λ <= 1 the threshold is at
     * least 1 at every query, since minUtil never falls below its value at the anchor. With λ > 1, θ₀ can
     * exceed minUtil and the threshold can be 0 or negative; see {@link #discoveryCannotAnswer()}. False keeps
     * the looser threshold, as a control only.
     */
    public boolean integerDiscoveryThreshold = true;

    /** Queries answered by a full re-mine because no positive discovery threshold exists (θ₀ > minUtil). */
    public int thresholdFallbacks = 0;

    /** The utility a pattern the anchor does not cover must reach in the window to qualify now; mining starts at this value. */
    private long discoveryThreshold() {
        return integerDiscoveryThreshold ? minUtil - (long) Math.ceil(seedThreshold0) + 1
                : (long) Math.ceil(minUtil - seedThreshold0);
    }

    /**
     * True when a qualifying pattern may be neither tracked nor present in the window. With the integer threshold tau < 1
     * means ceil(θ₀) > minUtil: a pattern with anchor utility in [minUtil, ceil(θ₀)) qualifies already, was never seeded,
     * and need not occur in the window at all, so mining the window cannot find it at any threshold. The query is then
     * answered by one full re-mine of the database. It holds for a query right after seeding too (empty window).
     */
    private boolean discoveryCannotAnswer() {
        return FAULT != 25 && FAULT != 26 && minUtil - (long) Math.ceil(seedThreshold0) + 1 < 1;
    }

    /**
     * Tell the engine that the discovery window is a suffix of the database (it always is: the raw
     * increment since the anchor), so it may prune on the leading-gap lower bound and filter items by
     * the trailing gap. See {@link AlgoRHUSPMinerParallel#windowIsSuffix}.
     */
    public boolean suffixWindowPrune = false;

    /**
     * Before rebuilding a fresh candidate's state over the whole database, reject it when the
     * sequences containing all of its items already leave a gap above the regularity bound. Those
     * sequences are a superset of the candidate's occurrences, so its maximum period is at least that
     * gap: it is irregular now and, by the non-decrease of the maximum period, forever. Exact, and it
     * needs only the posting-list intersection the rebuild computes anyway.
     */
    public boolean rebuildGapFilter = false;
    public int lastQueryGapRejected;

    /**
     * Deliberate defects for checking that the query-schedule probe can fail (0 = none). Never set
     * outside that probe. 1: discovery threshold one unit too high; 2: anchor reset also drops
     * about one answer pattern in ten (chosen by a hash of its items), breaking the coverage invariant; 3: fresh candidates are
     * rebuilt from the increment only, so their utility and periods ignore the anchor prefix; 4: an aborted
     * cost-capped discovery leaves its half-built candidates in the tracked set (measured harmless: each
     * candidate is either fully rebuilt or untouched, and untouched ones carry no last occurrence and
     * are evicted at the next classification); 5: an aborted discovery skips the fallback re-mine; 6: an aborted discovery
     * also keeps candidates whose rebuild was still in progress; 8: the whole-database inverted index misses
     * the last sequence of each extension; 7: a query skipped by the window backoff
     * answers from the stale maintained set instead of re-mining; 9: the fused seed loses the batches that arrived
     * before the first query; 10: a query the reserve refuses answers from the stale maintained set instead of
     * re-mining; 11: an aborted attempt is not charged to the reserve (exact answers; caught by the reserve check);
     * 12: with reserveCapBudget, the budget ignores the reserve (full budget whenever the reserve reaches the floor);
     * 13: with reserveCapBudget, the logged budget is capped but the deadline keeps the full budget (both caught by
     * the reserve check); 14: the bound selector never skips; 16: a skip of the bound selector is charged to the reserve
     * like an aborted attempt (both exact; caught by the reserve check); 15: {@link HeavyBound} returns 2^d with repeated
     * items ignored (caught by the brute-force bound check); 20: with {@link #rescanRegularity}, the last new occurrence of a
     * pattern in a batch is dropped from its list; 21: with {@link #rescanRegularity}, the lists built after seeding miss the
     * first chunk of D_old (both caught by test.RescanCheck); 22: the maintenance merge loses the gap between two chunks;
     * 23: the trie traversal's dominance memo keys on the trie node alone, ignoring the end event; 24: the rematch frontier keeps the
     * first utility reaching a position instead of the largest (22-24 caught by test.EmbeddingEnumerationCheck); 25: the discovery
     * threshold loses its +1 and a non-positive threshold skips discovery silently (the behaviour before the fix); 26: the
     * threshold keeps its +1 but a non-positive one still skips discovery silently; 27: a pattern whose maximum period equals the
     * bound is rejected (25-27 caught by the answers of test.EmbeddingEnumerationCheck); 28: the threshold loses its +1 alone,
     * which costs work but no pattern (caught by that check's threshold comparison).
     */
    public static int FAULT = 0;

    /**
     * Choose, at each query, between discovery from the anchor and a full re-mine. The decisive
     * quantity is r = tau * |W| / U(W): the discovery threshold measured in average sequences of the
     * window W since the anchor. A small r means a single sequence can clear the window's threshold,
     * and the number of qualifying subsequences grows exponentially; a large r leaves few candidates.
     * Discovery runs when r >= {@link #selectorKappa}; otherwise the whole database is re-mined, the
     * anchor and the tracked set are left as they are, and the window keeps growing toward kappa.
     * After a discovery whose window covers at least {@link #reanchorFraction} of the database the
     * anchor moves to the current prefix. Every choice returns the exact answer, so a wrong choice
     * costs time, never patterns.
     */
    /**
     * Cost-capped discovery with exact fallback. The first query re-mines the whole database and
     * records its cost F. Every later query runs discovery from the anchor under a budget of
     * {@link #budgetFactor} times the last re-mine cost; if discovery overruns the budget or the heap,
     * all of its candidates are discarded before they touch the tracked set and the whole database
     * is re-mined instead. Each query is exact whatever the budget; the budget bounds only the cost,
     * at min(K, c*F_last + F) per query. Unrelated to {@link #memoryBudgetMB}, which narrows the
     * guaranteed pattern class.
     */
    public boolean costCapped = false;
    public double budgetFactor = 1.0;
    public int abortedQueries = 0;
    /** Keep the candidates whose state was fully rebuilt when a cost-capped discovery is aborted. */
    public boolean keepRebuiltOnAbort = false;
    /**
     * Attempt discovery only when budgetFactor * F_last >= 2 * the fixed overhead of the last attempt.
     * Not used by the campaign policy (bud3): aborted attempts cost about the whole budget, so the gate
     * never closes; kept for the exactness tests.
     */
    public boolean gateByOverhead = false;
    /** False skips the engine's GC-based memory reset on the query path (discovery and full re-mine). */
    public boolean measureMemoryOnQuery = true;
    /** After an aborted attempt with window |W_a|, re-mine directly until the window reaches 2|W_a|. */
    public boolean windowBackoff = false;
    /** Scale the last re-mine cost by the growth in sequences: F_hat = F_last * N / N_last. */
    public boolean scaleFhatByN = false;
    /** Abort discovery once the used heap exceeds this fraction of the maximum heap (0 = off). */
    public double heapGuardFraction = 0;
    /** Judge the heap guard on the live heap: on a breach collect once, abort only if still above (see the engine's valve). */
    public boolean heapGuardLive = false;
    /** Seed at the first query, over the whole prefix, instead of at the old part (see fusedSeedAnswer). */
    public boolean fusedSeed = false;
    /**
     * Pay every discovery attempt from a reserve (microseconds). The first attempt is advanced its own budget; a later
     * attempt runs only when the reserve holds its budget, otherwise the whole database is re-mined. A completed attempt
     * adds F_hat minus its cost, an aborted one subtracts its cost (everything but the fallback re-mine), and every
     * query after the first adds reserveEps * F_hat. Total cost is then at most the run's own re-mine cost plus
     * reserveEps * sum F_hat plus one attempt plus the largest overrun of a budget, over the whole schedule.
     */
    public boolean reserveGate = false;
    public double reserveEps = 0.10;
    /**
     * With the reserve: give an attempt the budget min(c * F_hat, reserve) instead of refusing it whenever the reserve
     * holds less than c * F_hat. An attempt runs when that budget is positive and at least min(2 * overhead of the last
     * attempt, c * F_hat), the rule of gateByOverhead. No attempt can then spend more than the reserve plus its overrun,
     * so the bound of the reserve holds unchanged, and the gate refuses only while the reserve is below the floor.
     */
    public boolean reserveCapBudget = false;
    /** Per query, read by the probes: the budget the attempt got and the floor it had to reach (us; 0 = no attempt). */
    public long lastAttemptBudgetUs, lastFloorUs;
    private long reserveUs = 0;
    private boolean reserveOpened = false;
    /** Per query, read by the probes: F_hat, the charge (attempt cost, completed or aborted), the reserve after the query (us). */
    public long lastFhatUs, lastChargeUs, lastReserveUs;
    public boolean lastQueryGated;
    /**
     * bud3rbx: before the reserve gate, skip an attempt whose output lower bound (see {@link HeavyBound}) exceeds what
     * selectorRate patterns per second can output within c * F_hat; the query is then re-mined (action 6) without
     * opening, charging or refusing the reserve, and the window backoff is left as it is. The bound only removes attempts
     * that could not finish within c * F_hat when selectorRate is at least the miner's output rate, and fewer attempts
     * leave the cost bound of the reserve unchanged.
     */
    public boolean boundSelector = false;
    public double selectorRate = 0;                               // patterns per second, measured once per machine
    /** Per query, read by the probes: log2 of the bound (NaN: not computed or no form applies), its form, the selector's time. */
    public double lastBoundLog2 = Double.NaN;
    public char lastBoundForm = ' ';
    /**
     * bud3rbw: bud3rbx with a window gate. At a query whose window has n >= 2B sequences (B = seedMaxReg) no form of the
     * bound applies ({@link HeavyBound#windowGated}), so the selector answers "no skip" without computing it. From the first
     * batch that makes n >= 2B the bookkeeping for the selector pauses until the next anchor reset: the window only grows
     * between resets and seedMaxReg never rises, so no later query before the reset can have n < 2B. A query that finds the
     * bookkeeping paused and n < 2B throws instead of computing a bound from incomplete bookkeeping. Fault 17: the reset
     * leaves the bookkeeping paused.
     */
    public boolean windowGate = false;
    /** Control (-sgc): the seed's engine measures memory, so it collects garbage inside the seed's time, as before 2026-11-21. */
    public boolean seedMeasuresMemory = false;
    private boolean selectorBookPaused = false;
    /** Per query, read by the probes: whether the window gate answered for the selector, and the B it compared with. */
    public boolean lastBoundGated;
    public int lastSelectorB;
    public long lastSelectorUs;
    private final List<Long> windowSeqUtil = new ArrayList<>();             // utility of each sequence of increments
    private final Map<Integer, Integer> windowItemSeqs = new java.util.HashMap<>();    // item -> window sequences that contain it
    private long selectorBookNanos = 0;                                     // bookkeeping time since the last query
    private List<List<int[]>> deferredPrefix = null;
    /**
     * Heap readings of the last cost-capped attempt, in MB (-1 = not taken): the guard, the raw reading
     * when the attempt started and when it was aborted, and the reading after the collection that follows
     * every abort; the collections the live guard forced; and the abort cause ("heap", "deadline", "oom"
     * or ""). Read by the probes; they change no decision.
     */
    public long lastHeapGuardMb, lastHeapStartMb = -1, lastHeapAbortMb = -1, lastHeapLiveAfterAbortMb = -1;
    public int lastHeapValveCollections;
    public String lastAbortCause = "";
    private int lastRemineN = 0;
    private int backoffUntilWindow = 0;
    private long lastOverheadNanos = 0;
    private long attemptWorkNanos = 0;                            // mining + rebuild time of the current attempt
    private boolean[] pendingDone = null;
    public int lastQueryKept;
    /** Phase split of the last cost-capped attempt (ms), read by the probes; abort phase "mining", "rebuild" or "". */
    public long lastAttemptMs, lastAttemptLoadMs, lastAttemptPreprocessMs, lastAttemptEnumMs, lastAttemptRebuildMs, lastBudgetMs;
    public String lastAttemptAbortPhase = "";
    private volatile AlgoRHUSPMinerParallel lastDiscoveryEngine;
    private long lastRemineNanos = -1;
    private long discoveryDeadlineNanos = Long.MAX_VALUE;
    private List<Pat> pendingFresh = null;                        // FAULT 4 only
    /** Test hook: abort every cost-capped discovery halfway through the state rebuild. */
    public static boolean FORCE_REBUILD_ABORT = false;
    /** Test hook: abort in the middle of one candidate's rebuild, leaving it half-built (FAULT 6 target). */
    public static boolean FORCE_MID_CANDIDATE_ABORT = false;
    public static final java.util.concurrent.atomic.AtomicInteger HALF_BUILT = new java.util.concurrent.atomic.AtomicInteger();
    /** Aborts by phase, for checking that a test reached the path it targets. */
    public static final java.util.concurrent.atomic.AtomicInteger ABORTS_IN_MINING = new java.util.concurrent.atomic.AtomicInteger(),
            ABORTS_IN_REBUILD = new java.util.concurrent.atomic.AtomicInteger();

    /** Thrown when cost-capped discovery overruns its budget outside the engine. */
    private static final class BudgetExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
        BudgetExceeded() { super("DISCOVERY_BUDGET", null, false, false); }
    }

    /**
     * The selector by r = tau * |W| / U(W) against selectorKappa (policy "sel"). Not the campaign policy:
     * the cost of discovery is not monotone in r across datasets (the same r wins on one dataset and loses
     * on another), so the cost-capped policy replaced it; kept for the exactness tests.
     */
    public boolean adaptiveQuery = false;
    public double selectorKappa = 50.0;
    public double reanchorFraction = 0.5;
    public int lastQueryAction;                 // 0 = discovery, 1 = full re-mine, 2 = discovery aborted then
                                                // full re-mine, 3 = skipped (re-mine), 4 = fused seed, -1 = nothing to do
    public double lastQueryR;
    private final List<List<int[]>> allRaw = new ArrayList<>();   // references, for the full re-mine
    private long incrementUtility = 0;                             // U(W) since the anchor

    /** Per-query instrumentation of the last reconciliation (probe use). */
    public long lastQueryMineMs, lastQueryRebuildMs, lastQueryThreshold;
    public int lastQueryCandidates, lastQueryFresh, lastQueryIncrementSeqs;

    /** Querying the result triggers the reconciliation when {@link #discoverExact} is on (exact on demand). */
    @Override public Map<String, long[]> getHighUtilityPatterns() {
        if (deferredPrefix != null) {
            long t0 = System.currentTimeMillis();
            fusedSeedAnswer();
            discMs += System.currentTimeMillis() - t0;
            reconciled = true;
        } else if (discoverExact && !reconciled && initialized && discoveryCannotAnswer()) {
            long t0 = System.currentTimeMillis();
            answerByFullRemine();
            discMs += System.currentTimeMillis() - t0;
            reconciled = true;
        } else if (discoverExact && !reconciled && costCapped) {
            long t0 = System.currentTimeMillis();
            cappedAnswer();
            discMs += System.currentTimeMillis() - t0;
            reconciled = true;
        } else if (discoverExact && !reconciled && adaptiveQuery) {
            long t0 = System.currentTimeMillis();
            selectAndAnswer();
            discMs += System.currentTimeMillis() - t0;
            reconciled = true;
        } else if (discoverExact && !reconciled) {
            long t0 = System.currentTimeMillis();
            reconcile();
            if (anchorPolicy == ANCHOR_RESET) resetAnchor();
            discMs += System.currentTimeMillis() - t0;
            reconciled = true;
        }
        return highUtility;
    }

    /**
     * Fused seed: seed the whole prefix now, at its own threshold, and answer the first query from it. With
     * buffer factor 1 the seed threshold is minUtil, and the seed keeps every pattern of utility at least that
     * whose floor is within the bound, so classify() reads the exact answer off the tracked set. Seeding at this
     * prefix sets the same invariant as seeding at the old part would if the old part were this prefix, so later
     * queries run as under bud3. The seed's time is the cost reference F for the budget of later queries: in seed
     * mode with the floor prune the search is the full re-mine's search plus nodes that die before having children.
     */
    private void fusedSeedAnswer() {
        List<List<int[]>> prefix = deferredPrefix;
        deferredPrefix = null;
        lastQueryCandidates = lastQueryFresh = lastQueryGapRejected = 0;
        lastQueryIncrementSeqs = 0; lastQueryR = 0; lastQueryKept = 0; lastQueryRebuildMs = 0;
        lastAttemptMs = lastAttemptLoadMs = lastAttemptPreprocessMs = lastAttemptEnumMs = lastAttemptRebuildMs = lastBudgetMs = 0;
        lastAttemptAbortPhase = "";
        lastHeapGuardMb = 0; lastHeapStartMb = lastHeapAbortMb = lastHeapLiveAfterAbortMb = -1;
        lastHeapValveCollections = 0; lastAbortCause = "";
        long t = System.nanoTime();
        seedNow(prefix, minUtilRatio, maxRegRatio);
        lastRemineNanos = System.nanoTime() - t;
        lastRemineN = data.numSequences;
        lastQueryMineMs = lastRemineNanos / 1_000_000;
        lastQueryThreshold = minUtil;
        lastQueryCandidates = pats.length;
        lastQueryAction = 4;
        if (discoveryCannotAnswer()) answerByFullRemine();              // λ > 1: the seed misses patterns in [minUtil, θ₀)
    }

    /** Bytes of this miner's own flat copy of the sequences: allocated array lengths, not only the used part. */
    public long dataCopyBytes() {
        return 4L * data.items.length + 8L * data.utils.length + 8L * data.rems.length
                + 4L * data.eventItemStart.length + 4L * data.seqEventStart.length;
    }

    /** Answer the query by one full re-mine; the anchor, the tracked set and the window are left as they are. */
    private void answerByFullRemine() {
        lastQueryMineMs = lastQueryRebuildMs = 0;
        lastQueryFresh = lastQueryGapRejected = 0;
        lastQueryIncrementSeqs = increments.size();
        lastQueryAction = 1;
        thresholdFallbacks++;
        fullRemine();
        lastQueryThreshold = discoveryThreshold();                      // reported as it was: below 1
    }

    /** Query-time reconciliation (2-part split): mine ALL increments at θ_disc = minUtil − ⌈θ₀⌉ + 1. */
    private void reconcile() {
        lastQueryMineMs = lastQueryRebuildMs = lastQueryThreshold = 0;
        lastQueryCandidates = lastQueryFresh = lastQueryGapRejected = 0;
        lastQueryIncrementSeqs = increments.size();
        if (increments.isEmpty()) return;
        long threshold = discoveryThreshold();
        if (FAULT == 25) threshold = (long) Math.ceil(minUtil - seedThreshold0);
        if (FAULT == 28) threshold -= 1;
        if (FAULT == 1) threshold += 1;
        lastQueryThreshold = threshold;
        if (threshold <= 0 && (FAULT == 25 || FAULT == 26)) return;     // FAULT 25, 26: skip silently
        // The looser control threshold can be 0 where the integer one is 1; mining at 1 finds the same patterns.
        discoverFrom(increments, Math.max(1, threshold));
    }

    /** The adaptive query: discovery from the anchor or a full re-mine, by r against kappa. */
    private void selectAndAnswer() {
        lastQueryMineMs = lastQueryRebuildMs = lastQueryThreshold = 0;
        lastQueryCandidates = lastQueryFresh = lastQueryGapRejected = 0;
        lastQueryIncrementSeqs = increments.size();
        if (increments.isEmpty()) { lastQueryAction = -1; lastQueryR = 0; return; }
        long tau = minUtil - (long) Math.ceil(seedThreshold0) + 1;
        lastQueryR = incrementUtility > 0 ? (double) tau * increments.size() / incrementUtility : 0;
        if (lastQueryR >= selectorKappa) {
            lastQueryAction = 0;
            reconcile();
            if (increments.size() >= reanchorFraction * data.numSequences) { resetAnchor(); incrementUtility = 0; }
        } else {
            lastQueryAction = 1;
            fullRemine();
        }
    }

    /** Cost-capped discovery with exact fallback; see {@link #costCapped}. */
    private void cappedAnswer() {
        lastFhatUs = lastChargeUs = 0; lastQueryGated = false; lastReserveUs = reserveUs;
        lastAttemptBudgetUs = lastFloorUs = 0;
        lastBoundLog2 = Double.NaN; lastBoundForm = ' '; lastBoundGated = false; lastSelectorB = 0;
        lastSelectorUs = selectorBookNanos / 1000; selectorBookNanos = 0;
        lastQueryMineMs = lastQueryRebuildMs = lastQueryThreshold = 0;
        lastQueryCandidates = lastQueryFresh = lastQueryGapRejected = 0;
        lastQueryIncrementSeqs = increments.size();
        long tau = minUtil - (long) Math.ceil(seedThreshold0) + 1;
        lastQueryR = incrementUtility > 0 ? (double) tau * increments.size() / incrementUtility : 0;
        if (increments.isEmpty()) { lastQueryAction = -1; return; }
        lastQueryKept = 0;
        lastAttemptMs = lastAttemptLoadMs = lastAttemptPreprocessMs = lastAttemptEnumMs = lastAttemptRebuildMs = lastBudgetMs = 0;
        lastAttemptAbortPhase = "";
        lastHeapGuardMb = 0; lastHeapStartMb = lastHeapAbortMb = lastHeapLiveAfterAbortMb = -1;
        lastHeapValveCollections = 0; lastAbortCause = "";
        if (lastRemineNanos < 0) { lastQueryAction = 1; fullRemine(); return; }
        double fhat = scaleFhatByN && lastRemineN > 0
                ? (double) lastRemineNanos * data.numSequences / lastRemineN : lastRemineNanos;
        lastFhatUs = (long) (fhat / 1000);
        try {
            if (gateByOverhead && budgetFactor * lastRemineNanos < 2.0 * lastOverheadNanos) {
                lastQueryAction = 3;                                    // not worth trying: re-mine directly
                fullRemine();
                return;
            }
            if (windowBackoff && increments.size() < backoffUntilWindow) {
                lastQueryAction = 3;                                    // backing off: the window has not doubled yet
                if (FAULT != 7) fullRemine();                           // FAULT 7: skip the re-mine, answer from the stale set
                return;
            }
            if (boundSelector && boundSkips()) {
                lastQueryAction = 6;                                    // the bound says the attempt cannot finish: re-mine
                if (FAULT == 16) {                                      // FAULT 16: the skip is charged like an aborted attempt
                    if (!reserveOpened) { reserveUs += (long) (budgetFactor * lastFhatUs); reserveOpened = true; }
                    reserveUs -= (long) (budgetFactor * lastFhatUs);
                }
                fullRemine();
                return;
            }
            if (reserveGate) {
                long budgetUs = (long) (budgetFactor * lastFhatUs);
                if (!reserveOpened) { reserveUs += budgetUs; reserveOpened = true; }   // the first attempt is advanced
                long fullUs = budgetUs;
                boolean pay;
                if (reserveCapBudget) {
                    lastFloorUs = 2 * lastOverheadNanos / 1000;
                    if (FAULT != 12) budgetUs = Math.min(fullUs, reserveUs);  // FAULT 12: the budget ignores the reserve
                    long need = Math.min(lastFloorUs, fullUs);
                    pay = FAULT == 12 ? reserveUs > 0 && reserveUs >= need : budgetUs > 0 && budgetUs >= need;
                } else {
                    pay = reserveUs >= budgetUs;
                }
                if (!pay) {
                    lastQueryAction = 5;                                // the reserve cannot pay this attempt: re-mine
                    lastQueryGated = true;
                    if (FAULT != 10) fullRemine();                      // FAULT 10: answer from the stale set
                    return;
                }
                lastAttemptBudgetUs = budgetUs;
                if (reserveCapBudget) {                                 // FAULT 13: the deadline keeps the full budget
                    attemptAndFallBack(1000.0 * (FAULT == 13 ? fullUs : budgetUs));
                    return;
                }
            }
            attemptAndFallBack(budgetFactor * fhat);
        } finally {
            if (reserveGate) reserveUs += (long) (reserveEps * lastFhatUs);
            lastReserveUs = reserveUs;
        }
    }

    /**
     * The selector's decision: log2 of the bound over the current window against log2(selectorRate * c * F_hat), F_hat in
     * seconds. No form of the bound applies: no skip. Records the bound, its form and the selector's time.
     */
    private boolean boundSkips() {
        long t = System.nanoTime();
        long theta = discoveryThreshold();
        if (windowGate) {
            lastSelectorB = seedMaxReg;
            boolean gated = HeavyBound.windowGated(increments.size(), seedMaxReg);
            if (GATE_CROSS_CHECK) crossCheckGate(gated, theta);
            if (gated) {
                lastBoundGated = true;
                lastSelectorUs += (System.nanoTime() - t) / 1000;
                return false;
            }
            if (selectorBookPaused)
                throw new IllegalStateException("bud3rbw: selector bookkeeping is paused but the window has " + increments.size()
                        + " sequences, below 2 * " + seedMaxReg + "; the bound would be computed from incomplete bookkeeping");
        }
        HeavyBound.Result r = HeavyBound.window(increments, windowSeqUtil, windowItemSeqs, theta, seedMaxReg);
        boolean skip = false;
        if (r != null) {
            lastBoundLog2 = r.log2;
            lastBoundForm = r.form;
            double cap = Math.log(selectorRate * budgetFactor * lastFhatUs / 1e6) / Math.log(2);
            skip = FAULT != 14 && r.log2 > cap;                         // FAULT 14: never skip
        }
        lastSelectorUs += (System.nanoTime() - t) / 1000;
        return skip;
    }

    /** Tests only (-DgateCrossCheck): every bud3rbw selector query recomputes the bound from the raw window. */
    public static boolean GATE_CROSS_CHECK = false;
    /** Counters of the cross-check: queries checked (gated, not gated), disagreements; resets met with the bookkeeping paused. */
    public static final java.util.concurrent.atomic.AtomicInteger GATE_CHECKED_GATED = new java.util.concurrent.atomic.AtomicInteger(),
            GATE_CHECKED_OPEN = new java.util.concurrent.atomic.AtomicInteger(),
            GATE_DISAGREE = new java.util.concurrent.atomic.AtomicInteger(),
            GATE_RESETS_PAUSED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Recompute the bound with bookkeeping built afresh from {@link #increments}. A gated query must have no bound; an open
     * query must get the same bound from the kept bookkeeping (unless it is paused, which the caller then refuses).
     */
    private void crossCheckGate(boolean gated, long theta) {
        List<Long> u = new ArrayList<>();
        Map<Integer, Integer> items = new java.util.HashMap<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (List<int[]> seq : increments) {
            long s = 0; seen.clear();
            for (int[] ev : seq) for (int k = 0; k < ev.length; k += 2) { s += ev[k + 1]; seen.add(ev[k]); }
            u.add(s);
            for (int x : seen) items.merge(x, 1, Integer::sum);
        }
        HeavyBound.Result fresh = HeavyBound.window(increments, u, items, theta, seedMaxReg);
        if (gated) {
            GATE_CHECKED_GATED.incrementAndGet();
            if (fresh != null) GATE_DISAGREE.incrementAndGet();
        } else if (!selectorBookPaused) {
            GATE_CHECKED_OPEN.incrementAndGet();
            HeavyBound.Result kept = HeavyBound.window(increments, windowSeqUtil, windowItemSeqs, theta, seedMaxReg);
            boolean same = fresh == null ? kept == null : kept != null && kept.form == fresh.form && kept.log2 == fresh.log2;
            if (!same) GATE_DISAGREE.incrementAndGet();
        }
    }

    /** One cost-capped attempt from the anchor, given budgetNanos; on an abort the whole database is re-mined. */
    private void attemptAndFallBack(double budgetNanos) {
        long attemptStart = System.nanoTime();
        long attemptStartEpoch = System.currentTimeMillis();
        attemptWorkNanos = 0;
        lastDiscoveryEngine = null;
        lastAttemptMs = lastAttemptLoadMs = lastAttemptPreprocessMs = lastAttemptEnumMs = lastAttemptRebuildMs = 0;
        lastAttemptAbortPhase = "";
        lastBudgetMs = (long) budgetNanos / 1_000_000;
        lastHeapGuardMb = (long) (heapGuardFraction * Runtime.getRuntime().maxMemory()) >> 20;
        lastHeapStartMb = usedHeapMb();
        discoveryDeadlineNanos = attemptStart + (long) budgetNanos;
        try {
            reconcile();
            lastOverheadNanos = Math.max(0, System.nanoTime() - attemptStart - attemptWorkNanos);
            recordAttempt(attemptStart, attemptStartEpoch);
            lastQueryAction = 0;
            if (reserveGate) {
                lastChargeUs = (System.nanoTime() - attemptStart) / 1000;
                reserveUs += lastFhatUs - lastChargeUs;
            }
            if (increments.size() >= reanchorFraction * data.numSequences) {
                resetAnchor(); incrementUtility = 0; backoffUntilWindow = 0;
            }
        } catch (RuntimeException | OutOfMemoryError ex) {
            if (ex instanceof RuntimeException && !isDiscoveryAbort(ex)) throw (RuntimeException) ex;
            lastHeapAbortMb = usedHeapMb();
            lastAbortCause = abortCause(ex);
            if (pendingFresh == null) ABORTS_IN_MINING.incrementAndGet();
            if (pendingFresh != null && (FAULT == 4 || FAULT == 6 || keepRebuiltOnAbort)) {
                // keepRebuiltOnAbort: only fully rebuilt candidates (exact state). FAULT 4 keeps every candidate,
                // FAULT 6 keeps every candidate that has any state, including those still being rebuilt.
                List<Pat> keep = new ArrayList<>();
                for (int i = 0; i < pendingFresh.size(); i++) {
                    Pat p = pendingFresh.get(i);
                    boolean ok = FAULT == 4 || (FAULT == 6 ? p.lastSeqId != -1 : pendingDone[i] && p.lastSeqId != -1);
                    if (ok) keep.add(p);
                }
                Pat[] np = java.util.Arrays.copyOf(pats, pats.length + keep.size());
                for (int i = 0; i < keep.size(); i++) np[pats.length + i] = keep.get(i);
                pats = np;
                trieRoot = null;
                lastQueryKept = keep.size();
            }
            abortedQueries++;
            lastQueryAction = 2;
            if (windowBackoff) backoffUntilWindow = 2 * increments.size();
            lastOverheadNanos = Math.max(0, System.nanoTime() - attemptStart - attemptWorkNanos);
            recordAttempt(attemptStart, attemptStartEpoch);
            lastAttemptAbortPhase = (pendingFresh == null ? "mining" : "rebuild")
                    + (ex instanceof OutOfMemoryError || ex.getCause() instanceof OutOfMemoryError ? "-oom" : "");
            settleHeapQuick();
            lastHeapLiveAfterAbortMb = usedHeapMb();
            if (reserveGate) {
                lastChargeUs = (System.nanoTime() - attemptStart) / 1000;   // everything but the fallback re-mine
                if (FAULT != 11) reserveUs -= lastChargeUs;              // FAULT 11: the abort is not charged
            }
            if (FAULT != 5) fullRemine();                           // FAULT 5: answer from the stale maintained set
        } finally {
            discoveryDeadlineNanos = Long.MAX_VALUE;
            pendingFresh = null;
            pendingDone = null;
        }
    }

    /** Phase split of the attempt just finished or aborted, before the fallback re-mine overwrites the counters. */
    private void recordAttempt(long attemptStart, long attemptStartEpoch) {
        lastAttemptMs = (System.nanoTime() - attemptStart) / 1_000_000;
        lastAttemptRebuildMs = lastQueryRebuildMs;
        AlgoRHUSPMinerParallel e = lastDiscoveryEngine;
        if (e != null && e.startTimestamp > 0) {
            lastAttemptLoadMs = e.startTimestamp - attemptStartEpoch;           // window load, before the engine clock
            lastAttemptPreprocessMs = e.preprocessMs;
            long end = e.endTimestamp > 0 ? e.endTimestamp : System.currentTimeMillis();
            lastAttemptEnumMs = Math.max(0, end - e.startTimestamp - e.preprocessMs);
        }
        if (e != null) lastHeapValveCollections = e.heapValveCollections.get();
    }

    private static long usedHeapMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) >> 20;
    }

    /** Why a discovery was aborted: the heap guard, the time budget, or an out-of-memory error. */
    private static String abortCause(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof AlgoRHUSPMinerParallel.HeapBudgetExceeded) return "heap";
            if (c instanceof OutOfMemoryError) return "oom";
            if (c instanceof BudgetExceeded || (c.getMessage() != null && c.getMessage().contains("TIMEOUT_INTERRUPT"))) return "deadline";
        }
        return "other";
    }

    private static boolean isDiscoveryAbort(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof BudgetExceeded || c instanceof OutOfMemoryError
                    || c instanceof AlgoRHUSPMinerParallel.HeapBudgetExceeded) return true;
            if (c.getMessage() != null && c.getMessage().contains("TIMEOUT_INTERRUPT")) return true;
        }
        return false;
    }

    private static void settleHeapQuick() {
        System.gc();
        try { Thread.sleep(20); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    /**
     * The whole database in batch form, copied back from the flat storage. Only the re-mining policies keep the raw
     * sequences ({@link #allRaw}); the others need them only when a query has no positive discovery threshold, so they
     * pay for a copy then instead of holding the data twice.
     */
    private List<List<int[]>> rawDatabase() {
        List<List<int[]>> out = new ArrayList<>(data.numSequences);
        for (int s = 0; s < data.numSequences; s++) {
            List<int[]> seq = new ArrayList<>(data.seqEventStart[s + 1] - data.seqEventStart[s]);
            for (int ge = data.seqEventStart[s]; ge < data.seqEventStart[s + 1]; ge++) {
                int p0 = data.eventItemStart[ge], m = data.eventItemStart[ge + 1] - p0;
                int[] ev = new int[2 * m];
                for (int j = 0; j < m; j++) { ev[2 * j] = data.items[p0 + j]; ev[2 * j + 1] = (int) data.utils[p0 + j]; }
                seq.add(ev);
            }
            out.add(seq);
        }
        return out;
    }

    /** Re-mine the whole database with a fresh engine and answer from it; records the cost. */
    private void fullRemine() {
        lastQueryThreshold = minUtil;
        long t = System.nanoTime();
        AlgoRHUSPMinerParallel e = new AlgoRHUSPMinerParallel();
        e.numThreads = numThreads;
        e.parallelStrategy = AlgoRHUSPMinerParallel.STRAT_RDLB;
        e.denseBuffers = true;
        e.useEUCS = true;
        e.boundMode = AlgoRHUSPMinerParallel.BOUND_LA_PEU;
        e.useRegPruning = true;
        e.forcedMaxReg = maxReg;
        e.forcedMinUtil = minUtil;
        e.measureMemory = measureMemoryOnQuery;
        e.runAlgorithmInMemory(adaptiveQuery || costCapped ? allRaw : rawDatabase(), minUtilRatio, maxRegRatio);
        highUtility.clear();
        for (Map.Entry<String, AlgoRHUSPMinerParallel.PatternResult> en : e.finalPatterns.entrySet())
            highUtility.put(en.getKey(), new long[]{en.getValue().utility, en.getValue().periodicity});
        lastRemineNanos = System.nanoTime() - t;
        lastRemineN = data.numSequences;
        lastQueryMineMs = lastRemineNanos / 1_000_000;
        lastQueryCandidates = e.finalPatterns.size();
    }

    /**
     * Move the anchor to the current prefix. Valid only right after an exact reconciliation: then every
     * regular pattern with utility at least minUtil is in {@link #pats} with exact state, so keeping
     * exactly those and setting θ₀ = minUtil satisfies the coverage invariant at the new anchor.
     */
    private void resetAnchor() {
        final int n = data.numSequences;
        int w = 0;
        for (Pat p : pats)
            if (p.lastSeqId != -1 && p.utility >= minUtil && p.trueMaxPer(n) <= maxReg
                    && !(FAULT == 2 && Math.floorMod(java.util.Arrays.hashCode(p.item), 10) == 0)) pats[w++] = p;
        if (w < pats.length) { pats = java.util.Arrays.copyOf(pats, w); trieRoot = null; }
        seedThreshold0 = minUtil;
        increments.clear();
        windowSeqUtil.clear();
        windowItemSeqs.clear();
        if (windowGate && selectorBookPaused) GATE_RESETS_PAUSED.incrementAndGet();
        if (FAULT != 17) selectorBookPaused = false;                    // FAULT 17: the reset leaves the bookkeeping paused
    }

    /** Selector bookkeeping for a batch joining the window: per-sequence utility, per-item sequence counts. */
    private void noteWindow(List<List<int[]>> batch) {
        long t = System.nanoTime();
        if (windowGate && (selectorBookPaused || HeavyBound.windowGated(increments.size(), seedMaxReg))) {
            selectorBookPaused = true;                                  // increments already holds this batch
            selectorBookNanos += System.nanoTime() - t;
            return;
        }
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (List<int[]> seq : batch) {
            long u = 0;
            seen.clear();
            for (int[] ev : seq)
                for (int k = 0; k < ev.length; k += 2) { u += ev[k + 1]; seen.add(ev[k]); }
            windowSeqUtil.add(u);
            for (int x : seen) windowItemSeqs.merge(x, 1, Integer::sum);
        }
        selectorBookNanos += System.nanoTime() - t;
    }

    /**
     * PARTITION-LEMMA DISCOVERY: the mechanism that removes the seed-once ceiling.
     *
     * <p>For a sequence-disjoint partition {@code D = P₁ ⊎ … ⊎ P_m}, if {@code u(α,Pᵢ) < δ·U(Pᵢ)} for
     * every i then {@code u(α,D) = Σ u(α,Pᵢ) < δ·Σ U(Pᵢ) = minUtil}. Contrapositive: every globally
     * high-utility α clears the NATURAL threshold {@code δ·U(Pᵢ)} in at least one part. So mining each
     * part at its own natural threshold yields a COMPLETE candidate superset.
     *
     * <p>This method mines one part and folds its candidates into the tracked set. Callers:
     * <ul>
     *   <li>{@link #reconcile()}: part = all increments, threshold = minUtil − ⌈θ₀⌉ + 1 (coarse 2-part split:
     *       fewest candidates, but exact only at query time);</li>
     *   <li>{@link #partitionMine}: part = Δ_k, threshold = δ·U(Δ_k) (fine k-part split: each sequence
     *       mined exactly once, ever, and the answer is exact after EVERY batch).</li>
     * </ul>
     *
     * <p>Every fresh candidate is KEPT, not just the currently-qualifying ones: the lemma only promises
     * that α surfaces in SOME part, possibly a past one, so a candidate that is below minUtil now may be
     * the one that crosses it three batches later. Dropping it would re-open the ceiling.
     */
    private void discoverFrom(List<List<int[]>> part, double threshold) {
        // The caller passes a positive threshold. A query whose θ₀ exceeds minUtil has none and never gets here: it is
        // answered by a full re-mine (discoveryCannotAnswer). partitionMine passes δ·U(Δ_k), positive unless the batch has
        // no utility at all, and such a batch cannot lift any pattern over minUtil.
        if (part.isEmpty()) return;
        if (threshold <= 0) {
            if (AdaptiveBuffer.batchUtility(part) == 0) return;
            throw new IllegalStateException("discovery called with threshold " + threshold + "; the result would be incomplete");
        }

        java.util.function.Supplier<AlgoRHUSPMinerParallel> mk = () -> {
            AlgoRHUSPMinerParallel e = new AlgoRHUSPMinerParallel();
            e.numThreads = numThreads;
            e.parallelStrategy = AlgoRHUSPMinerParallel.STRAT_RDLB;
            e.denseBuffers = true;
            e.useEUCS = true;
            e.boundMode = AlgoRHUSPMinerParallel.BOUND_LA_PEU;
            e.useRegPruning = true;
            e.windowIsSuffix = suffixWindowPrune && !partitionMine;
            if (discoveryDeadlineNanos != Long.MAX_VALUE)
                e.deadlineEpochMillis = System.currentTimeMillis()
                        + Math.max(1, (discoveryDeadlineNanos - System.nanoTime()) / 1_000_000);
            e.measureMemory = measureMemoryOnQuery;
            if (heapGuardFraction > 0 && discoveryDeadlineNanos != Long.MAX_VALUE)
                e.abortHeapBytes = (long) (heapGuardFraction * Runtime.getRuntime().maxMemory());
            e.abortHeapLive = heapGuardLive;
            lastDiscoveryEngine = e;
            e.windowMode = true;                               // a mid-stream part: neither leading nor
                                                               // trailing gap is a real gap of α in D
            e.floorPrune = floorPruneSeeds && soundCeilingBound();
            e.forcedMinUtil = (long) Math.ceil(threshold);
            return e;
        };
        // The bound is seedMaxReg -- under a horizon that is ρ·N_final, sound for future batches too;
        // under a budget it is the emergent bound, and the ladder may tighten it further right here.
        int[] minedAt = new int[1];
        long tMine = System.nanoTime();
        AlgoRHUSPMinerParallel eng;
        long[] pe = Prof.start();
        try {
            eng = runEngineWithinBudget(mk, part, seedMaxReg, minedAt);
        } finally {
            Prof.stop("disc.engine.wallOnly", pe);
            long dt = System.nanoTime() - tMine;
            attemptWorkNanos += dt;
            lastQueryMineMs += dt / 1_000_000;
        }
        if (minedAt[0] < seedMaxReg) { capClassBound(minedAt[0]); seedMaxReg = minedAt[0]; }
        discCandidates += eng.finalPatterns.size();
        lastQueryCandidates += eng.finalPatterns.size();
        if (eng.finalPatterns.isEmpty()) return;

        long[] pk = Prof.start();
        java.util.HashSet<String> known = new java.util.HashSet<>(pats.length * 2);
        for (Pat p : pats) known.add(formatPattern(p.ext, p.item));
        final List<Pat> fresh = new ArrayList<>();
        for (String key : eng.finalPatterns.keySet()) {
            if (known.contains(key)) continue;
            int[][] path = parsePath(key);
            if (path[1].length == 0) continue;
            fresh.add(new Pat(path[0], path[1], 0, -1, 0));   // exact state recomputed below
        }
        Prof.stop("disc.knownAndParse", pk);
        if (fresh.isEmpty()) return;
        lastQueryFresh += fresh.size();
        final boolean[] done = new boolean[fresh.size()];
        if (discoveryDeadlineNanos != Long.MAX_VALUE) { pendingFresh = fresh; pendingDone = done; }

        // Exact full-DB state for each fresh candidate, from scratch over [0, n).
        long tRebuild = System.nanoTime();
        final int n = data.numSequences;
        long[] pi0 = Prof.start();
        final Map<Integer, Posting> inv = wholeDatabaseIndex();
        Prof.stop("disc.invertedIndex", pi0);
        long[] pr0 = Prof.start();
        final int incrementSeqs = part.size();
        final int gapBound = finalMaxReg();
        final java.util.concurrent.atomic.AtomicInteger rebuilt = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.LongAdder gapRejected = new java.util.concurrent.atomic.LongAdder();
        runParallelIndexed(fresh.size(), i -> {
            Pat p = fresh.get(i);
            if (System.nanoTime() > discoveryDeadlineNanos
                    || (FORCE_REBUILD_ABORT && discoveryDeadlineNanos != Long.MAX_VALUE
                        && rebuilt.incrementAndGet() > fresh.size() / 2)) {
                ABORTS_IN_REBUILD.incrementAndGet();
                throw new BudgetExceeded();
            }
            int[] cand = candidateSeqs(p, inv);
            if (cand == null) return;
            if (rebuildGapFilter && gapBound != Integer.MAX_VALUE && supersetGap(cand, n) > gapBound) {
                gapRejected.increment();
                return;                                        // lastSeqId stays -1: dropped below
            }
            int from = (FAULT == 3) ? n - incrementSeqs : 0;
            boolean capped = discoveryDeadlineNanos != Long.MAX_VALUE;
            int k = 0;
            for (int s : cand) {
                if (s < from) continue;
                if (capped && (++k & 63) == 0 && System.nanoTime() > discoveryDeadlineNanos) {
                    ABORTS_IN_REBUILD.incrementAndGet();
                    throw new BudgetExceeded();                       // p stays half-built and is not marked done
                }
                matchAndUpdate(p, s);                                 // ascending seqIds -> regularity is exact
                // Fires one sequence before the end: the candidate stays regular-looking but lacks its last
                // occurrence and its utility there (a prefix-only state would end early and be evicted).
                if (FORCE_MID_CANDIDATE_ABORT && capped && k == cand.length - 1 && i == fresh.size() / 2
                        && cand.length > 1 && from == 0 && p.lastSeqId != -1) {
                    HALF_BUILT.incrementAndGet();
                    throw new BudgetExceeded();
                }
            }
            done[i] = true;
        });
        Prof.stop("disc.rebuildMatch", pr0);
        long dtRebuild = System.nanoTime() - tRebuild;
        attemptWorkNanos += dtRebuild;
        lastQueryRebuildMs += dtRebuild / 1_000_000;
        lastQueryGapRejected += gapRejected.intValue();

        for (Pat p : fresh) {
            if (p.lastSeqId == -1 || p.utility < minUtil) continue;
            int trueMaxPer = p.trueMaxPer(n);
            if (!regular(trueMaxPer)) continue;
            highUtility.put(formatPattern(p.ext, p.item), new long[]{p.utility, trueMaxPer});
            discAccepted++;
        }
        // Keep every candidate whose UTILITY is still short: a later batch can lift it, and the lemma
        // only promises a pattern surfaces in some part. Regularity is the other matter: a fixed
        // period already past ρ·N_final can never come back, so those are dropped rather than carried.
        List<Pat> keep = fresh;
        if (evictPermanentlyIrregular) {
            int bound = finalMaxReg();
            if (bound != Integer.MAX_VALUE) {
                // Same floor test as classify(): a fresh candidate whose last occurrence lies deep in
                // the past is condemned by that silence no matter how strong its slice was.
                int nNow = data.numSequences;
                keep = new ArrayList<>(fresh.size());
                for (Pat p : fresh) if (p.trueMaxPer(nNow) <= bound) keep.add(p);
                evictedIrregular += fresh.size() - keep.size();
            }
        }
        Pat[] np = java.util.Arrays.copyOf(pats, pats.length + keep.size());
        for (int i = 0; i < keep.size(); i++) np[pats.length + i] = keep.get(i);
        pats = np;
        trieRoot = null;                                        // force a trie rebuild
    }


    /**
     * The class the answer is complete for: every pattern with {@code maxPer <= emergentBound()} is
     * still tracked. MAX_VALUE until the budget has ever forced an eviction, because with no eviction
     * there is no loss and the class is everything. Reported to the caller, never asked of them.
     */
    public int emergentBound() {
        return minEvictedFloor == Integer.MAX_VALUE ? Integer.MAX_VALUE : minEvictedFloor - 1;
    }

    /**
     * Wait, briefly and boundedly, for the collector to reclaim an aborted rung's engine, so the
     * next rung starts from a clean floor instead of being judged against a corpse. Returns as soon
     * as the used heap drops comfortably under the budget; gives up after ~0.4 s -- stragglers
     * pinned past that point mean the descent is real, and proceeding is the honest reading.
     */
    private void settleHeap() {
        Runtime rt = Runtime.getRuntime();
        long target = memoryBudgetMB * 1024L * 1024L;
        for (int i = 0; i < 8; i++) {
            System.gc();
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
            if (rt.totalMemory() - rt.freeMemory() < target * 3 / 4) return;
        }
    }

    /** The mining bound is a genuine ceiling only from these sources; the ablation's ρ·N_current is not. */
    private boolean soundCeilingBound() {
        return absoluteMaxReg > 0 || memoryBudgetMB > 0 || (seedPruneByFinalN && hintedTotalN > 0);
    }

    /** Walk the cause chain for the engine's budget abort; pool wrappers may nest it. */
    private static boolean isBudgetAbort(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c instanceof AlgoRHUSPMinerParallel.HeapBudgetExceeded) return true;
        return false;
    }

    /**
     * Record that an ENUMERATION ran capped at {@code bound}: patterns past it were never generated,
     * so the completeness class cannot extend beyond it, whatever retention later does. Pulling the
     * emergent bound down here is what keeps {@code emergentBound()} honest about both causes of
     * absence -- evicted, or never mined.
     */
    private void capClassBound(int bound) {
        if (bound != Integer.MAX_VALUE && bound + 1 < minEvictedFloor) minEvictedFloor = bound + 1;
    }

    /**
     * One budget-driven attempt ladder around an engine run. At each rung the enumeration either
     * completes at the current regularity bound or the heap valve aborts it, the bound halves, and
     * the engine starts over from a clean state. A failed rung costs at most one budget's worth of
     * expansion before the valve fires, so the ladder's total cost is a small multiple of the run
     * that succeeds. The rung that completes is the emergent bound: the budget chose it, measured
     * against this data on this machine -- nobody predicted anything.
     *
     * <p>The first tightening lands on the slice size, since no period inside a slice of n
     * sequences can exceed n; anything above that is indistinguishable from unbounded. Below 1 there
     * is nothing left to tighten, and the abort is rethrown as the honest verdict that the budget
     * cannot hold even depth-1 mining of this slice.
     */
    private AlgoRHUSPMinerParallel runEngineWithinBudget(java.util.function.Supplier<AlgoRHUSPMinerParallel> mk,
                                                          List<List<int[]>> slice, int startBound, int[] boundOut) {
        int bound = startBound;
        while (true) {
            // A FRESH engine per rung, not a reset of the previous one. An aborted rung's workers can
            // outlive the abort by a beat -- the exception leaves through one worker while the others
            // run until their own next valve check -- and a shared instance lets those stragglers
            // write stale patterns into the map the next rung is filling, or read structures it is
            // rebuilding. Measured before this isolation: 2410 stale patterns in the tracked set and
            // five boundary patterns corrupted out of the answer. A dead rung's instance now takes
            // its stragglers to the grave with it.
            AlgoRHUSPMinerParallel eng = mk.get();
            eng.forcedMaxReg = bound;
            if (memoryBudgetMB > 0) eng.abortHeapBytes = memoryBudgetMB * 1024L * 1024L;   // else keep the supplier's guard
            try {
                eng.runAlgorithmInMemory(slice, minUtilRatio, maxRegRatio);
                boundOut[0] = bound;
                return eng;
            } catch (RuntimeException e) {
                if (memoryBudgetMB <= 0 || !isBudgetAbort(e)) throw e;
                // The corpse has to be genuinely gone before the next rung is judged. The reference
                // below is what keeps it reachable, and the collector owes us nothing just because
                // the engine's own GC hint ran -- that hint fires after the NEXT rung has already
                // loaded its database, which is too late for a valve that reads the water level.
                // Measured without this settling: rung 22 fits in 377 MB when run alone, yet aborted
                // under a 500 MB budget behind three dead rungs, and the ladder fell to bound 5.
                eng = null;
                settleHeap();
                int n = slice.size();
                int next = (bound == Integer.MAX_VALUE || bound > n) ? n : bound / 2;
                if (next >= bound || next < 1) throw e;
                bound = next;
            }
        }
    }

    /**
     * The bound above which a pattern's fixed period puts it permanently out of reach, or MAX_VALUE
     * when no such bound can be justified. Deliberately the HORIZON bound, not the mining bound:
     * permanence needs a claim about every future batch, which only a horizon supplies. The budget's
     * emergent bound governs mining depth and retention pressure instead: eviction under it is
     * already permanent in effect, and accounted for by the completeness class it defines.
     */
    private int finalMaxReg() {
        // The same bound the seeding prune used under a horizon claim, deliberately. Both answer one question -- can this
        // pattern still become regular -- so two different answers would be incoherent: an eviction
        // bound looser than the enumeration bound withholds patterns the search already refused to
        // generate, and a tighter one discards what the search was told to keep.
        //
        // It also fixes the anchor. seedMaxReg is computed once, against the database as it stood at
        // seeding and stays put. Recomputing it
        // against the current size would let the ceiling drift upward batch by batch, pruning less
        // for no gain: the binding case is the seeding prune either way, so the drift buys no
        // soundness, only heap. A rolling anchor is the right reading only when the seed itself is
        // periodically rebuilt, where each epoch re-anchors and nu means growth since the last seed.
        return seedMaxReg;
    }

    /** How many patterns the permanent-irregularity test removed; 0 when the test is off. */
    public int evictedCount() { return evictedIrregular; }
    private int evictedIrregular = 0;

    @Override public int bufferedCount() { return bufferedN; }
    /** Size of the tracked set, which classify() only ever reads: irregular patterns are withheld
     *  from the output but retained here, and discovery appends to it. Always ≥ the answer size. */
    @Override public int trackedCount() { return pats.length; }
    @Override public long discoveryMs() { return discMs; }
    @Override public double peakMemoryMB() { return peakMB; }
    public long getMinUtil() { return minUtil; }
    public int getMaxReg() { return maxReg; }
    public double getBufferThreshold() { return bufferThreshold; }
    public long getExploredNodes() { return exploredNodes.sum(); }
}
