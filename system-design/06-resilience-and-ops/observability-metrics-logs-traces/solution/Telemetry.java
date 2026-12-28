import java.util.*;
import java.util.function.Supplier;

public class Telemetry {

    public static void main(String[] args) {
        int failed = 0;

        // ---------- W3C traceparent ----------
        String good = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        failed += check("traceparent parses a valid header", () -> {
            TraceContext c = TraceContext.parse(good);
            return c != null && c.traceId().equals("4bf92f3577b34da6a3ce929d0e0e4736")
                && c.spanId().equals("00f067aa0ba902b7") && c.sampled();
        });
        failed += check("traceparent round-trips", () -> TraceContext.parse(good).toHeader().equals(good));
        failed += check("traceparent unsampled flag", () -> !TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00").sampled());
        failed += check("traceparent rejects bad input", () ->
            TraceContext.parse(null) == null
            && TraceContext.parse("") == null
            && TraceContext.parse("00-00000000000000000000000000000000-00f067aa0ba902b7-01") == null   // zero trace id
            && TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01") == null   // zero span id
            && TraceContext.parse("ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01") == null   // version ff
            && TraceContext.parse("00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01") == null   // uppercase
            && TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01") == null);  // short id
        failed += check("child span keeps trace id and flag, new span id", () -> {
            TraceContext parent = TraceContext.parse(good);
            TraceContext child = parent.child(() -> "b7ad6b7169203331");
            return child.traceId().equals(parent.traceId()) && child.spanId().equals("b7ad6b7169203331")
                && child.sampled() == parent.sampled();
        });
        failed += check("sampling: rate 0 and 1", () ->
            !TraceContext.sampleByTraceId("4bf92f3577b34da6a3ce929d0e0e4736", 0.0)
            && TraceContext.sampleByTraceId("4bf92f3577b34da6a3ce929d0e0e4736", 1.0));
        failed += check("sampling: same trace id, same decision everywhere; ~10% overall", () -> {
            SplittableRandom r = new SplittableRandom(42);
            int hits = 0;
            for (int i = 0; i < 20_000; i++) {
                String id = String.format("%016x%016x", r.nextLong(), r.nextLong());
                boolean a = TraceContext.sampleByTraceId(id, 0.10);   // service A
                boolean b = TraceContext.sampleByTraceId(id, 0.10);   // service B, same rule
                if (a != b) return false;
                if (a) hits++;
            }
            return hits > 1_700 && hits < 2_300;
        });

        // ---------- Histogram ----------
        double[] bounds = {0.1, 0.25, 0.5, 1.0};
        failed += check("histogram empty quantile is NaN", () -> Double.isNaN(new Histogram(bounds).quantile(0.99)));
        failed += check("histogram le is inclusive", () -> {
            Histogram h = new Histogram(bounds);
            h.observe(0.25);
            return h.bucketCounts()[1] == 1 && h.count() == 1;
        });
        failed += check("histogram quantiles interpolate within bucket", () -> {
            Histogram h = latencyMix(bounds);
            return close(h.quantile(0.50), 0.1) && close(h.quantile(0.90), 0.25 + 0.25 * 10 / 15.0)
                && close(h.quantile(0.99), 0.9);
        });
        failed += check("histogram +Inf bucket reports last finite bound", () -> {
            Histogram h = new Histogram(bounds);
            for (int i = 0; i < 10; i++) h.observe(5.0);
            return close(h.quantile(0.99), 1.0);
        });
        failed += check("histogram merge adds buckets (not averaging p99s)", () -> {
            Histogram fast = new Histogram(bounds), slow = new Histogram(bounds);
            for (int i = 0; i < 900; i++) fast.observe(0.05);
            for (int i = 0; i < 100; i++) slow.observe(0.8);
            Histogram all = new Histogram(bounds);
            all.merge(fast); all.merge(slow);
            // 1000 requests, slowest 10% are 0.8 s: fleet p95 lands in (0.5, 1.0]
            return all.count() == 1000 && all.quantile(0.95) > 0.5 && all.quantile(0.95) <= 1.0
                && close(all.sum(), 900 * 0.05 + 100 * 0.8);
        });

        // ---------- Cardinality guard ----------
        failed += check("registry: label order does not create a new series", () -> {
            CounterRegistry reg = new CounterRegistry(10);
            reg.inc("http_requests_total", Map.of("method", "GET", "code", "200"));
            reg.inc("http_requests_total", new TreeMap<>(Map.of("code", "200", "method", "GET")));
            return reg.seriesCount() == 1 && reg.get("http_requests_total", Map.of("code", "200", "method", "GET")) == 2;
        });
        failed += check("registry: caps series and counts overflow", () -> {
            CounterRegistry reg = new CounterRegistry(3);
            for (int u = 0; u < 1000; u++) reg.inc("logins_total", Map.of("user_id", "u" + u));
            long overflow = reg.get("logins_total", Map.of("overflow", "true"));
            return reg.seriesCount() <= 3 && overflow == 998 && reg.dropped() == 998
                && reg.get("logins_total", Map.of("user_id", "u0")) == 1;
        });
        failed += check("registry: empty labels are a valid series", () -> {
            CounterRegistry reg = new CounterRegistry(2);
            reg.inc("up", Map.of()); reg.inc("up", Map.of());
            return reg.get("up", Map.of()) == 2 && reg.seriesCount() == 1;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static Histogram latencyMix(double[] bounds) {
        Histogram h = new Histogram(bounds);
        for (int i = 0; i < 50; i++) h.observe(0.05);
        for (int i = 0; i < 30; i++) h.observe(0.2);
        for (int i = 0; i < 15; i++) h.observe(0.4);
        for (int i = 0; i < 5; i++) h.observe(0.8);
        return h;
    }

    static boolean close(double a, double b) { return Math.abs(a - b) < 1e-9; }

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
    // traceparent: version(2 hex)-trace-id(32 hex)-parent-id(16 hex)-flags(2 hex), lowercase.
    record TraceContext(String traceId, String spanId, boolean sampled) {

        static TraceContext parse(String h) {
            if (h == null) return null;
            String[] p = h.split("-", -1);
            if (p.length != 4) return null;
            if (!hex(p[0], 2) || p[0].equals("ff")) return null;
            if (!hex(p[1], 32) || p[1].chars().allMatch(ch -> ch == '0')) return null;
            if (!hex(p[2], 16) || p[2].chars().allMatch(ch -> ch == '0')) return null;
            if (!hex(p[3], 2)) return null;
            int flags = Integer.parseInt(p[3], 16);
            return new TraceContext(p[1], p[2], (flags & 0x01) != 0);
        }

        static boolean hex(String s, int len) {
            if (s.length() != len) return false;
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
            }
            return true;
        }

        String toHeader() {
            return "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00");
        }

        // The outgoing call carries the same trace id and flag, and this hop's new span id as parent.
        TraceContext child(Supplier<String> newSpanId) {
            return new TraceContext(traceId, newSpanId.get(), sampled);
        }

        // Deterministic head sampling: every service hashes the same trace id to the same decision.
        static boolean sampleByTraceId(String traceId, double rate) {
            if (rate <= 0) return false;
            if (rate >= 1) return true;
            long x = Long.parseUnsignedLong(traceId.substring(16), 16);   // low 64 bits
            double u = (x >>> 11) * 0x1.0p-53;                             // uniform in [0, 1)
            return u < rate;
        }
    }

    // ---------------------------------------------------------------
    // Prometheus-style histogram: fixed upper bounds (le, inclusive) plus an implicit +Inf bucket.
    static class Histogram {
        final double[] bounds;
        final long[] counts;     // per bucket, not cumulative; last slot is +Inf
        double sum;

        Histogram(double[] bounds) {
            this.bounds = bounds.clone();
            this.counts = new long[bounds.length + 1];
        }

        void observe(double v) {
            int i = 0;
            while (i < bounds.length && v > bounds[i]) i++;
            counts[i]++;
            sum += v;
        }

        long[] bucketCounts() { return counts.clone(); }
        long count() { long c = 0; for (long x : counts) c += x; return c; }
        double sum() { return sum; }

        void merge(Histogram o) {
            if (!Arrays.equals(bounds, o.bounds)) throw new IllegalArgumentException("bucket layout differs");
            for (int i = 0; i < counts.length; i++) counts[i] += o.counts[i];
            sum += o.sum;
        }

        // Like histogram_quantile(): find the bucket holding rank q*N and interpolate linearly inside it.
        double quantile(double q) {
            long total = count();
            if (total == 0) return Double.NaN;
            double rank = q * total;
            long cum = 0;
            for (int i = 0; i < counts.length; i++) {
                long prev = cum;
                cum += counts[i];
                if (cum >= rank && counts[i] > 0) {
                    if (i == bounds.length) return bounds[bounds.length - 1];   // +Inf bucket
                    double lower = i == 0 ? 0.0 : bounds[i - 1];
                    double upper = bounds[i];
                    return lower + (upper - lower) * (rank - prev) / counts[i];
                }
            }
            return bounds[bounds.length - 1];
        }
    }

    // ---------------------------------------------------------------
    // Counters keyed by name + sorted labels, with a cap on distinct series.
    static class CounterRegistry {
        final int maxSeries;
        final Map<String, Long> series = new HashMap<>();
        long dropped;
        int realSeries;

        CounterRegistry(int maxSeries) { this.maxSeries = maxSeries; }

        static String key(String name, Map<String, String> labels) {
            return name + new TreeMap<>(labels);
        }

        // One slot is reserved for the overflow series, so at most maxSeries - 1 real series are admitted.
        void inc(String name, Map<String, String> labels) {
            String k = key(name, labels);
            if (!series.containsKey(k) && realSeries >= maxSeries - 1) {
                dropped++;
                k = key(name, Map.of("overflow", "true"));
            } else if (!series.containsKey(k)) {
                realSeries++;
            }
            series.merge(k, 1L, Long::sum);
        }

        long get(String name, Map<String, String> labels) { return series.getOrDefault(key(name, labels), 0L); }
        int seriesCount() { return series.size(); }
        long dropped() { return dropped; }
    }
}
