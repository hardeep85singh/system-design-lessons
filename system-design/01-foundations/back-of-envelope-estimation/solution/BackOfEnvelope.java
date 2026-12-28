import java.util.*;
import java.util.function.Supplier;

public class BackOfEnvelope {

    public static void main(String[] args) {
        // Twitter-like numbers used in the lesson: 300M DAU, 2 posts per user per day.
        check("avg QPS rounds up", () -> Estimator.avgQps(300_000_000L, 2), 6_945L);
        check("avg QPS of zero users", () -> Estimator.avgQps(0, 50), 0L);
        check("one action a day is still 1 QPS (ceil)", () -> Estimator.avgQps(1, 1), 1L);
        check("exactly one day of seconds", () -> Estimator.avgQps(86_400L, 1), 1L);
        check("peak = avg x factor, rounded up", () -> Estimator.peakQps(6_945L, 3.0), 20_835L);
        check("peak with fractional factor", () -> Estimator.peakQps(101L, 1.5), 152L);
        check("storage: 600M posts x 300 B x 5 years x 3 replicas",
              () -> Estimator.storageBytes(600_000_000L, 300, 5, 3), 985_500_000_000_000L);
        check("storage of nothing", () -> Estimator.storageBytes(0, 1_000, 10, 3), 0L);
        check("storage overflow is detected, not wrapped",
              () -> { try { Estimator.storageBytes(Long.MAX_VALUE / 2, 1_000, 1, 3); return "no exception"; }
                      catch (ArithmeticException e) { return "overflow"; } }, "overflow");
        check("bandwidth bytes/s", () -> Estimator.bandwidth(20_835L, 1_000), 20_835_000L);
        check("servers at 70% target utilisation, N+1", () -> Estimator.serversNeeded(20_835L, 1_000, 0.7), 31L);
        check("servers when load fits exactly", () -> Estimator.serversNeeded(700L, 1_000, 0.7), 2L);
        check("servers with zero load is still 2 (one can fail)", () -> Estimator.serversNeeded(0L, 1_000, 0.7), 2L);
        check("human 0", () -> Estimator.human(0), "0 B");
        check("human 999", () -> Estimator.human(999), "999 B");
        check("human 1000", () -> Estimator.human(1_000), "1.0 KB");
        check("human 1.5 GB", () -> Estimator.human(1_500_000_000L), "1.5 GB");
        check("human storage result", () -> Estimator.human(985_500_000_000_000L), "985.5 TB");
        check("human Long.MAX", () -> Estimator.human(Long.MAX_VALUE), "9.2 EB");
        // A full chain: 1B DAU, 10 reads a day each, peak x2, 200 B per read.
        check("full chain: servers for 1B DAU x 10 reads", () -> {
            long avg = Estimator.avgQps(1_000_000_000L, 10);
            long peak = Estimator.peakQps(avg, 2.0);
            return Estimator.serversNeeded(peak, 5_000, 0.6) + " servers, " + Estimator.human(Estimator.bandwidth(peak, 200)) + "/s";
        }, "79 servers, 46.3 MB/s");
        if (failed > 0) { System.out.println(failed + " test(s) failed"); System.exit(1); }
        System.out.println("all tests passed");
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

class Estimator {
    static final long SECONDS_PER_DAY = 86_400L;
    static final String[] UNITS = {"B", "KB", "MB", "GB", "TB", "PB", "EB"};

    /** Average requests per second, rounded UP: dau * actionsPerUser / 86,400. */
    static long avgQps(long dau, long actionsPerUser) {
        long perDay = Math.multiplyExact(dau, actionsPerUser);
        return (perDay + SECONDS_PER_DAY - 1) / SECONDS_PER_DAY;
    }

    /** Peak QPS = ceil(avg * factor). */
    static long peakQps(long avgQps, double peakFactor) {
        return (long) Math.ceil(avgQps * peakFactor);
    }

    /** Raw bytes stored after `years` (365-day years), times the replication factor.
     *  Must throw ArithmeticException on overflow instead of silently wrapping. */
    static long storageBytes(long itemsPerDay, long bytesPerItem, int years, int replication) {
        long perDay = Math.multiplyExact(itemsPerDay, bytesPerItem);
        long total = Math.multiplyExact(perDay, 365L * years);
        return Math.multiplyExact(total, (long) replication);
    }

    /** Bytes per second leaving (or entering) the service. */
    static long bandwidth(long qps, long bytesPerRequest) {
        return Math.multiplyExact(qps, bytesPerRequest);
    }

    /** Servers to run `peakQps` when each server can do `qpsPerServer` flat out but we only
     *  load it to `targetUtil` (e.g. 0.7). Round up, never below 1, then add one spare (N+1). */
    static long serversNeeded(long peakQps, long qpsPerServer, double targetUtil) {
        double usable = qpsPerServer * targetUtil;
        long n = (long) Math.ceil(peakQps / usable - 1e-9); // tolerate 700/700.0000001
        return Math.max(n, 1) + 1;
    }

    /** Decimal (power of 10) units, one decimal place: 999 -> "999 B", 1500 -> "1.5 KB". */
    static String human(long bytes) {
        if (bytes < 1_000) return bytes + " B";
        double v = bytes;
        int i = 0;
        while (v >= 1_000 && i < UNITS.length - 1) { v /= 1_000; i++; }
        return String.format(Locale.ROOT, "%.1f %s", v, UNITS[i]);
    }
}
