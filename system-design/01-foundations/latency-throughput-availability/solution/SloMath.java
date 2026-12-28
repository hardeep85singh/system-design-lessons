import java.util.*;
import java.util.function.Supplier;

public class SloMath {

    public static void main(String[] args) {
        long[] oneToHundred = new long[100];
        for (int i = 0; i < 100; i++) oneToHundred[99 - i] = i + 1; // reversed: input is unsorted
        check("p50 of 1..100", () -> Slo.percentile(oneToHundred, 50), 50L);
        check("p99 of 1..100", () -> Slo.percentile(oneToHundred, 99), 99L);
        check("p100 is the max", () -> Slo.percentile(oneToHundred, 100), 100L);
        check("input array is not mutated", () -> { Slo.percentile(oneToHundred, 50); return oneToHundred[0]; }, 100L);
        check("single sample", () -> Slo.percentile(new long[]{42}, 99.9), 42L);
        check("duplicates p75", () -> Slo.percentile(new long[]{5, 100, 5, 5}, 75), 5L);
        check("duplicates p99 hits the outlier", () -> Slo.percentile(new long[]{5, 100, 5, 5}, 99), 100L);
        check("empty samples rejected", () -> { try { Slo.percentile(new long[0], 50); return "accepted"; }
                                                 catch (IllegalArgumentException e) { return "rejected"; } }, "rejected");
        check("p=0 rejected", () -> { try { Slo.percentile(new long[]{1}, 0); return "accepted"; }
                                      catch (IllegalArgumentException e) { return "rejected"; } }, "rejected");
        // 10,000 requests: 99% take 10 ms, 1% take 1,000 ms.
        long[] big = new long[10_000];
        for (int i = 0; i < big.length; i++) big[i] = (i % 100 == 7) ? 1_000 : 10;
        check("large: p99 sits exactly at the edge of the slow 1%", () -> Slo.percentile(big, 99), 10L);
        check("large: p99.9 sees the slow tail", () -> Slo.percentile(big, 99.9), 1_000L);
        check("large: mean hides the tail", () -> fmt(Arrays.stream(big).average().orElse(0)), "19.900000");

        check("series of three 99.9% parts", () -> fmt(Slo.series(0.999, 0.999, 0.999)), "0.997003");
        check("series of nothing is 1", () -> fmt(Slo.series()), "1.000000");
        check("parallel of two 99% replicas", () -> fmt(Slo.parallel(0.99, 0.99)), "0.999900");
        check("parallel of one is itself", () -> fmt(Slo.parallel(0.95)), "0.950000");
        check("parallel of nothing is 0", () -> fmt(Slo.parallel()), "0.000000");
        check("downtime/year at three nines (s)", () -> Slo.downtimePerYearSeconds(0.999), 31_536L);
        check("downtime/year at four nines (s)", () -> Slo.downtimePerYearSeconds(0.9999), 3_154L);
        check("downtime/year at 100%", () -> Slo.downtimePerYearSeconds(1.0), 0L);
        check("error budget half used", () -> fmt(Slo.errorBudgetRemaining(0.999, 1_000_000, 500)), "0.500000");
        check("error budget untouched", () -> fmt(Slo.errorBudgetRemaining(0.999, 1_000_000, 0)), "1.000000");
        check("error budget overspent goes negative", () -> fmt(Slo.errorBudgetRemaining(0.999, 1_000_000, 3_000)), "-2.000000");
        check("burn rate 14.4", () -> fmt(Slo.burnRate(0.999, 0.0144)), "14.400000");
        check("Little's law: 2,000 rps x 80 ms", () -> Slo.concurrency(2_000, 80), 160L);
        check("Little's law rounds up", () -> Slo.concurrency(3, 500), 2L);
        check("fan-out 100, 1% slow each", () -> fmt(Slo.fanoutSlowProbability(0.01, 100)), "0.633968");
        check("fan-out 1 equals single", () -> fmt(Slo.fanoutSlowProbability(0.01, 1)), "0.010000");
        if (failed > 0) { System.out.println(failed + " test(s) failed"); System.exit(1); }
        System.out.println("all tests passed");
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.6f", v); }

    static int failed = 0;

    static void check(String name, Supplier<Object> actual, Object expected) {
        Object got;
        try { got = actual.get(); }
        catch (RuntimeException e) { got = "threw " + e.getClass().getSimpleName(); }
        if (Objects.equals(got, expected)) System.out.println("PASS " + name);
        else { failed++; System.out.println("FAIL " + name + ": expected " + expected + ", got " + got); }
    }
}

class Slo {
    static final long SECONDS_PER_YEAR = 365L * 86_400L;

    /** Nearest-rank percentile: sort a copy, rank = ceil(p/100 * n), return the rank-th smallest.
     *  0 < p <= 100; empty input or p out of range -> IllegalArgumentException. Do not mutate input. */
    static long percentile(long[] samples, double p) {
        if (samples.length == 0 || !(p > 0 && p <= 100)) throw new IllegalArgumentException("bad input");
        long[] s = samples.clone();
        Arrays.sort(s);
        int rank = (int) Math.ceil(p / 100.0 * s.length - 1e-9); // guard 99.9% * 10000 = 9990.000000001
        return s[Math.max(rank, 1) - 1];
    }

    /** All parts must be up: product of availabilities (1.0 for no parts). */
    static double series(double... a) {
        double r = 1.0;
        for (double x : a) r *= x;
        return r;
    }

    /** Any one part is enough (independent failures): 1 - product of (1 - a_i). 0.0 for no parts. */
    static double parallel(double... a) {
        if (a.length == 0) return 0.0;
        double allDown = 1.0;
        for (double x : a) allDown *= (1 - x);
        return 1 - allDown;
    }

    /** Allowed downtime in a 365-day year, rounded to the nearest second. */
    static long downtimePerYearSeconds(double availability) {
        return Math.round((1 - availability) * SECONDS_PER_YEAR);
    }

    /** Fraction of the error budget left: 1 - failed / ((1 - slo) * total). Negative when overspent. */
    static double errorBudgetRemaining(double slo, long totalRequests, long failedRequests) {
        double allowed = (1 - slo) * totalRequests;
        return 1 - failedRequests / allowed;
    }

    /** How many times faster than "exactly on budget" errors are arriving: errorRate / (1 - slo). */
    static double burnRate(double slo, double observedErrorRate) {
        return observedErrorRate / (1 - slo);
    }

    /** Little's law L = lambda * W: requests in flight, rounded up. */
    static long concurrency(double requestsPerSecond, double latencyMillis) {
        return (long) Math.ceil(requestsPerSecond * latencyMillis / 1000.0 - 1e-9);
    }

    /** A request fans out to n backends, each independently slow with probability p.
     *  Probability that the whole request waits on at least one slow backend. */
    static double fanoutSlowProbability(double p, int n) {
        return 1 - Math.pow(1 - p, n);
    }
}
