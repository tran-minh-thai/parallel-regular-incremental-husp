package test;

import algorithms.AlgoRHUSP;
import algorithms.AlgoRIncHUSP;

import java.util.*;

/**
 * Check of the re-implemented RIncHusp baseline (and of the static RHusp miner it seeds from) against the worked example
 * of Ishita, Ahmed and Leung (2022), "New approaches for mining regular high utility sequential patterns": the sequence
 * database of Tables 1 and 5, the external utilities of Table 2, minUtility 20%, maxReg 3, buffer ratio 0.6.
 *
 *   java -cp out test.RIncHuspExampleCheck [fault]
 *
 * Compared, value by value (utility and regularity of every pattern): the static result on S1-S5 against Table 4; the
 * baseline's answer after seeding against Table 4, after the first increment (S6-S7) against the left half of Table 7,
 * after the second (S8-S9) against the right half; and the tracked patterns (HS and SHS, with utility, regularity and last
 * sequence) after each step against the tree of Figs. 1, 2 and 3, which also checks the pruning after each increment
 * (Fig. 2 drops &lt;bf&gt;). Items a..f are 1..6. A two-sequence synthetic case checks the seeding where the example
 * cannot: a pattern that reaches the buffer threshold under a prefix whose PEU bound is below minUtility is not tracked. A
 * second, three-sequence case checks the paper's candidate condition (Definitions 20-21) against the PEU bound.
 * A fault argument must make the check fail: "reg2" mines with maxReg 2, "swap" feeds the two increments in reverse
 * order, "noprune", "wideseed" and "peubound" reproduce the three deviations of the earlier re-implementation
 * (AlgoRIncHUSP.FAULT 1, 2, 3). Prints how many values were compared. Exit 0 only when every compared value matches.
 */
public class RIncHuspExampleCheck {
    static final int[] EU = {0, 4, 3, 7, 2, 5, 1};                 // a..f
    // each event: item, quantity, item, quantity, ...
    static final int[][][] RAW = {
        {{1, 1}, {3, 2, 4, 6}, {5, 2}},
        {{2, 3}, {6, 5}, {4, 5, 5, 1}},
        {{1, 3}, {3, 3, 4, 5}},
        {{2, 3}, {5, 3}, {6, 6}},
        {{1, 1}, {2, 4, 5, 2}},
        {{1, 4}, {3, 2, 4, 3}},
        {{1, 3}, {2, 1}, {3, 3, 5, 4}},
        {{2, 5}, {5, 1, 6, 6}},
        {{1, 1}, {3, 3, 4, 6}, {2, 1}},
    };
    // Table 4 prints regularity 2 for <ad>. Fig. 1 of the same paper gives the node <ad> as <38, 3, 3>, and Definition 13 gives
    // 3: <ad> occurs in S1 and S3 of five sequences, so its periods are 1, 2 and (1 + 5) - 3 = 3. The expected value is 3.
    static final String[][] TABLE4 = {{"<ac>", "51", "3"}, {"<a(cd)>", "73", "3"}, {"<ad>", "38", "3"}, {"<be>", "38", "2"},
        {"<c>", "35", "3"}, {"<(cd)>", "57", "3"}, {"<e>", "40", "2"}};
    static final String[][] TABLE6 = {{"<b>", "30", "2"}, {"<bf>", "29", "2"}, {"<d>", "32", "3"}};
    static final String[][] TABLE7A = {{"<ac>", "114", "3"}, {"<a(cd)>", "109", "3"}, {"<ad>", "60", "3"}, {"<be>", "61", "3"},
        {"<c>", "70", "3"}, {"<(cd)>", "77", "3"}, {"<e>", "60", "2"}};
    static final String[][] TABLE7B = {{"<ac>", "139", "3"}, {"<a(cd)>", "146", "3"}, {"<ad>", "76", "3"}, {"<be>", "81", "3"},
        {"<c>", "91", "3"}, {"<(cd)>", "110", "3"}};

    // Tracked nodes of the prefix tree (HS and SHS) as drawn in Figs. 1-3: pattern, utility, regularity, last sequence (1-based).
    static final String[][] FIG1 = {{"<ac>", "51", "3", "3"}, {"<ad>", "38", "3", "3"}, {"<a(cd)>", "73", "3", "3"}, {"<b>", "30", "2", "5"},
        {"<be>", "38", "2", "4"}, {"<bf>", "29", "2", "4"}, {"<c>", "35", "3", "3"}, {"<(cd)>", "57", "3", "3"}, {"<d>", "32", "3", "3"},
        {"<e>", "40", "2", "5"}};
    static final String[][] FIG2 = {{"<ac>", "114", "3", "7"}, {"<ad>", "60", "3", "6"}, {"<a(cd)>", "109", "3", "6"}, {"<b>", "33", "2", "7"},
        {"<be>", "61", "3", "7"}, {"<c>", "70", "3", "7"}, {"<(cd)>", "77", "3", "6"}, {"<d>", "38", "3", "6"}, {"<e>", "60", "2", "7"}};
    static final String[][] FIG3 = {{"<ac>", "139", "3", "9"}, {"<ad>", "76", "3", "9"}, {"<a(cd)>", "146", "3", "9"}, {"<b>", "51", "2", "9"},
        {"<be>", "81", "3", "8"}, {"<c>", "91", "3", "9"}, {"<(cd)>", "110", "3", "9"}, {"<d>", "50", "3", "9"}, {"<e>", "65", "2", "8"}};

    static int compared = 0, mismatches = 0;

    public static void main(String[] a) {
        String fault = a.length > 0 ? a[0] : "";
        int maxReg = fault.equals("reg2") ? 2 : 3;
        AlgoRIncHUSP.FAULT = fault.equals("noprune") ? 1 : fault.equals("wideseed") ? 2 : fault.equals("peubound") ? 3 : 0;
        List<List<int[]>> db = new ArrayList<>();
        for (int[][] s : RAW) {
            List<int[]> seq = new ArrayList<>();
            for (int[] ev : s) {
                int[] e = new int[ev.length];
                for (int k = 0; k < ev.length; k += 2) { e[k] = ev[k]; e[k + 1] = ev[k + 1] * EU[ev[k]]; }
                seq.add(e);
            }
            db.add(seq);
        }
        List<List<int[]>> d0 = db.subList(0, 5), inc1 = db.subList(5, 7), inc2 = db.subList(7, 9);
        if (fault.equals("swap")) { List<List<int[]>> t = inc1; inc1 = inc2; inc2 = t; }

        AlgoRHUSP stat = new AlgoRHUSP();
        stat.parallel = false;
        compare("static RHusp on S1-S5 (Table 4)", letters(stat.mine(new ArrayList<>(d0), 34, maxReg)), TABLE4);

        AlgoRIncHUSP inc = new AlgoRIncHUSP();
        inc.bufferFactor = 0.6;
        inc.setAbsoluteMaxReg(maxReg);
        inc.initialBuild(new ArrayList<>(d0), 0.2, 0.0);
        compare("RIncHusp after seeding (Table 4)", letters(inc.getHighUtilityPatterns()), TABLE4);
        compare("RIncHusp tracked after seeding (Fig. 1)", lastOneBased(letters(inc.trackedPatterns())), FIG1);
        inc.processBatch(new ArrayList<>(inc1));
        compare("RIncHusp after the first increment (Table 7, left)", letters(inc.getHighUtilityPatterns()), TABLE7A);
        compare("RIncHusp tracked after the first increment (Fig. 2)", lastOneBased(letters(inc.trackedPatterns())), FIG2);
        inc.processBatch(new ArrayList<>(inc2));
        compare("RIncHusp after the second increment (Table 7, right)", letters(inc.getHighUtilityPatterns()), TABLE7B);
        compare("RIncHusp tracked after the second increment (Fig. 3)", lastOneBased(letters(inc.trackedPatterns())), FIG3);

        // A case the paper's example does not contain: <ab> reaches the buffer threshold but its prefix <a> has a PEU bound
        // below minUtility, so mining at minUtility never generates <ab> and only <z> is tracked. Utilities: S1 = (a 4)(b 8),
        // S2 = (z 60); total 72, minUtility ceil(14.4) = 15, buffer threshold ceil(0.6 x 15) = 9; maxReg 2.
        List<List<int[]>> syn = new ArrayList<>();
        syn.add(new ArrayList<>(Arrays.asList(new int[]{1, 4}, new int[]{2, 8})));
        syn.add(new ArrayList<>(Collections.singletonList(new int[]{26, 60})));
        AlgoRIncHUSP s2 = new AlgoRIncHUSP();
        s2.bufferFactor = 0.6;
        s2.setAbsoluteMaxReg(2);
        s2.initialBuild(syn, 0.2, 0.0);
        compare("RIncHusp tracked on the synthetic case", lastOneBased(letters(s2.trackedPatterns())), new String[][]{{"<z>", "60", "2", "2"}});

        // A case where the paper's candidate condition and the PEU bound disagree (found by a differential test against an
        // independent reference). Utilities: S1 = (a 1, c 24, e 2)(b 2)(c 6)(b 1, d 2, e 2), S2 = (a 3, d 3), S3 = (e 6); total 52,
        // minUtility ceil(0.15 x 52) = 8, buffer threshold ceil(0.6 x 8) = 5, maxReg 2. <d> has utility 2 + 3 = 5, but utility
        // plus the remainder after its first occurrence is 5 + 2 + 0 = 7 < 8, so the paper never generates it; <e> (2 + 6 = 8) is HS.
        List<List<int[]>> syn2 = new ArrayList<>();
        syn2.add(new ArrayList<>(Arrays.asList(new int[]{1, 1, 3, 24, 5, 2}, new int[]{2, 2}, new int[]{3, 6}, new int[]{2, 1, 4, 2, 5, 2})));
        syn2.add(new ArrayList<>(Collections.singletonList(new int[]{1, 3, 4, 3})));
        syn2.add(new ArrayList<>(Collections.singletonList(new int[]{5, 6})));
        AlgoRIncHUSP s3 = new AlgoRIncHUSP();
        s3.bufferFactor = 0.6;
        s3.setAbsoluteMaxReg(2);
        s3.initialBuild(syn2, 0.15, 0.0);
        compare("RIncHusp tracked on the candidate-bound case", lastOneBased(letters(s3.trackedPatterns())), new String[][]{{"<e>", "8", "2", "3"}});

        System.out.printf("RIncHusp example check (fault %s): compared %d values, %d mismatching%n",
                fault.isEmpty() ? "none" : fault, compared, mismatches);
        System.out.println(compared == 0 ? "UNVERIFIED: nothing compared" : (mismatches == 0 ? "PASS" : "FAIL"));
        System.exit(compared > 0 && mismatches == 0 ? 0 : 1);
    }

    /** Compare utility and regularity of every row, and report patterns the miner returns beyond the table. */
    static void compare(String what, Map<String, long[]> got, String[][] want) {
        Set<String> wantKeys = new HashSet<>();
        int before = mismatches;
        for (String[] r : want) {
            wantKeys.add(r[0]);
            long[] v = got.get(r[0]);
            compared += 2;
            if (v == null) { mismatches += 2; System.out.println("  " + what + ": missing " + r[0]); continue; }
            if (v[0] != Long.parseLong(r[1])) { mismatches++; System.out.println("  " + what + ": " + r[0] + " utility " + v[0] + ", paper " + r[1]); }
            if (v[1] != Long.parseLong(r[2])) { mismatches++; System.out.println("  " + what + ": " + r[0] + " regularity " + v[1] + ", paper " + r[2]); }
            if (r.length > 3) {
                compared++;
                if (v.length < 3 || v[2] != Long.parseLong(r[3])) { mismatches++; System.out.println("  " + what + ": " + r[0] + " last sequence " + (v.length < 3 ? "?" : v[2]) + ", paper " + r[3]); }
            }
        }
        for (String k : got.keySet()) if (!wantKeys.contains(k)) {
            compared++; mismatches++; System.out.println("  " + what + ": extra " + k);
        }
        System.out.printf("%-55s rows %d, returned %d, mismatching values %d%n", what, want.length, got.size(), mismatches - before);
    }

    static Map<String, long[]> lastOneBased(Map<String, long[]> in) {
        Map<String, long[]> out = new HashMap<>();
        for (Map.Entry<String, long[]> e : in.entrySet()) out.put(e.getKey(), new long[]{e.getValue()[0], e.getValue()[1], e.getValue()[2] + 1});
        return out;
    }

    /** "<(1)(3 4)>" or "<1 -1 3 4 -1>"-style keys -> "<a(cd)>". */
    static Map<String, long[]> letters(Map<String, long[]> in) {
        Map<String, long[]> out = new HashMap<>();
        for (Map.Entry<String, long[]> e : in.entrySet()) out.put(toLetters(e.getKey()), e.getValue());
        return out;
    }

    static String toLetters(String key) {
        List<List<Integer>> events = new ArrayList<>();
        List<Integer> cur = new ArrayList<>();
        StringBuilder num = new StringBuilder();
        for (char c : (key + " ").toCharArray()) {
            if (Character.isDigit(c) || (c == '-' && num.length() == 0)) { num.append(c); continue; }
            if (num.length() > 0) {
                int v = Integer.parseInt(num.toString()); num.setLength(0);
                if (v == -1) { if (!cur.isEmpty()) { events.add(cur); cur = new ArrayList<>(); } }
                else if (v > 0) cur.add(v);
            }
            if (c == ')' && !cur.isEmpty()) { events.add(cur); cur = new ArrayList<>(); }
        }
        if (!cur.isEmpty()) events.add(cur);
        StringBuilder sb = new StringBuilder("<");
        for (List<Integer> ev : events) {
            Collections.sort(ev);
            if (ev.size() > 1) sb.append('(');
            for (int v : ev) sb.append((char) ('a' + v - 1));
            if (ev.size() > 1) sb.append(')');
        }
        return sb.append('>').toString();
    }
}
