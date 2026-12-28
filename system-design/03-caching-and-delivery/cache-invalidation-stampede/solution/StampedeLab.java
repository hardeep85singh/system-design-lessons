import java.util.*;
import java.util.function.LongSupplier;

public class StampedeLab {
    public static void main(String[] args) {
        int failed = 0;
        failed += t("first miss gets a lease, a second miss is told to wait", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            Result a = lc.get("k"), b = lc.get("k");
            return a.kind == Kind.MISS_WITH_LEASE && a.token > 0 && b.kind == Kind.HOT_MISS;
        });
        failed += t("set with the lease fills the cache and clears the lease", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            Result a = lc.get("k");
            boolean ok = lc.set("k", "v1", a.token);
            Result h = lc.get("k");
            return ok && h.kind == Kind.HIT && h.value.equals("v1");
        });
        failed += t("delete between lease and set rejects the stale set", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            Result reader = lc.get("k");          // reader misses, reads OLD value from the DB
            lc.delete("k");                        // writer commits NEW value, then deletes the key
            boolean stale = lc.set("k", "old", reader.token);
            Result next = lc.get("k");
            return !stale && next.kind == Kind.MISS_WITH_LEASE && next.token != reader.token;
        });
        failed += t("a made-up or reused token is rejected", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            Result a = lc.get("k");
            boolean wrong = lc.set("k", "x", a.token + 999);
            boolean first = lc.set("k", "v", a.token);
            boolean reuse = lc.set("k", "w", a.token);
            return !wrong && first && !reuse && lc.get("k").value.equals("v");
        });
        failed += t("set without ever getting a lease is rejected", () -> {
            LeaseCache lc = new LeaseCache(new Clock(), 10_000);
            return !lc.set("nolease", "v", 1) && lc.get("nolease").kind == Kind.MISS_WITH_LEASE;
        });
        failed += t("lease holder dies: a new lease is issued after the interval", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            Result a = lc.get("k");
            c.now += 9_999;
            Result wait = lc.get("k");
            c.now += 1;
            Result b = lc.get("k");
            boolean oldSet = lc.set("k", "late", a.token);
            boolean newSet = lc.set("k", "fresh", b.token);
            return wait.kind == Kind.HOT_MISS && b.kind == Kind.MISS_WITH_LEASE && !oldSet && newSet
                && lc.get("k").value.equals("fresh");
        });
        failed += t("delete of a missing key is harmless", () -> {
            LeaseCache lc = new LeaseCache(new Clock(), 10_000);
            lc.delete("ghost"); lc.delete("ghost");
            return lc.get("ghost").kind == Kind.MISS_WITH_LEASE;
        });
        failed += t("1000 simultaneous misses on one hot key cause one database read", () -> {
            Clock c = new Clock();
            LeaseCache lc = new LeaseCache(c, 10_000);
            int dbReads = 0; long token = 0;
            for (int i = 0; i < 1000; i++) {
                Result r = lc.get("hot");
                if (r.kind == Kind.MISS_WITH_LEASE) { dbReads++; token = r.token; }
            }
            lc.set("hot", "v", token);
            int hits = 0;
            for (int i = 0; i < 1000; i++) if (lc.get("hot").kind == Kind.HIT) hits++;
            return dbReads == 1 && hits == 1000;
        });
        failed += t("leases are per key (large)", () -> {
            LeaseCache lc = new LeaseCache(new Clock(), 10_000);
            Set<Long> tokens = new HashSet<>();
            for (int i = 0; i < 20_000; i++) {
                Result r = lc.get("k" + i);
                if (r.kind != Kind.MISS_WITH_LEASE) return false;
                tokens.add(r.token);
            }
            for (int i = 0; i < 20_000; i++) if (lc.get("k" + i).kind != Kind.HOT_MISS) return false;
            return tokens.size() == 20_000;
        });
        failed += t("xfetch: rand = 1 never recomputes early", () ->
            !XFetch.shouldRecompute(999, 1000, 50, 1.0, 1.0) && XFetch.shouldRecompute(1000, 1000, 50, 1.0, 1.0));
        failed += t("xfetch: small rand recomputes early, scaled by delta", () ->
            // -50 * ln(0.1) = 115.1 ms early; -5 * ln(0.1) = 11.5 ms early
            XFetch.shouldRecompute(890, 1000, 50, 1.0, 0.1) && !XFetch.shouldRecompute(880, 1000, 50, 1.0, 0.1)
            && !XFetch.shouldRecompute(980, 1000, 5, 1.0, 0.1));
        failed += t("xfetch: larger beta means earlier, delta 0 means never early", () ->
            XFetch.shouldRecompute(800, 1000, 50, 2.0, 0.1) && !XFetch.shouldRecompute(800, 1000, 50, 1.0, 0.1)
            && !XFetch.shouldRecompute(999, 1000, 0, 5.0, 0.0001));
        System.exit(failed == 0 ? 0 : 1);
    }

    static class Clock implements LongSupplier { long now = 0; public long getAsLong() { return now; } }

    interface Case { boolean run(); }

    static int t(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

enum Kind { HIT, MISS_WITH_LEASE, HOT_MISS }

final class Result {
    final Kind kind; final String value; final long token;
    Result(Kind kind, String value, long token) { this.kind = kind; this.value = value; this.token = token; }
}

// Facebook-style memcache leases (NSDI 2013), simplified to one node:
//  - get on a miss hands out a lease token, at most one per key per leaseIntervalMs;
//    other misses in that interval get HOT_MISS (wait and retry) instead of hitting the DB.
//  - set succeeds only with the key's current token (the most recent one issued and not yet used or invalidated), and consumes it.
//  - delete removes the value and invalidates any outstanding lease, so a reader holding an
//    old value from before the write cannot install it.
class LeaseCache {
    private final LongSupplier clock;
    private final long leaseIntervalMs;
    private final Map<String, String> values = new HashMap<>();
    private final Map<String, long[]> leases = new HashMap<>(); // key -> {token, issuedAt}
    private long nextToken = 1;

    LeaseCache(LongSupplier clock, long leaseIntervalMs) { this.clock = clock; this.leaseIntervalMs = leaseIntervalMs; }

    Result get(String key) {
        String v = values.get(key);
        if (v != null) return new Result(Kind.HIT, v, 0);
        long now = clock.getAsLong();
        long[] lease = leases.get(key);
        if (lease != null && now - lease[1] < leaseIntervalMs) return new Result(Kind.HOT_MISS, null, 0);
        long token = nextToken++;
        leases.put(key, new long[]{token, now});
        return new Result(Kind.MISS_WITH_LEASE, null, token);
    }

    boolean set(String key, String value, long token) {
        long[] lease = leases.get(key);
        if (lease == null || lease[0] != token) return false;
        leases.remove(key);
        values.put(key, value);
        return true;
    }

    void delete(String key) {
        values.remove(key);
        leases.remove(key);
    }
}

// Probabilistic early expiration (Vattani, Chierichetti, Lowenstein, VLDB 2015).
// Recompute when now - delta * beta * ln(rand) >= expiry, with rand in (0, 1].
// delta = how long the recomputation takes; beta > 1 favours earlier recomputation.
class XFetch {
    static boolean shouldRecompute(long now, long expiry, long deltaMs, double beta, double rand) {
        return now - deltaMs * beta * Math.log(rand) >= expiry;
    }
}
