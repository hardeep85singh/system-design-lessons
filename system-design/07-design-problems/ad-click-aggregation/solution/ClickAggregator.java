import java.util.*;

public class ClickAggregator {
    public static void main(String[] args) {
        int failed = 0;

        // 1-minute tumbling windows, no allowed lateness
        Aggregator a = new Aggregator(60_000, 0);
        failed += check("nothing to emit", a.advanceWatermark(1_000_000).isEmpty());

        Aggregator b = new Aggregator(60_000, 0);
        b.process(new Click("c1", "ad1", 1_000));
        b.process(new Click("c2", "ad1", 2_000));
        b.process(new Click("c3", "ad2", 59_999));
        b.process(new Click("c4", "ad1", 60_000)); // exactly on the boundary: next window
        failed += check("window not closed before watermark reaches its end", b.advanceWatermark(59_999).isEmpty());
        failed += check("closes at end, sorted by ad", b.advanceWatermark(60_000).equals(List.of(
                new Result(0, "ad1", 2), new Result(0, "ad2", 1))));
        failed += check("boundary event in next window", b.advanceWatermark(120_000).equals(List.of(new Result(60_000, "ad1", 1))));

        // duplicates: same click id counted once
        Aggregator d = new Aggregator(60_000, 0);
        d.process(new Click("x", "ad9", 10));
        d.process(new Click("x", "ad9", 10));
        d.process(new Click("y", "ad9", 20));
        d.process(new Click("x", "ad9", 10));
        failed += check("dedupe by click id", d.advanceWatermark(60_000).equals(List.of(new Result(0, "ad9", 2))));
        failed += check("duplicates counted", d.duplicates() == 2);

        // out of order within allowed lateness is accepted; beyond it is dropped
        Aggregator l = new Aggregator(60_000, 10_000);
        l.process(new Click("e1", "ad1", 50_000));
        failed += check("lateness delays firing", l.advanceWatermark(65_000).isEmpty());
        failed += check("out-of-order click accepted", l.process(new Click("e2", "ad1", 5_000)));
        failed += check("fires at end + lateness", l.advanceWatermark(70_000).equals(List.of(new Result(0, "ad1", 2))));
        failed += check("too-late click rejected", !l.process(new Click("e3", "ad1", 1_000)));
        failed += check("late click counted", l.lateDropped() == 1);
        failed += check("watermark never moves back", l.advanceWatermark(50_000).isEmpty() && !l.process(new Click("e4", "ad1", 59_000)));
        failed += check("late counter after regression attempt", l.lateDropped() == 2);

        // one advance can close several windows, in time order
        Aggregator m = new Aggregator(10, 0);
        m.process(new Click("p", "z", 25));
        m.process(new Click("q", "a", 3));
        m.process(new Click("r", "a", 14));
        m.process(new Click("s", "b", 14));
        failed += check("multiple windows in order", m.advanceWatermark(30).equals(List.of(
                new Result(0, "a", 1), new Result(10, "a", 1), new Result(10, "b", 1), new Result(20, "z", 1))));
        failed += check("empty windows emit nothing", m.advanceWatermark(1_000).isEmpty());

        // reconciliation: stream (fast) vs batch (complete) results
        List<Result> stream = List.of(new Result(0, "ad1", 100), new Result(0, "ad2", 50), new Result(60_000, "ad1", 7));
        List<Result> batch  = List.of(new Result(0, "ad1", 100), new Result(0, "ad2", 52), new Result(60_000, "ad3", 4));
        failed += check("reconcile reports mismatches and missing keys", Aggregator.reconcile(stream, batch).equals(List.of(
                "0:ad2:50:52", "60000:ad1:7:0", "60000:ad3:0:4")));
        failed += check("reconcile identical", Aggregator.reconcile(batch, batch).isEmpty());
        failed += check("reconcile empty", Aggregator.reconcile(List.of(), List.of()).isEmpty());

        // large: 200,000 clicks over 100 windows, 10% retried duplicates, bounded disorder
        Aggregator big = new Aggregator(1_000, 2_000);
        Map<String, Long> expect = new HashMap<>();
        long total = 0, seed = 7;
        List<Result> out = new ArrayList<>();
        for (int i = 0; i < 200_000; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            long jitter = Math.floorMod(seed >>> 20, 1_500L);           // up to 1.5 s out of order
            long t = Math.max(0, i / 2 - jitter);                        // i/2 ms: 100 windows of 1 s
            String ad = "ad" + Math.floorMod(seed >>> 40, 50L);
            Click c = new Click("k" + i, ad, t);
            if (big.process(c)) { expect.merge((t / 1_000 * 1_000) + ":" + ad, 1L, Long::sum); total++; }
            if (i % 10 == 0) big.process(c);                             // retry: must not count
            if (i % 1_000 == 999) out.addAll(big.advanceWatermark(i / 2 - 1_500));
        }
        out.addAll(big.advanceWatermark(Long.MAX_VALUE / 2));
        long sum = 0;
        boolean match = true;
        for (Result r : out) {
            sum += r.count();
            if (expect.getOrDefault(r.windowStart() + ":" + r.adId(), -1L) != r.count()) match = false;
        }
        failed += check("large: no click lost to lateness", big.lateDropped() == 0 && total == 200_000);
        failed += check("large: 20,000 retries deduplicated", big.duplicates() == 20_000);
        failed += check("large: every (window, ad) count exact", match && sum == total && out.size() == expect.size());

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    record Click(String clickId, String adId, long eventTime) {}

    record Result(long windowStart, String adId, long count) {}

    /**
     * Event-time tumbling-window click counter with dedup, allowed lateness and a watermark.
     * A window [s, s + size) fires once, when watermark >= s + size + lateness. After that the
     * window is closed: its clicks are late, and its dedup state is freed.
     */
    static final class Aggregator {
        private final long size, lateness;
        private long watermark = Long.MIN_VALUE;
        private final TreeMap<Long, TreeMap<String, Long>> counts = new TreeMap<>();
        private final Map<Long, Set<String>> seen = new HashMap<>(); // dedup state scoped to the window
        private long late, dups;

        Aggregator(long windowSize, long allowedLateness) {
            this.size = windowSize;
            this.lateness = allowedLateness;
        }

        private long start(long t) { return Math.floorDiv(t, size) * size; }

        private boolean closed(long windowStart) {
            return watermark != Long.MIN_VALUE && windowStart + size + lateness <= watermark;
        }

        /** True if the click was counted. */
        boolean process(Click c) {
            long s = start(c.eventTime());
            if (closed(s)) { late++; return false; }
            if (!seen.computeIfAbsent(s, k -> new HashSet<>()).add(c.clickId())) { dups++; return false; }
            counts.computeIfAbsent(s, k -> new TreeMap<>()).merge(c.adId(), 1L, Long::sum);
            return true;
        }

        /** Move event time forward (never back) and emit every window that is now complete. */
        List<Result> advanceWatermark(long wm) {
            if (wm <= watermark) return List.of();
            watermark = wm;
            List<Result> out = new ArrayList<>();
            while (!counts.isEmpty() && closed(counts.firstKey())) {
                var e = counts.pollFirstEntry();
                for (var ad : e.getValue().entrySet()) out.add(new Result(e.getKey(), ad.getKey(), ad.getValue()));
                seen.remove(e.getKey());
            }
            return out;
        }

        long lateDropped() { return late; }

        long duplicates() { return dups; }

        /** "windowStart:adId:streamCount:batchCount" for every key whose counts differ (missing = 0), sorted. */
        static List<String> reconcile(List<Result> stream, List<Result> batch) {
            Map<String, long[]> both = new TreeMap<>();
            for (Result r : stream) both.computeIfAbsent(r.windowStart() + ":" + r.adId(), k -> new long[2])[0] += r.count();
            for (Result r : batch) both.computeIfAbsent(r.windowStart() + ":" + r.adId(), k -> new long[2])[1] += r.count();
            List<String> out = new ArrayList<>();
            for (var e : both.entrySet())
                if (e.getValue()[0] != e.getValue()[1]) out.add(e.getKey() + ":" + e.getValue()[0] + ":" + e.getValue()[1]);
            return out;
        }
    }
}
