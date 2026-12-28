import java.util.*;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

public class LoadBalancers {

    public static void main(String[] args) {
        // ---- smooth weighted round robin (nginx) ----
        check("swrr 5:1:1 interleaves", () -> picks(new SmoothWrr(List.of("a", "b", "c"), new int[]{5, 1, 1}), 7), "a a b a c a a");
        check("swrr equal weights is plain round robin", () -> picks(new SmoothWrr(List.of("x", "y", "z"), new int[]{1, 1, 1}), 6), "x y z x y z");
        check("swrr single backend", () -> picks(new SmoothWrr(List.of("solo"), new int[]{3}), 3), "solo solo solo");
        check("swrr counts match weights over a cycle", () -> {
            SmoothWrr w = new SmoothWrr(List.of("a", "b", "c"), new int[]{3, 2, 1});
            Map<String, Integer> c = new TreeMap<>();
            for (int i = 0; i < 600; i++) c.merge(w.next(), 1, Integer::sum);
            return c.toString();
        }, "{a=300, b=200, c=100}");
        check("swrr zero-weight backend never picked", () -> picks(new SmoothWrr(List.of("a", "drain"), new int[]{1, 0}), 3), "a a a");
        check("swrr empty pool", () -> { try { new SmoothWrr(List.of(), new int[0]).next(); return "picked"; }
                                         catch (IllegalStateException e) { return "no backend"; } }, "no backend");

        // ---- least connections ----
        check("least-conn picks idle, ties go to lowest index", () -> {
            LeastConn lc = new LeastConn(3);
            int a = lc.acquire(), b = lc.acquire(), c = lc.acquire(); // 0,1,2
            lc.release(1);
            return a + "" + b + c + lc.acquire() + lc.acquire();      // 1 (idle), then 0 (tie, lowest)
        }, "01210");
        check("least-conn follows slow backend", () -> {
            LeastConn lc = new LeastConn(2);
            for (int i = 0; i < 10; i++) { int k = lc.acquire(); if (k == 1) lc.release(1); } // backend 1 finishes instantly
            return Arrays.toString(lc.active());
        }, "[1, 0]");
        check("least-conn release of idle backend is rejected", () -> { try { new LeastConn(2).release(0); return "ok"; }
                                                                    catch (IllegalStateException e) { return "rejected"; } }, "rejected");

        // ---- power of two choices ----
        check("p2c picks the less loaded of the two sampled", () -> {
            int[] load = {5, 1, 9, 0};
            Iterator<Integer> script = List.of(0, 2).iterator();        // samples 0 and 2 -> picks 0 (5 < 9)
            return P2C.pick(load, bound -> script.next());
        }, 0);
        check("p2c never samples the same backend twice", () -> {
            int[] load = {7, 3};
            Iterator<Integer> script = List.of(0, 0, 0, 1).iterator();   // second draw repeats 0 twice, then 1
            return P2C.pick(load, bound -> script.next());
        }, 1);
        check("p2c tie keeps the first sample", () -> {
            int[] load = {2, 2, 2};
            Iterator<Integer> script = List.of(2, 1).iterator();
            return P2C.pick(load, bound -> script.next());
        }, 2);
        check("p2c with one backend", () -> P2C.pick(new int[]{4}, bound -> 0), 0);
        check("p2c max load far below uniform random (100 backends, 10k requests)", () -> {
            Random r1 = new Random(42), r2 = new Random(42);
            int[] p2c = new int[100], rnd = new int[100];
            for (int i = 0; i < 10_000; i++) {
                p2c[P2C.pick(p2c, r1::nextInt)]++;
                rnd[r2.nextInt(100)]++;
            }
            int maxP = Arrays.stream(p2c).max().getAsInt(), maxR = Arrays.stream(rnd).max().getAsInt();
            return maxP <= 103 && maxR >= 115;
        }, true);

        // ---- Maglev hashing ----
        List<String> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) ten.add("be-" + i);
        check("maglev fills every slot", () -> { Maglev m = new Maglev(ten, 65_537); return Arrays.stream(m.table()).allMatch(x -> x >= 0); }, true);
        check("maglev balance: slots per backend differ by at most 1", () -> {
            int[] cnt = new int[10];
            for (int x : new Maglev(ten, 65_537).table()) cnt[x]++;
            return Arrays.stream(cnt).max().getAsInt() - Arrays.stream(cnt).min().getAsInt() <= 1;
        }, true);
        check("maglev small table by hand (M=7, 2 backends)", () -> Arrays.toString(new Maglev(List.of("A", "B"), 7, s -> s.equals("A") ? 3 : 0, s -> s.equals("A") ? 4 : 2).table()),
              "[1, 0, 1, 0, 0, 0, 1]");
        check("maglev same key -> same backend", () -> {
            Maglev m = new Maglev(ten, 65_537);
            return m.lookup("flow 10.0.0.1:5555->10.1.1.1:443").equals(m.lookup("flow 10.0.0.1:5555->10.1.1.1:443"));
        }, true);
        check("maglev removing 1 of 10 backends moves few other slots", () -> {
            int[] before = new Maglev(ten, 65_537).table();
            List<String> nine = new ArrayList<>(ten); nine.remove("be-3");
            int[] after = new Maglev(nine, 65_537).table();
            int moved = 0, kept = 0;
            for (int i = 0; i < before.length; i++) {
                if (ten.get(before[i]).equals("be-3")) continue;            // these must move
                kept++;
                if (!ten.get(before[i]).equals(nine.get(after[i]))) moved++;
            }
            return moved * 100.0 / kept < 5.0;                               // well under 5% disruption
        }, true);
        check("maglev empty backend list", () -> { try { new Maglev(List.of(), 7).lookup("k"); return "picked"; }
                                                    catch (IllegalStateException e) { return "no backend"; } }, "no backend");
        if (failed > 0) { System.out.println(failed + " test(s) failed"); System.exit(1); }
        System.out.println("all tests passed");
    }

    static String picks(SmoothWrr w, int n) {
        StringJoiner j = new StringJoiner(" ");
        for (int i = 0; i < n; i++) j.add(w.next());
        return j.toString();
    }

    static int failed = 0;

    static void check(String name, Supplier<Object> actual, Object expected) {
        Object got;
        try { got = actual.get(); }
        catch (RuntimeException e) { got = "threw " + e.getClass().getSimpleName(); }
        if (Objects.equals(got, expected)) System.out.println("PASS " + name);
        else { failed++; System.out.println("FAIL " + name + ": expected " + expected + ", got " + got); }
    }
}

/** nginx-style smooth weighted round robin. */
class SmoothWrr {
    final List<String> backends;
    final int[] weight;
    final int[] current;

    SmoothWrr(List<String> backends, int[] weights) {
        this.backends = backends;
        this.weight = weights.clone();
        this.current = new int[weights.length];
    }

    /** Each pick: add every weight to its current value; choose the largest current (ties: lowest index);
     *  subtract the total weight from the chosen one. Throw IllegalStateException if nothing can be picked. */
    String next() {
        int total = 0, best = -1;
        for (int i = 0; i < weight.length; i++) {
            if (weight[i] <= 0) continue;
            current[i] += weight[i];
            total += weight[i];
            if (best < 0 || current[i] > current[best]) best = i;
        }
        if (best < 0) throw new IllegalStateException("no backend");
        current[best] -= total;
        return backends.get(best);
    }
}

/** Least connections over n backends. */
class LeastConn {
    final int[] active;

    LeastConn(int n) { active = new int[n]; }

    /** Pick the backend with the fewest active connections (ties: lowest index), count it, return its index. */
    int acquire() {
        int best = 0;
        for (int i = 1; i < active.length; i++) if (active[i] < active[best]) best = i;
        active[best]++;
        return best;
    }

    /** A connection to backend i finished. Releasing an idle backend is a bug: IllegalStateException. */
    void release(int i) {
        if (active[i] == 0) throw new IllegalStateException("not active");
        active[i]--;
    }

    int[] active() { return active.clone(); }
}

/** Power of two random choices. */
class P2C {
    /** rnd.applyAsInt(bound) returns a value in [0, bound). Draw a first index i, then draw again until you get
     *  j != i (skip if only one backend). Return whichever has lower load; on a tie return i. Does not change load. */
    static int pick(int[] load, IntUnaryOperator rnd) {
        int n = load.length;
        int i = rnd.applyAsInt(n);
        if (n == 1) return i;
        int j = rnd.applyAsInt(n);
        while (j == i) j = rnd.applyAsInt(n);
        return load[j] < load[i] ? j : i;
    }
}

/** Maglev consistent hashing (Google, NSDI 2016). */
class Maglev {
    final List<String> backends;
    final int m;
    final int[] entry;

    Maglev(List<String> backends, int m) {
        this(backends, m, s -> Maglev.hash(s, 0x9E3779B97F4A7C15L), s -> Maglev.hash(s, 0xC2B2AE3D27D4EB4FL));
    }

    /** offsetHash and skipHash are injectable so a tiny table can be worked out by hand. m must be prime. */
    Maglev(List<String> backends, int m, java.util.function.ToLongFunction<String> offsetHash,
           java.util.function.ToLongFunction<String> skipHash) {
        this.backends = backends;
        this.m = m;
        this.entry = new int[m];
        Arrays.fill(entry, -1);
        if (!backends.isEmpty()) populate(offsetHash, skipHash);
    }

    /** For backend i: offset = offsetHash mod M, skip = skipHash mod (M - 1) + 1,
     *  permutation[i][j] = (offset + j * skip) mod M.
     *  Take turns over backends 0..N-1: each claims the next slot of its own permutation that is still free,
     *  until all M slots are filled. Use Math.floorMod for non-negative results. */
    void populate(java.util.function.ToLongFunction<String> offsetHash, java.util.function.ToLongFunction<String> skipHash) {
        int n = backends.size();
        long[] offset = new long[n], skip = new long[n];
        int[] next = new int[n];
        for (int i = 0; i < n; i++) {
            offset[i] = Math.floorMod(offsetHash.applyAsLong(backends.get(i)), (long) m);
            skip[i] = Math.floorMod(skipHash.applyAsLong(backends.get(i)), (long) (m - 1)) + 1;
        }
        int filled = 0;
        while (true) {
            for (int i = 0; i < n; i++) {
                int c = (int) ((offset[i] + next[i] * skip[i]) % m);
                while (entry[c] >= 0) {
                    next[i]++;
                    c = (int) ((offset[i] + next[i] * skip[i]) % m);
                }
                entry[c] = i;
                next[i]++;
                if (++filled == m) return;
            }
        }
    }

    /** Backend name for a flow key: entry[hash(key) mod M]. IllegalStateException when there are no backends. */
    String lookup(String key) {
        if (backends.isEmpty()) throw new IllegalStateException("no backend");
        return backends.get(entry[(int) Math.floorMod(hash(key, 0x165667B19E3779F9L), (long) m)]);
    }

    int[] table() { return entry.clone(); }

    /** Given: seeded FNV-1a 64 with a final mix. Deterministic across JVMs. */
    static long hash(String s, long seed) {
        long h = 0xcbf29ce484222325L ^ seed;
        for (int i = 0; i < s.length(); i++) { h ^= s.charAt(i); h *= 0x100000001b3L; }
        h ^= (h >>> 33); h *= 0xff51afd7ed558ccdL; h ^= (h >>> 33);
        return h;
    }
}
