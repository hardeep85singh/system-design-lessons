import java.util.*;
import java.util.function.Supplier;

public class ScalingPlanner {

    public static void main(String[] args) {
        // Amdahl: a fixed serial fraction caps speedup at 1/s.
        check("amdahl n=1 is 1x", () -> f(Scaling.amdahl(0.05, 1)), "1.000");
        check("amdahl no serial part is linear", () -> f(Scaling.amdahl(0.0, 16)), "16.000");
        check("amdahl 5% serial, 16 cores", () -> f(Scaling.amdahl(0.05, 16)), "9.143");
        check("amdahl 5% serial, 1000 cores is still under 20x", () -> f(Scaling.amdahl(0.05, 1_000)), "19.627");

        // USL: X(N) = lambda*N / (1 + alpha(N-1) + beta*N(N-1)).
        check("usl n=1 equals single-node throughput", () -> f(Scaling.usl(1, 1_000, 0.03, 0.0005)), "1000.000");
        check("usl linear when alpha=beta=0", () -> f(Scaling.usl(10, 1_000, 0, 0)), "10000.000");
        check("usl n=8", () -> f(Scaling.usl(8, 1_000, 0.03, 0.0005)), "6462.036");
        check("usl n=0 is 0", () -> f(Scaling.usl(0, 1_000, 0.03, 0.0005)), "0.000");
        check("usl peak node count", () -> Scaling.peakNodes(0.03, 0.0005), 44);
        check("usl no coherency cost means no peak", () -> Scaling.peakNodes(0.03, 0.0), -1);
        check("usl peak with tiny beta", () -> Scaling.peakNodes(0.0, 0.0001), 100);
        check("usl is retrograde past the peak",
              () -> Scaling.usl(88, 1_000, 0.03, 0.0005) < Scaling.usl(44, 1_000, 0.03, 0.0005), true);

        // Smallest N reaching a target, or -1 when the curve never gets there.
        check("min nodes for 10k", () -> Scaling.minNodes(10_000, 1_000, 0.03, 0.0005, 1_000), 16);
        check("min nodes for exactly one node's worth", () -> Scaling.minNodes(1_000, 1_000, 0.03, 0.0005, 1_000), 1);
        check("min nodes for zero target", () -> Scaling.minNodes(0, 1_000, 0.03, 0.0005, 1_000), 0);
        check("target above the USL peak is impossible", () -> Scaling.minNodes(20_000, 1_000, 0.03, 0.0005, 1_000), -1);
        check("respects maxNodes", () -> Scaling.minNodes(10_000, 1_000, 0.03, 0.0005, 10), -1);

        // Up vs out, both highly available: vertical = primary + standby; horizontal = N + 1 spare.
        List<Scaling.Box> catalog = List.of(
            new Scaling.Box("m-large", 4_000, 1.0),
            new Scaling.Box("m-xlarge", 8_000, 2.2),
            new Scaling.Box("m-metal", 16_000, 5.0));
        check("small target: one big box + standby is cheaper",
              () -> Scaling.plan(3_000, catalog, 1_000, 0.03, 0.0005, 0.5), "vertical m-large 2.00");
        check("tie prefers vertical (simpler to run)",
              () -> Scaling.plan(4_000, List.of(new Scaling.Box("x", 4_000, 1.0)), 1_000, 0.0, 0.0, 0.4), "vertical x 2.00");
        check("mid target: out is cheaper",
              () -> Scaling.plan(10_000, catalog, 1_000, 0.03, 0.0005, 0.3), "horizontal 17 5.10");
        check("beyond the biggest box: only out works",
              () -> Scaling.plan(17_000, catalog, 2_000, 0.03, 0.0005, 0.3), "horizontal 13 3.90");
        check("neither can reach it",
              () -> Scaling.plan(50_000, catalog, 1_000, 0.03, 0.0005, 0.3), "impossible");
        check("empty catalog falls back to out",
              () -> Scaling.plan(3_000, List.of(), 1_000, 0.03, 0.0005, 0.3), "horizontal 5 1.50");
        if (failed > 0) { System.out.println(failed + " test(s) failed"); System.exit(1); }
        System.out.println("all tests passed");
    }

    static String f(double v) { return String.format(Locale.ROOT, "%.3f", v); }

    static int failed = 0;

    static void check(String name, Supplier<Object> actual, Object expected) {
        Object got;
        try { got = actual.get(); }
        catch (RuntimeException e) { got = "threw " + e.getClass().getSimpleName(); }
        if (Objects.equals(got, expected)) System.out.println("PASS " + name);
        else { failed++; System.out.println("FAIL " + name + ": expected " + expected + ", got " + got); }
    }
}

class Scaling {
    record Box(String name, double capacity, double cost) {}

    /** Amdahl's law: speedup on n workers when a fraction `serial` cannot be parallelised. */
    static double amdahl(double serial, int n) {
        return 1.0 / (serial + (1 - serial) / n);
    }

    /** Universal Scalability Law throughput for n nodes. n = 0 gives 0. */
    static double usl(int n, double lambda, double alpha, double beta) {
        if (n <= 0) return 0;
        return lambda * n / (1 + alpha * (n - 1) + beta * (double) n * (n - 1));
    }

    /** Integer node count with the highest USL throughput: compare floor and ceil of sqrt((1-alpha)/beta).
     *  Return -1 when beta == 0 (the curve never turns down). */
    static int peakNodes(double alpha, double beta) {
        if (beta <= 0) return -1;
        double nStar = Math.sqrt((1 - alpha) / beta);
        int lo = Math.max(1, (int) Math.floor(nStar)), hi = Math.max(1, (int) Math.ceil(nStar));
        return usl(lo, 1, alpha, beta) >= usl(hi, 1, alpha, beta) ? lo : hi;
    }

    /** Smallest n in [0, maxNodes] with usl(n) >= target, or -1 if none. */
    static int minNodes(double target, double lambda, double alpha, double beta, int maxNodes) {
        if (target <= 0) return 0;
        for (int n = 1; n <= maxNodes; n++) {
            if (usl(n, lambda, alpha, beta) >= target - 1e-9) return n;
        }
        return -1;
    }

    /** Cheapest highly-available plan for `target` throughput.
     *  vertical: cheapest catalog box with capacity >= target, bought twice (primary + standby).
     *  horizontal: minNodes(...) nodes (searching up to 10,000) plus one spare, each costing nodeCost.
     *  Return "vertical NAME COST", "horizontal N COST" (COST with 2 decimals, Locale.ROOT),
     *  or "impossible". On equal cost prefer vertical. */
    static String plan(double target, List<Box> catalog, double nodeLambda, double alpha, double beta, double nodeCost) {
        Box best = null;
        for (Box b : catalog) {
            if (b.capacity() >= target && (best == null || b.cost() < best.cost())) best = b;
        }
        double vCost = best == null ? Double.POSITIVE_INFINITY : 2 * best.cost();
        int n = minNodes(target, nodeLambda, alpha, beta, 10_000);
        double hCost = n < 0 ? Double.POSITIVE_INFINITY : (n + 1) * nodeCost;
        if (best == null && n < 0) return "impossible";
        if (vCost <= hCost + 1e-9) return String.format(Locale.ROOT, "vertical %s %.2f", best.name(), vCost);
        return String.format(Locale.ROOT, "horizontal %d %.2f", n + 1, hCost);
    }
}
