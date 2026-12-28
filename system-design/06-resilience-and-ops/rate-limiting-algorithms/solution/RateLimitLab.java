import java.util.*;

public class RateLimitLab {
    public static void main(String[] args) {
        int failed = 0;

        failed += check("token bucket: starts full, allows a burst up to capacity", () -> {
            TokenBucket b = new TokenBucket(5, 1);
            int ok = 0;
            for (int i = 0; i < 6; i++) if (b.tryAcquire(0, 1)) ok++;
            return ok == 5;
        });

        failed += check("token bucket: refills over time but never above capacity", () -> {
            TokenBucket b = new TokenBucket(5, 1);
            for (int i = 0; i < 5; i++) b.tryAcquire(0, 1);
            boolean one = b.tryAcquire(1000, 1) && !b.tryAcquire(1000, 1);
            int ok = 0;
            for (int i = 0; i < 10; i++) if (b.tryAcquire(60_000, 1)) ok++;
            return one && ok == 5;
        });

        failed += check("token bucket: fractional refill (2 tokens/s)", () -> {
            TokenBucket b = new TokenBucket(1, 2);
            boolean first = b.tryAcquire(0, 1);
            boolean at250 = b.tryAcquire(250, 1);   // only half a token
            boolean at500 = b.tryAcquire(500, 1);   // one full token now
            return first && !at250 && at500;
        });

        failed += check("token bucket: weighted cost, and cost above capacity is never allowed", () -> {
            TokenBucket b = new TokenBucket(5, 1);
            boolean a = b.tryAcquire(0, 3), c = b.tryAcquire(0, 3), d = b.tryAcquire(0, 2);
            TokenBucket big = new TokenBucket(5, 1000);
            return a && !c && d && !big.tryAcquire(10_000, 6);
        });

        failed += check("token bucket: a clock that goes backwards adds no tokens", () -> {
            TokenBucket b = new TokenBucket(2, 1);
            b.tryAcquire(5000, 1); b.tryAcquire(5000, 1);
            boolean back = b.tryAcquire(1000, 1);
            boolean later = b.tryAcquire(6000, 1);
            return !back && later;
        });

        failed += check("token bucket: zero capacity rejects everything", () -> {
            TokenBucket b = new TokenBucket(0, 10);
            return !b.tryAcquire(0, 1) && !b.tryAcquire(100_000, 1);
        });

        failed += check("leaky bucket: queue fills to capacity, then drains at a fixed rate", () -> {
            LeakyBucket l = new LeakyBucket(3, 1);
            int ok = 0;
            for (int i = 0; i < 5; i++) if (l.offer(0)) ok++;
            boolean afterOne = l.offer(1000) && !l.offer(1000);
            boolean afterLong = l.offer(10_000) && l.offer(10_000) && l.offer(10_000) && !l.offer(10_000);
            return ok == 3 && afterOne && afterLong;
        });

        failed += check("fixed window: allows 2x the limit across a boundary", () -> {
            FixedWindow f = new FixedWindow(5, 1000);
            int ok = 0;
            for (int i = 0; i < 5; i++) if (f.tryAcquire(999)) ok++;
            for (int i = 0; i < 6; i++) if (f.tryAcquire(1000)) ok++;
            return ok == 10;
        });

        failed += check("fixed window: zero limit and negative time", () -> {
            FixedWindow z = new FixedWindow(0, 1000);
            FixedWindow f = new FixedWindow(1, 1000);
            return !z.tryAcquire(5) && f.tryAcquire(-1) && !f.tryAcquire(-500) && f.tryAcquire(0);
        });

        failed += check("sliding log: blocks the boundary burst, window is (now - w, now]", () -> {
            SlidingLog s = new SlidingLog(5, 1000);
            int ok = 0;
            for (int i = 0; i < 5; i++) if (s.tryAcquire(999)) ok++;
            boolean at1000 = s.tryAcquire(1000);
            boolean at1998 = s.tryAcquire(1998);
            boolean at1999 = s.tryAcquire(1999);
            return ok == 5 && !at1000 && !at1998 && at1999;
        });

        failed += check("sliding log: memory stays bounded by the limit", () -> {
            SlidingLog s = new SlidingLog(3, 1000);
            for (int t = 0; t < 10_000; t++) s.tryAcquire(t);
            return s.size() <= 3;
        });

        failed += check("sliding window counter: weights the previous window", () -> {
            SlidingWindowCounter c = new SlidingWindowCounter(10, 1000);
            int ok = 0;
            for (int i = 0; i < 11; i++) if (c.tryAcquire(900)) ok++;          // window 0: 10 allowed
            int ok2 = 0;
            for (int i = 0; i < 5; i++) if (c.tryAcquire(1200)) ok2++;         // 10*0.8 + n < 10: n = 0,1 -> 2 allowed
            int ok3 = 0;
            for (int i = 0; i < 20; i++) if (c.tryAcquire(2500)) ok3++;        // prev = 2: 2*0.5 + n < 10 -> 9 allowed
            return ok == 10 && ok2 == 2 && ok3 == 9;
        });

        failed += check("sliding window counter: an idle gap of 2+ windows forgets the past", () -> {
            SlidingWindowCounter c = new SlidingWindowCounter(4, 1000);
            for (int i = 0; i < 4; i++) c.tryAcquire(500);
            int ok = 0;
            for (int i = 0; i < 6; i++) if (c.tryAcquire(5100)) ok++;
            return ok == 4;
        });

        failed += check("large: 1M requests at 1 ms spacing through a 100/s, burst-10 bucket", () -> {
            TokenBucket b = new TokenBucket(10, 100);
            long ok = 0;
            for (long t = 0; t < 1_000_000; t++) if (b.tryAcquire(t, 1)) ok++;
            SlidingLog s = new SlidingLog(100, 1000);
            long ok2 = 0;
            for (long t = 0; t < 1_000_000; t++) if (s.tryAcquire(t)) ok2++;
            return ok == 100_009 && ok2 == 100_000;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Case { boolean run() throws Exception; }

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

    // All limiters take the current time in milliseconds as an argument, so tests are deterministic.

    // Token bucket. Starts full. Refills ratePerSec tokens per second, capped at capacity.
    // Tip: keep tokens in thousandths (milli-tokens) as a long: elapsedMs * ratePerSec is then exact.
    static class TokenBucket {
        final long capacity, ratePerSec;
        long milliTokens;
        long lastMs = Long.MIN_VALUE;

        TokenBucket(long capacity, long ratePerSec) {
            this.capacity = capacity; this.ratePerSec = ratePerSec; this.milliTokens = capacity * 1000;
        }

        boolean tryAcquire(long nowMs, long cost) {
            if (lastMs != Long.MIN_VALUE && nowMs > lastMs)
                milliTokens = Math.min(capacity * 1000, milliTokens + (nowMs - lastMs) * ratePerSec);
            if (lastMs == Long.MIN_VALUE || nowMs > lastMs) lastMs = nowMs;
            if (milliTokens < cost * 1000) return false;
            milliTokens -= cost * 1000;
            return true;
        }
    }

    // Leaky bucket as a queue: holds up to `capacity` pending requests, drains leakPerSec per second.
    // offer() returns true if the request fits in the queue (it will be processed at the drain rate).
    static class LeakyBucket {
        final long capacity, leakPerSec;
        long milliLevel;
        long lastMs = Long.MIN_VALUE;

        LeakyBucket(long capacity, long leakPerSec) { this.capacity = capacity; this.leakPerSec = leakPerSec; }

        boolean offer(long nowMs) {
            if (lastMs != Long.MIN_VALUE && nowMs > lastMs)
                milliLevel = Math.max(0, milliLevel - (nowMs - lastMs) * leakPerSec);
            if (lastMs == Long.MIN_VALUE || nowMs > lastMs) lastMs = nowMs;
            if (milliLevel + 1000 > capacity * 1000) return false;
            milliLevel += 1000;
            return true;
        }
    }

    // Fixed window counter: at most `limit` requests in each window [k*w, (k+1)*w). Use floorDiv for negative times.
    static class FixedWindow {
        final long limit, windowMs;
        long currentWindow = Long.MIN_VALUE, count;

        FixedWindow(long limit, long windowMs) { this.limit = limit; this.windowMs = windowMs; }

        boolean tryAcquire(long nowMs) {
            long w = Math.floorDiv(nowMs, windowMs);
            if (w != currentWindow) { currentWindow = w; count = 0; }
            if (count >= limit) return false;
            count++;
            return true;
        }
    }

    // Sliding log: remember the timestamps of allowed requests; allow if fewer than `limit` lie in (now - w, now].
    // Rejected requests are not logged.
    static class SlidingLog {
        final long limit, windowMs;
        final ArrayDeque<Long> log = new ArrayDeque<>();

        SlidingLog(long limit, long windowMs) { this.limit = limit; this.windowMs = windowMs; }

        int size() { return log.size(); }

        boolean tryAcquire(long nowMs) {
            while (!log.isEmpty() && log.peekFirst() <= nowMs - windowMs) log.pollFirst();
            if (log.size() >= limit) return false;
            log.addLast(nowMs);
            return true;
        }
    }

    // Sliding window counter (the approximation Cloudflare described): keep counts for the current and the
    // previous fixed window. estimate = prev * (w - elapsedInCurrent) / w + curr. Allow if estimate < limit,
    // then curr++. Compare in integers: prev * (w - elapsed) + curr * w < limit * w.
    // If the current window is two or more windows after the last one seen, prev = 0.
    static class SlidingWindowCounter {
        final long limit, windowMs;
        long currWindow = Long.MIN_VALUE, curr, prev;

        SlidingWindowCounter(long limit, long windowMs) { this.limit = limit; this.windowMs = windowMs; }

        boolean tryAcquire(long nowMs) {
            long w = Math.floorDiv(nowMs, windowMs);
            if (w != currWindow) {
                prev = (currWindow != Long.MIN_VALUE && w == currWindow + 1) ? curr : 0;
                curr = 0;
                currWindow = w;
            }
            long elapsed = nowMs - w * windowMs;
            if (prev * (windowMs - elapsed) + curr * windowMs >= limit * windowMs) return false;
            curr++;
            return true;
        }
    }
}
