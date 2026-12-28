import java.util.*;
import java.util.function.Function;
import java.util.function.LongSupplier;

public class RateLimitService {

    public static void main(String[] args) {
        int failed = 0;

        failed += check("first request allowed, headers set", () -> {
            Env e = new Env(5, 1.0);
            Decision d = e.node().check("user:1", 1);
            return d.allowed() && d.remaining() == 4
                && d.headers().get("RateLimit-Limit").equals("5")
                && d.headers().get("RateLimit-Remaining").equals("4")
                && !d.headers().containsKey("Retry-After");
        });
        failed += check("burst up to capacity, then 429 with Retry-After", () -> {
            Env e = new Env(5, 1.0);
            Limiter n = e.node();
            for (int i = 0; i < 5; i++) if (!n.check("k", 1).allowed()) return false;
            Decision d = n.check("k", 1);
            return !d.allowed() && d.remaining() == 0 && d.retryAfterMillis() == 1000
                && d.headers().get("Retry-After").equals("1");
        });
        failed += check("refill over time (2.5 s at 1/s)", () -> {
            Env e = new Env(5, 1.0);
            Limiter n = e.node();
            for (int i = 0; i < 5; i++) n.check("k", 1);
            e.now += 2500;
            boolean a = n.check("k", 1).allowed(), b = n.check("k", 1).allowed();
            Decision c = n.check("k", 1);
            return a && b && !c.allowed() && c.retryAfterMillis() == 500 && c.headers().get("Retry-After").equals("1");
        });
        failed += check("idle bucket never exceeds capacity", () -> {
            Env e = new Env(5, 1.0);
            Limiter n = e.node();
            n.check("k", 1);
            e.now += 1_000_000;
            int ok = 0;
            for (int i = 0; i < 10; i++) if (n.check("k", 1).allowed()) ok++;
            return ok == 5;
        });
        failed += check("keys are independent", () -> {
            Env e = new Env(1, 1.0);
            Limiter n = e.node();
            return n.check("a", 1).allowed() && !n.check("a", 1).allowed() && n.check("b", 1).allowed();
        });
        failed += check("weighted cost; cost above capacity rejected", () -> {
            Env e = new Env(10, 1.0);
            Limiter n = e.node();
            boolean a = n.check("k", 7).allowed();
            Decision b = n.check("k", 7);             // 3 left, needs 4 more -> 4 s
            boolean bad = false;
            try { n.check("k", 11); } catch (IllegalArgumentException x) { bad = true; }
            return a && !b.allowed() && b.retryAfterMillis() == 4000 && b.remaining() == 3 && bad;
        });
        failed += check("denied request does not consume tokens", () -> {
            Env e = new Env(2, 1.0);
            Limiter n = e.node();
            n.check("k", 2);
            for (int i = 0; i < 5; i++) n.check("k", 1);   // all denied
            e.now += 1000;
            return n.check("k", 1).allowed();
        });
        failed += check("three nodes sharing the store admit exactly capacity", () -> {
            Env e = new Env(10, 1.0);
            Limiter[] nodes = {e.node(), e.node(), e.node()};
            int ok = 0;
            for (int i = 0; i < 30; i++) if (nodes[i % 3].check("tenant:9", 1).allowed()) ok++;
            return ok == 10;
        });
        failed += check("demo: non-atomic read-modify-write over-admits", () -> {
            // Two nodes both read tokens = 1, both decide 'allow', both write 0. Two admitted, one allowed.
            Map<String, double[]> kv = new HashMap<>();
            kv.put("k", new double[]{1, 0});
            double r1 = kv.get("k")[0], r2 = kv.get("k")[0];
            boolean a1 = r1 >= 1, a2 = r2 >= 1;
            kv.put("k", new double[]{r1 - 1, 0}); kv.put("k", new double[]{r2 - 1, 0});
            return a1 && a2;   // this is the bug the atomic eval prevents
        });
        failed += check("store down: fail-open allows, fail-closed denies", () -> {
            Env e = new Env(5, 1.0);
            e.store.down = true;
            Decision open = new Limiter(e.store, () -> e.now, 5, 1.0, true).check("k", 1);
            Decision closed = new Limiter(e.store, () -> e.now, 5, 1.0, false).check("k", 1);
            return open.allowed() && open.degraded() && !closed.allowed() && closed.degraded();
        });
        failed += check("one store round trip per check", () -> {
            Env e = new Env(5, 1.0);
            Limiter n = e.node();
            for (int i = 0; i < 8; i++) n.check("k", 1);
            return e.store.calls == 8;
        });
        failed += check("large: 10,000 requests over 10 s from 3 nodes at 100/s", () -> {
            Env e = new Env(100, 100.0);
            Limiter[] nodes = {e.node(), e.node(), e.node()};
            int ok = 0;
            for (int t = 0; t < 10_000; t++) {
                e.now = t;
                if (nodes[t % 3].check("api", 1).allowed()) ok++;
            }
            return ok >= 1098 && ok <= 1100;   // 100 burst + ~999.9 refilled
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static class Env {
        long now = 0;
        final Store store = new Store();
        final long capacity; final double rate;
        Env(long capacity, double rate) { this.capacity = capacity; this.rate = rate; }
        Limiter node() { return new Limiter(store, () -> now, capacity, rate, true); }
    }

    interface Case { boolean run(); }

    static int check(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }

    // ---------------------------------------------------------------
    // Stand-in for Redis: eval() runs a function on one key's state atomically, like a Lua script
    // (Redis runs a script to completion before serving any other command).
    static class Store {
        final Map<String, double[]> data = new HashMap<>();   // key -> {tokens, lastRefillMillis}
        boolean down;
        int calls;

        synchronized <T> T eval(String key, Function<double[], T> script) {
            calls++;
            if (down) throw new IllegalStateException("store unavailable");
            double[] s = data.computeIfAbsent(key, k -> new double[]{Double.NaN, 0});   // NaN = no bucket yet
            return script.apply(s);
        }
    }

    record Decision(boolean allowed, long remaining, long retryAfterMillis, boolean degraded,
                    Map<String, String> headers) {}

    // ---------------------------------------------------------------
    // Token bucket per key, state in the shared store, updated in one atomic eval per request.
    static class Limiter {
        final Store store;
        final LongSupplier clock;
        final long capacity;
        final double ratePerSec;
        final boolean failOpen;

        Limiter(Store store, LongSupplier clock, long capacity, double ratePerSec, boolean failOpen) {
            this.store = store; this.clock = clock; this.capacity = capacity;
            this.ratePerSec = ratePerSec; this.failOpen = failOpen;
        }

        Decision check(String key, long cost) {
            if (cost < 1 || cost > capacity) throw new IllegalArgumentException("cost out of range");
            long now = clock.getAsLong();
            double[] result;
            try {
                // The whole read-refill-decide-write runs inside one atomic eval.
                result = store.eval(key, s -> {
                    double tokens = Double.isNaN(s[0]) ? capacity : s[0];
                    double elapsed = Math.max(0, now - s[1]);
                    if (!Double.isNaN(s[0])) tokens = Math.min(capacity, tokens + elapsed * ratePerSec / 1000.0);
                    boolean ok = tokens >= cost;
                    if (ok) tokens -= cost;
                    s[0] = tokens;
                    s[1] = now;
                    return new double[]{ok ? 1 : 0, tokens};
                });
            } catch (IllegalStateException down) {
                Map<String, String> h = new LinkedHashMap<>();
                h.put("RateLimit-Limit", String.valueOf(capacity));
                if (!failOpen) h.put("Retry-After", "1");
                return new Decision(failOpen, failOpen ? capacity : 0, failOpen ? 0 : 1000, true, h);
            }
            boolean ok = result[0] == 1;
            double tokens = result[1];
            long remaining = (long) Math.floor(tokens);
            long retry = ok ? 0 : (long) Math.ceil((cost - tokens) / ratePerSec * 1000.0);
            long resetSec = (long) Math.ceil((capacity - tokens) / ratePerSec);   // until full again

            Map<String, String> h = new LinkedHashMap<>();
            h.put("RateLimit-Limit", String.valueOf(capacity));
            h.put("RateLimit-Remaining", String.valueOf(remaining));
            h.put("RateLimit-Reset", String.valueOf(resetSec));
            if (!ok) h.put("Retry-After", String.valueOf((retry + 999) / 1000));
            return new Decision(ok, remaining, retry, false, h);
        }
    }
}
