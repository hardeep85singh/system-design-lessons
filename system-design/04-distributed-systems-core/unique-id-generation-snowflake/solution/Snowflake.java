import java.util.*;
import java.util.function.*;

public class Snowflake {
    public static void main(String[] args) {
        int failed = 0;
        final long EPOCH = 1_288_834_974_657L;   // Twitter's custom epoch (Nov 2010), in ms

        // ---------- layout and decode ----------
        Generator g = new Generator(new Scripted(EPOCH + 5), EPOCH, 3, 0);
        long id = g.nextId();
        failed += check("layout: ts<<22 | worker<<12 | seq", id == ((5L << 22) | (3L << 12)));
        long[] parts = decode(id);
        failed += check("decode returns {ts, worker, seq}", Arrays.equals(parts, new long[]{5, 3, 0}));
        long maxId = (((1L << 41) - 1) << 22) | (1023L << 12) | 4095L;
        failed += check("decode of the largest id", Arrays.equals(decode(maxId), new long[]{(1L << 41) - 1, 1023, 4095}));
        failed += check("largest id is still positive (sign bit unused)", maxId > 0);

        // ---------- validation ----------
        failed += check("worker id 1024 rejected", throwsIAE(() -> new Generator(new Scripted(EPOCH), EPOCH, 1024, 0)));
        failed += check("negative worker id rejected", throwsIAE(() -> new Generator(new Scripted(EPOCH), EPOCH, -1, 0)));
        failed += check("worker id 0 and 1023 allowed", !throwsIAE(() -> new Generator(new Scripted(EPOCH), EPOCH, 0, 0))
                && !throwsIAE(() -> new Generator(new Scripted(EPOCH), EPOCH, 1023, 0)));

        // ---------- sequence within a millisecond ----------
        Generator s = new Generator(new Scripted(EPOCH + 10, EPOCH + 10, EPOCH + 10, EPOCH + 11), EPOCH, 1, 0);
        long a = s.nextId(), b = s.nextId(), c = s.nextId(), d = s.nextId();
        failed += check("same ms increments sequence", decode(a)[2] == 0 && decode(b)[2] == 1 && decode(c)[2] == 2);
        failed += check("new ms resets sequence to 0", decode(d)[0] == 11 && decode(d)[2] == 0);
        failed += check("ids strictly increase", a < b && b < c && c < d);

        // ---------- sequence overflow: 4096 ids in one ms, the 4097th waits for the next ms ----------
        long[] calls = {0};
        LongSupplier frozenThenTick = () -> { calls[0]++; return calls[0] <= 4097 ? EPOCH + 50 : EPOCH + 51; };
        Generator o = new Generator(frozenThenTick, EPOCH, 2, 0);
        long last = -1;
        boolean inc = true;
        for (int i = 0; i < 4096; i++) { long x = o.nextId(); if (x <= last) inc = false; last = x; }
        long next = o.nextId();
        failed += check("4096 ids fit in one ms", inc && decode(last)[0] == 50 && decode(last)[2] == 4095);
        failed += check("overflow waits for next ms", decode(next)[0] == 51 && decode(next)[2] == 0 && next > last);

        // ---------- clock moving backwards ----------
        Generator back = new Generator(new Scripted(EPOCH + 100, EPOCH + 90), EPOCH, 1, 0);
        back.nextId();
        failed += check("clock 10 ms backwards with 0 tolerance throws", throwsISE(back::nextId));
        Generator tol = new Generator(new Scripted(EPOCH + 100, EPOCH + 97, EPOCH + 98, EPOCH + 100, EPOCH + 101), EPOCH, 1, 5);
        long t1 = tol.nextId(), t2 = tol.nextId();
        failed += check("small backward step within tolerance waits, stays increasing",
                t2 > t1 && decode(t2)[0] >= 100);
        Generator big = new Generator(new Scripted(EPOCH + 100, EPOCH + 50), EPOCH, 1, 5);
        big.nextId();
        failed += check("backward step beyond tolerance throws", throwsISE(big::nextId));
        failed += check("clock before epoch throws", throwsISE(() -> new Generator(new Scripted(EPOCH - 1), EPOCH, 1, 0).nextId()));

        // ---------- two workers never collide ----------
        Set<Long> seen = new HashSet<>();
        boolean unique = true;
        Generator w1 = new Generator(new Scripted(EPOCH + 7), EPOCH, 1, 0), w2 = new Generator(new Scripted(EPOCH + 7), EPOCH, 2, 0);
        for (int i = 0; i < 1000; i++) { unique &= seen.add(w1.nextId()); unique &= seen.add(w2.nextId()); }
        failed += check("two workers in the same ms produce distinct ids", unique && seen.size() == 2000);

        // ---------- large: 200k ids, monotonic and unique ----------
        long[] wall = {EPOCH * 3};
        LongSupplier steady = () -> wall[0]++ / 3;           // one ms per 3 reads
        Generator L = new Generator(steady, EPOCH, 9, 0);
        long prev = -1;
        boolean mono = true;
        for (int i = 0; i < 200_000; i++) { long x = L.nextId(); if (x <= prev) mono = false; prev = x; }
        failed += check("large: 200k ids strictly increasing", mono);

        // ---------- UUIDv7 bit layout ----------
        long[] u = uuidV7(0x0123456789ABL, 0xFFFF, -1L);
        failed += check("uuidv7: top 48 bits are unix ms", (u[0] >>> 16) == 0x0123456789ABL);
        failed += check("uuidv7: version nibble is 7", ((u[0] >>> 12) & 0xF) == 7);
        failed += check("uuidv7: rand_a keeps only 12 bits", (u[0] & 0xFFF) == 0xFFF);
        failed += check("uuidv7: variant bits are 10", (u[1] >>> 62) == 0b10);
        failed += check("uuidv7: rand_b keeps 62 bits", (u[1] & 0x3FFF_FFFF_FFFF_FFFFL) == 0x3FFF_FFFF_FFFF_FFFFL);
        long[] earlier = uuidV7(1000, 0xFFF, -1L), later = uuidV7(1001, 0, 0);
        failed += check("uuidv7: later ms sorts higher (unsigned compare of high word)",
                Long.compareUnsigned(earlier[0], later[0]) < 0);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    static boolean throwsIAE(Runnable r) {
        try { r.run(); return false; } catch (IllegalArgumentException e) { return true; }
    }

    static boolean throwsISE(Runnable r) {
        try { r.run(); return false; } catch (IllegalStateException e) { return true; }
    }

    // Test clock: returns the scripted values in order, then keeps adding 1 ms per read after the last one.
    static final class Scripted implements LongSupplier {
        final long[] v;
        int i = 0;
        long after;
        Scripted(long... v) { this.v = v; this.after = v[v.length - 1]; }
        public long getAsLong() { return i < v.length ? v[i++] : ++after; }
    }

    static final int WORKER_BITS = 10, SEQ_BITS = 12;
    static final long MAX_WORKER = (1L << WORKER_BITS) - 1;    // 1023
    static final long MAX_SEQ = (1L << SEQ_BITS) - 1;          // 4095

    // Snowflake: 1 sign bit (0) | 41 bits ms since custom epoch | 10 bits worker | 12 bits sequence.
    static final class Generator {
        final LongSupplier clock;     // wall clock in unix ms (injected)
        final long epoch, workerId, toleranceMs;
        long lastTs = -1, seq = 0;

        // toleranceMs: how far the clock may step backwards before we refuse (we wait out smaller steps).
        Generator(LongSupplier clock, long epoch, long workerId, long toleranceMs) {
            if (workerId < 0 || workerId > MAX_WORKER) throw new IllegalArgumentException("worker id out of range: " + workerId);
            this.clock = clock;
            this.epoch = epoch;
            this.workerId = workerId;
            this.toleranceMs = toleranceMs;
        }

        long nextId() {
            long ts = clock.getAsLong() - epoch;
            if (ts < 0) throw new IllegalStateException("clock is before the epoch");
            if (ts < lastTs) {
                if (lastTs - ts > toleranceMs) throw new IllegalStateException("clock moved backwards by " + (lastTs - ts) + " ms");
                while (ts < lastTs) ts = clock.getAsLong() - epoch;      // wait out a small step back
            }
            if (ts == lastTs) {
                seq = (seq + 1) & MAX_SEQ;
                if (seq == 0) {                                          // 4096 ids used in this ms
                    while (ts <= lastTs) ts = clock.getAsLong() - epoch;
                }
            } else {
                seq = 0;
            }
            lastTs = ts;
            return (ts << (WORKER_BITS + SEQ_BITS)) | (workerId << SEQ_BITS) | seq;
        }
    }

    // Split an id into {timestamp ms since epoch, worker id, sequence}.
    static long[] decode(long id) {
        return new long[]{id >>> (WORKER_BITS + SEQ_BITS), (id >>> SEQ_BITS) & MAX_WORKER, id & MAX_SEQ};
    }

    // UUIDv7 (RFC 9562) as two longs {high, low}:
    // high = 48-bit unix ms | 4-bit version (7) | 12-bit rand_a; low = 2-bit variant (10) | 62-bit rand_b.
    static long[] uuidV7(long unixMs, long randA, long randB) {
        long hi = ((unixMs & 0xFFFF_FFFF_FFFFL) << 16) | (0x7L << 12) | (randA & 0xFFF);
        long lo = (0b10L << 62) | (randB & 0x3FFF_FFFF_FFFF_FFFFL);
        return new long[]{hi, lo};
    }
}
