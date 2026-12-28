import java.util.*;
import java.util.function.*;

public class Clocks {
    public static void main(String[] args) {
        int failed = 0;

        // ---- Lamport ----
        Lamport p = new Lamport(), q = new Lamport();
        long s1 = p.tick();            // p sends at 1
        long r1 = q.receive(s1);       // q: max(0,1)+1 = 2
        failed += check("lamport send then receive", r1 == 2 && s1 == 1);
        q.tick(); q.tick();            // q = 4
        long r2 = p.receive(q.tick()); // q sends 5, p: max(1,5)+1 = 6
        failed += check("lamport receive jumps forward", r2 == 6);
        Lamport z = new Lamport();
        failed += check("lamport receive of older stamp still advances", z.receive(0) == 1 && z.receive(0) == 2);

        // ---- Vector clocks ----
        Map<String, Long> empty = Map.of();
        failed += check("vc empty vs empty is EQUAL", compare(empty, empty) == Order.EQUAL);
        failed += check("vc missing entry counts as 0", compare(Map.of("A", 0L), empty) == Order.EQUAL);
        failed += check("vc before", compare(Map.of("A", 1L), Map.of("A", 2L, "B", 1L)) == Order.BEFORE);
        failed += check("vc after", compare(Map.of("A", 3L, "B", 1L), Map.of("A", 2L)) == Order.AFTER);
        failed += check("vc concurrent (sibling writes)", compare(Map.of("A", 2L, "B", 1L), Map.of("A", 1L, "B", 2L)) == Order.CONCURRENT);
        failed += check("vc concurrent disjoint nodes", compare(Map.of("A", 1L), Map.of("B", 1L)) == Order.CONCURRENT);
        failed += check("vc equal", compare(Map.of("A", 2L, "C", 5L), Map.of("C", 5L, "A", 2L)) == Order.EQUAL);
        Map<String, Long> m = merge(Map.of("A", 2L, "B", 1L), Map.of("A", 1L, "B", 4L, "C", 1L));
        failed += check("vc merge is pointwise max", m.equals(Map.of("A", 2L, "B", 4L, "C", 1L)));
        Map<String, Long> src = new HashMap<>(Map.of("A", 1L));
        merge(src, Map.of("A", 9L));
        failed += check("vc merge does not mutate input", src.get("A") == 1L);
        // larger case: 1000 nodes, b dominates a in exactly one entry
        Map<String, Long> big1 = new HashMap<>(), big2 = new HashMap<>();
        for (int i = 0; i < 1000; i++) { big1.put("n" + i, (long) i); big2.put("n" + i, (long) i); }
        big2.put("n500", 501L);
        failed += check("vc large BEFORE", compare(big1, big2) == Order.BEFORE);
        big1.put("n7", 100L);
        failed += check("vc large CONCURRENT", compare(big1, big2) == Order.CONCURRENT);

        // ---- Hybrid logical clock (physical time injected) ----
        long[] wall = {10};
        Hlc h = new Hlc(() -> wall[0]);
        failed += check("hlc first event takes physical time", Arrays.equals(h.now(), new long[]{10, 0}));
        failed += check("hlc same ms bumps counter", Arrays.equals(h.now(), new long[]{10, 1}));
        wall[0] = 12;
        failed += check("hlc clock advanced resets counter", Arrays.equals(h.now(), new long[]{12, 0}));
        // message from a node whose clock is ahead (l=20,c=3); local wall still 12
        failed += check("hlc receive from future adopts l, c+1", Arrays.equals(h.receive(20, 3), new long[]{20, 4}));
        failed += check("hlc stays ahead while wall lags", Arrays.equals(h.now(), new long[]{20, 5}));
        failed += check("hlc receive equal l takes max counter + 1", Arrays.equals(h.receive(20, 9), new long[]{20, 10}));
        failed += check("hlc receive older message only bumps local", Arrays.equals(h.receive(15, 50), new long[]{20, 11}));
        wall[0] = 30;
        failed += check("hlc wall catches up resets counter", Arrays.equals(h.receive(25, 7), new long[]{30, 0}));
        failed += check("hlc compare orders by l then c", compareHlc(new long[]{20, 11}, new long[]{30, 0}) < 0
                && compareHlc(new long[]{30, 2}, new long[]{30, 1}) > 0 && compareHlc(new long[]{5, 5}, new long[]{5, 5}) == 0);

        // ---- TrueTime-style commit wait ----
        // Fake TT: each call advances true time by 2 ms; uncertainty +-3 ms.
        long[] t = {100};
        Supplier<long[]> tt = () -> { long now = t[0]; t[0] += 2; return new long[]{now - 3, now + 3}; };
        long[] cw = commitWait(tt);
        // s = latest of first call = 103; earliest must exceed 103 -> true time >= 107 -> call at 108 (earliest 105)
        failed += check("commit wait picks latest as timestamp", cw[0] == 103);
        failed += check("commit wait returns once earliest > s", cw[1] > cw[0] && cw[1] == 105);
        long[] t2 = {0};
        Supplier<long[]> exact = () -> { long now = t2[0]; t2[0] += 1; return new long[]{now, now}; };
        long[] cw2 = commitWait(exact);
        failed += check("commit wait with zero uncertainty waits one tick", cw2[0] == 0 && cw2[1] == 1);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    // Lamport clock: one counter per process.
    static final class Lamport {
        long time = 0;

        // Local event or send: advance and return the new time (stamp the message with it).
        long tick() {
            return ++time;
        }

        // Receive a message stamped msgTime: jump past it.
        long receive(long msgTime) {
            time = Math.max(time, msgTime) + 1;
            return time;
        }
    }

    enum Order { BEFORE, AFTER, EQUAL, CONCURRENT }

    // Compare two vector clocks. A node missing from a map counts as 0.
    // BEFORE: a <= b in every entry and a != b (a happened-before b).
    static Order compare(Map<String, Long> a, Map<String, Long> b) {
        boolean aLess = false, bLess = false;
        Set<String> keys = new HashSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String k : keys) {
            long x = a.getOrDefault(k, 0L), y = b.getOrDefault(k, 0L);
            if (x < y) aLess = true;
            else if (x > y) bLess = true;
            if (aLess && bLess) return Order.CONCURRENT;
        }
        if (aLess) return Order.BEFORE;
        if (bLess) return Order.AFTER;
        return Order.EQUAL;
    }

    // Pointwise max, as a new map. Inputs are not modified.
    static Map<String, Long> merge(Map<String, Long> a, Map<String, Long> b) {
        Map<String, Long> out = new HashMap<>(a);
        for (Map.Entry<String, Long> e : b.entrySet()) out.merge(e.getKey(), e.getValue(), Math::max);
        return out;
    }

    // Hybrid logical clock (Kulkarni et al.). Timestamps are {l, c}.
    static final class Hlc {
        final LongSupplier physical;
        long l = 0, c = 0;

        Hlc(LongSupplier physical) { this.physical = physical; }

        // Local event or send.
        long[] now() {
            long pt = physical.getAsLong();
            long nl = Math.max(l, pt);
            c = (nl == l) ? c + 1 : 0;
            l = nl;
            return new long[]{l, c};
        }

        // Receive a message stamped {ml, mc}.
        long[] receive(long ml, long mc) {
            long pt = physical.getAsLong();
            long nl = Math.max(Math.max(l, ml), pt);
            if (nl == l && nl == ml) c = Math.max(c, mc) + 1;
            else if (nl == l) c = c + 1;
            else if (nl == ml) c = mc + 1;
            else c = 0;
            l = nl;
            return new long[]{l, c};
        }
    }

    static int compareHlc(long[] a, long[] b) {
        int x = Long.compare(a[0], b[0]);
        return x != 0 ? x : Long.compare(a[1], b[1]);
    }

    // TrueTime commit wait. ttNow returns {earliest, latest}.
    // Pick s = latest of the first reading, then keep reading until earliest > s.
    // Returns {s, earliest of the reading that ended the wait}.
    static long[] commitWait(Supplier<long[]> ttNow) {
        long s = ttNow.get()[1];
        while (true) {
            long[] iv = ttNow.get();
            if (iv[0] > s) return new long[]{s, iv[0]};
        }
    }
}
