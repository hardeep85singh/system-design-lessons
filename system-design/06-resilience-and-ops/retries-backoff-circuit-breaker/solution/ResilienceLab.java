import java.util.*;
import java.util.function.DoubleSupplier;

public class ResilienceLab {
    public static void main(String[] args) {
        int failed = 0;

        failed += check("full jitter: uniform in [0, min(cap, base * 2^attempt))", () ->
            fullJitter(0, 100, 5000, () -> 0.5) == 50
            && fullJitter(3, 100, 5000, () -> 0.5) == 400
            && fullJitter(10, 100, 5000, () -> 0.5) == 2500
            && fullJitter(3, 100, 5000, () -> 0.0) == 0);

        failed += check("full jitter: huge attempt numbers do not overflow", () -> {
            long a = fullJitter(62, 100, 5000, () -> 0.5), b = fullJitter(1000, 100, 5000, () -> 0.999);
            return a == 2500 && b >= 0 && b < 5000;
        });

        failed += check("decorrelated jitter: min(cap, uniform(base, prev * 3))", () ->
            decorrelatedJitter(100, 100, 10_000, () -> 0.5) == 200
            && decorrelatedJitter(100, 100, 10_000, () -> 0.0) == 100
            && decorrelatedJitter(5000, 100, 10_000, () -> 0.99) == 10_000);

        failed += check("retry throttle: starts full, blocks at half, recovers on successes", () -> {
            RetryThrottle t = new RetryThrottle(10, 0.1);
            boolean start = t.allowRetry();
            for (int i = 0; i < 5; i++) t.onFailure();     // 10 -> 5
            boolean atHalf = t.allowRetry();               // must be strictly above half
            for (int i = 0; i < 10; i++) t.onSuccess();    // 5 -> 6
            boolean after = t.allowRetry();
            return start && !atHalf && after;
        });

        failed += check("retry throttle: tokens stay within [0, max]", () -> {
            RetryThrottle t = new RetryThrottle(4, 0.5);
            for (int i = 0; i < 100; i++) t.onFailure();
            boolean floor = t.tokensMilli() == 0;
            for (int i = 0; i < 100; i++) t.onSuccess();
            return floor && t.tokensMilli() == 4000;
        });

        failed += check("breaker: stays CLOSED until minimum calls are seen", () -> {
            CircuitBreaker cb = new CircuitBreaker(10, 5, 50, 1000, 2);
            for (int i = 0; i < 4; i++) { cb.tryAcquire(i); cb.record(i, false); }
            return cb.state() == State.CLOSED && cb.tryAcquire(5);
        });

        failed += check("breaker: opens when failure rate reaches the threshold", () -> {
            CircuitBreaker cb = new CircuitBreaker(10, 5, 50, 1000, 2);
            boolean[] ok = {true, false, true, false, false};   // 3 of 5 failed = 60%
            for (int i = 0; i < 5; i++) { cb.tryAcquire(i); cb.record(i, ok[i]); }
            return cb.state() == State.OPEN && !cb.tryAcquire(10);
        });

        failed += check("breaker: OPEN fails fast, then HALF_OPEN admits exactly N trial calls", () -> {
            CircuitBreaker cb = openBreaker(100);           // opened at t=100, openMs 1000, 2 permits
            boolean early = cb.tryAcquire(1099);
            boolean t1 = cb.tryAcquire(1100), t2 = cb.tryAcquire(1100), t3 = cb.tryAcquire(1101);
            return !early && cb.state() == State.HALF_OPEN && t1 && t2 && !t3;
        });

        failed += check("breaker: successful trials close it with a fresh window", () -> {
            CircuitBreaker cb = openBreaker(100);
            cb.tryAcquire(1100); cb.tryAcquire(1100);
            cb.record(1150, true); cb.record(1160, true);
            boolean closed = cb.state() == State.CLOSED;
            cb.tryAcquire(1200); cb.record(1200, false);    // one failure in a fresh window: below min calls
            return closed && cb.state() == State.CLOSED;
        });

        failed += check("breaker: failed trials re-open it and restart the open timer", () -> {
            CircuitBreaker cb = openBreaker(100);
            cb.tryAcquire(1100); cb.tryAcquire(1100);
            cb.record(1150, true); cb.record(1170, false);  // 50% >= 50%
            boolean reopened = cb.state() == State.OPEN;
            boolean stillOpen = !cb.tryAcquire(2169);
            boolean half = cb.tryAcquire(2170) && cb.state() == State.HALF_OPEN;
            return reopened && stillOpen && half;
        });

        failed += check("breaker: count-based window slides; old failures roll out", () -> {
            CircuitBreaker cb = new CircuitBreaker(4, 4, 50, 1000, 1);
            boolean[] seq = {false, true, true, true, false};
            for (int i = 0; i < seq.length; i++) { cb.tryAcquire(i); cb.record(i, seq[i]); }
            boolean closed = cb.state() == State.CLOSED;     // window S,S,S,F = 25%
            cb.tryAcquire(9); cb.record(9, false);           // window S,S,F,F = 50%
            return closed && cb.state() == State.OPEN;
        });

        failed += check("breaker: results recorded while OPEN are ignored", () -> {
            CircuitBreaker cb = openBreaker(100);
            for (int i = 0; i < 10; i++) cb.record(200 + i, true);   // stragglers from before it opened
            return cb.state() == State.OPEN && !cb.tryAcquire(500);
        });

        failed += check("bulkhead: caps concurrency and rejects unmatched release", () -> {
            Bulkhead b = new Bulkhead(2);
            boolean a = b.tryEnter(), c = b.tryEnter(), d = b.tryEnter();
            b.release();
            boolean e = b.tryEnter();
            Bulkhead z = new Bulkhead(0);
            boolean threw = false;
            try { new Bulkhead(1).release(); } catch (IllegalStateException ex) { threw = true; }
            return a && c && !d && e && !z.tryEnter() && threw && b.inUse() == 2;
        });

        failed += check("large: 100k calls through a 20 s outage", () -> {
            CircuitBreaker cb = new CircuitBreaker(100, 100, 50, 1000, 10);
            long reachedDuringOutage = 0, rejected = 0;
            for (long t = 0; t < 100_000; t++) {
                boolean down = t >= 20_000 && t < 40_000;
                if (!cb.tryAcquire(t)) { rejected++; continue; }
                if (down) reachedDuringOutage++;
                cb.record(t, !down);
            }
            return reachedDuringOutage < 600 && rejected > 19_000 && cb.state() == State.CLOSED;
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

    // Breaker with window 10, min calls 5, threshold 50%, open 1000 ms, 2 half-open permits, opened at time t.
    static CircuitBreaker openBreaker(long t) {
        CircuitBreaker cb = new CircuitBreaker(10, 5, 50, 1000, 2);
        for (int i = 0; i < 5; i++) { cb.tryAcquire(t); cb.record(t, false); }
        return cb;
    }

    // "Full jitter": sleep = floor(rnd * min(cap, base * 2^attempt)), rnd in [0, 1).
    // Must not overflow for large attempts.
    static long fullJitter(int attempt, long baseMs, long capMs, DoubleSupplier rnd) {
        long ceiling = capMs;
        if (attempt < 62 && baseMs <= (capMs >> attempt)) ceiling = Math.min(capMs, baseMs << attempt);
        return (long) Math.floor(rnd.getAsDouble() * ceiling);
    }

    // "Decorrelated jitter": sleep = min(cap, base + floor(rnd * (prev * 3 - base))).
    static long decorrelatedJitter(long prevMs, long baseMs, long capMs, DoubleSupplier rnd) {
        long hi = Math.max(baseMs, prevMs * 3);
        return Math.min(capMs, baseMs + (long) Math.floor(rnd.getAsDouble() * (hi - baseMs)));
    }

    // Client-side retry throttling in the style of gRPC's retry policy:
    // tokens start at max; each failure -1 (floor 0); each success +ratio (cap max);
    // a retry is allowed only while tokens > max / 2. Keep tokens in thousandths to stay exact.
    static class RetryThrottle {
        final long maxMilli, ratioMilli;
        long tokensMilli;

        RetryThrottle(int maxTokens, double tokenRatio) {
            this.maxMilli = maxTokens * 1000L;
            this.ratioMilli = Math.round(tokenRatio * 1000);
            this.tokensMilli = maxMilli;
        }

        long tokensMilli() { return tokensMilli; }

        void onFailure() {
            tokensMilli = Math.max(0, tokensMilli - 1000);
        }

        void onSuccess() {
            tokensMilli = Math.min(maxMilli, tokensMilli + ratioMilli);
        }

        boolean allowRetry() {
            return tokensMilli * 2 > maxMilli;
        }
    }

    enum State { CLOSED, OPEN, HALF_OPEN }

    // Count-based circuit breaker (Resilience4j-style semantics):
    //  CLOSED: every call is permitted. Outcomes go into a ring buffer of the last `windowSize` calls.
    //          After each record, if at least `minCalls` outcomes are in the window and
    //          failures * 100 >= failureRatePct * calls -> OPEN (remember the time, clear the window).
    //  OPEN: tryAcquire returns false until now - openedAt >= openMs; then the breaker moves to HALF_OPEN.
    //        Outcomes recorded while OPEN are ignored.
    //  HALF_OPEN: permit exactly `halfOpenPermits` calls. When that many outcomes are recorded, apply the
    //        same threshold to them: OPEN again (openedAt = time of the last record) or CLOSED with an empty window.
    static class CircuitBreaker {
        final int windowSize, minCalls, failureRatePct, halfOpenPermits;
        final long openMs;
        State state = State.CLOSED;
        long openedAt;
        final ArrayDeque<Boolean> window = new ArrayDeque<>();
        int failures;
        int permitsLeft, trialCalls, trialFailures;

        CircuitBreaker(int windowSize, int minCalls, int failureRatePct, long openMs, int halfOpenPermits) {
            this.windowSize = windowSize; this.minCalls = minCalls; this.failureRatePct = failureRatePct;
            this.openMs = openMs; this.halfOpenPermits = halfOpenPermits;
        }

        State state() { return state; }

        boolean tryAcquire(long nowMs) {
            if (state == State.OPEN) {
                if (nowMs - openedAt < openMs) return false;
                state = State.HALF_OPEN;
                permitsLeft = halfOpenPermits; trialCalls = 0; trialFailures = 0;
            }
            if (state == State.HALF_OPEN) {
                if (permitsLeft == 0) return false;
                permitsLeft--;
                return true;
            }
            return true;
        }

        void record(long nowMs, boolean success) {
            switch (state) {
                case OPEN -> { }
                case CLOSED -> {
                    window.addLast(success);
                    if (!success) failures++;
                    if (window.size() > windowSize && !window.pollFirst()) failures--;
                    if (window.size() >= minCalls && failures * 100L >= (long) failureRatePct * window.size()) open(nowMs);
                }
                case HALF_OPEN -> {
                    trialCalls++;
                    if (!success) trialFailures++;
                    if (trialCalls >= halfOpenPermits) {
                        if (trialFailures * 100L >= (long) failureRatePct * trialCalls) open(nowMs);
                        else { state = State.CLOSED; window.clear(); failures = 0; }
                    }
                }
            }
        }

        void open(long nowMs) {
            state = State.OPEN;
            openedAt = nowMs;
            window.clear();
            failures = 0;
        }
    }

    // Bulkhead: at most maxConcurrent calls in flight to one dependency. release() without a matching enter
    // throws IllegalStateException.
    static class Bulkhead {
        final int maxConcurrent;
        int inUse;

        Bulkhead(int maxConcurrent) { this.maxConcurrent = maxConcurrent; }

        int inUse() { return inUse; }

        boolean tryEnter() {
            if (inUse >= maxConcurrent) return false;
            inUse++;
            return true;
        }

        void release() {
            if (inUse == 0) throw new IllegalStateException("release without enter");
            inUse--;
        }
    }
}
