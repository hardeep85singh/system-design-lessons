import java.util.*;

public class TopK {
    public static void main(String[] args) {
        int failed = 0;

        // ---------- Leaderboard (sorted-set semantics) ----------
        Leaderboard lb = new Leaderboard();
        failed += check("empty: rank of unknown is -1", lb.rank("ghost") == -1);
        failed += check("empty: top is empty", lb.top(3).isEmpty());
        lb.incr("ann", 50);
        lb.incr("bob", 80);
        lb.incr("cat", 50);
        lb.incr("dan", 10);
        failed += check("top 2 by score", lb.top(2).equals(List.of("bob", "ann")));
        failed += check("ties broken by name ascending", lb.top(4).equals(List.of("bob", "ann", "cat", "dan")));
        failed += check("rank is 0-based from the top", lb.rank("bob") == 0 && lb.rank("cat") == 2 && lb.rank("dan") == 3);
        lb.incr("dan", 100); // dan 110: update moves the member, it does not duplicate it
        failed += check("increment moves member", lb.rank("dan") == 0 && lb.size() == 4 && lb.score("dan") == 110);
        lb.incr("bob", -75); // bob 5
        failed += check("negative increment", lb.top(4).equals(List.of("dan", "ann", "cat", "bob")));
        failed += check("top(n) larger than size", lb.top(10).size() == 4);
        failed += check("score of unknown is 0", lb.score("ghost") == 0);

        // ---------- Count-min sketch ----------
        CountMin one = new CountMin(1, 1);
        one.add("x", 3);
        one.add("y", 4);
        failed += check("width 1: every key collides, estimate = total", one.estimate("x") == 7 && one.estimate("never") == 7);

        CountMin cm = new CountMin(1024, 4);
        failed += check("fresh sketch estimates 0", cm.estimate("a") == 0);
        Map<String, Integer> truth = new HashMap<>();
        long seed = 42;
        for (int i = 0; i < 50_000; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L; // deterministic LCG
            String k = "k" + Math.floorMod(seed >>> 33, 5_000);
            cm.add(k, 1);
            truth.merge(k, 1, Integer::sum);
        }
        boolean never = true;
        long worst = 0;
        for (var e : truth.entrySet()) {
            long est = cm.estimate(e.getKey());
            if (est < e.getValue()) never = false;
            worst = Math.max(worst, est - e.getValue());
        }
        failed += check("never underestimates", never);
        // e / width * N = 2.718 / 1024 * 50,000 = about 133: the bound holds with high probability per key
        failed += check("overestimate stays within about e*N/width", worst <= 133);

        // ---------- Heavy hitters: count-min + min-heap of size k ----------
        HeavyHitters hh = new HeavyHitters(3, new CountMin(2048, 4));
        failed += check("no events: empty top", hh.top().isEmpty());
        int u = 0;
        for (int i = 0; i < 3_000; i++) {
            if (i % 3 == 0) hh.offer("#a");          // 1,000
            if (i % 6 == 0) hh.offer("#b");          // 500
            if (i % 10 == 0) hh.offer("#c");         // 300
            if (i % 30 == 0) hh.offer("#d");         // 100
            hh.offer("#u" + (u++));                  // 3,000 one-off tags
        }
        failed += check("top-3 heavy hitters in order", hh.top().equals(List.of("#a", "#b", "#c")));

        HeavyHitters small = new HeavyHitters(5, new CountMin(256, 4));
        small.offer("x"); small.offer("x"); small.offer("y");
        failed += check("fewer distinct keys than k", small.top().equals(List.of("x", "y")));

        HeavyHitters late = new HeavyHitters(2, new CountMin(512, 4));
        for (int i = 0; i < 50; i++) { late.offer("old1"); late.offer("old2"); }
        for (int i = 0; i < 120; i++) late.offer("rising");
        failed += check("a late riser displaces the minimum", late.top().equals(List.of("rising", "old1")) || late.top().equals(List.of("rising", "old2")));
        failed += check("heap holds at most k", late.top().size() == 2);

        // ---------- Large leaderboard ----------
        Leaderboard big = new Leaderboard();
        for (int i = 0; i < 100_000; i++) big.incr("p" + i, (i * 7919L) % 100_003);
        long target = big.score("p12345");
        int above = 0;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < 100_000; i++) {
            long s = big.score("p" + i);
            String m = "p" + i;
            max = Math.max(max, s);
            if (s > target || (s == target && m.compareTo("p12345") < 0)) above++;
        }
        failed += check("large: rank matches brute force", big.rank("p12345") == above);
        failed += check("large: top-1 has the max score", big.top(1).size() == 1 && big.score(big.top(1).get(0)) == max);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    /**
     * Sorted-set leaderboard (like a Redis ZSET). Order: score descending, then member ascending.
     * Hint: a HashMap for scores plus an ordered set whose comparator reads the map.
     * Careful: remove a member from the ordered set BEFORE changing its score.
     */
    static final class Leaderboard {
        void incr(String member, long delta) { /* TODO: like ZINCRBY */ }

        long score(String member) { return -1; /* TODO: 0 for unknown */ }

        int size() { return -1; /* TODO */ }

        /** 0-based position from the top, -1 if unknown. */
        int rank(String member) { return -2; /* TODO */ }

        /** First n members in order (fewer if the board is smaller). */
        List<String> top(int n) { return List.of("TODO"); }
    }

    /** Count-min sketch: depth rows of width counters; each row hashes the key differently. */
    static final class CountMin {
        CountMin(int width, int depth) { /* TODO */ }

        void add(String key, long count) { /* TODO: bump one counter per row */ }

        /** Never below the true count. Which row's counter is the tightest bound? */
        long estimate(String key) { return -1; /* TODO */ }
    }

    /** Top-k heavy hitters: count every event in the sketch, keep only k candidates. */
    static final class HeavyHitters {
        HeavyHitters(int k, CountMin cms) { /* TODO */ }

        /** Add one occurrence. A non-candidate enters if there is room or its estimate beats the minimum. */
        void offer(String key) { /* TODO */ }

        /** Candidates by estimate descending, then key ascending. */
        List<String> top() { return List.of("TODO"); }
    }
}
