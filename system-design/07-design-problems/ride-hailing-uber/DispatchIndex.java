import java.util.*;

public class DispatchIndex {
    static final double CELL = 500.0;
    static final long STALE_MS = 30_000;

    static final class Driver {
        final String id; double x, y; long ts = Long.MIN_VALUE; long cell; boolean available = true;
        Driver(String id) { this.id = id; }
    }

    final Map<String, Driver> drivers = new HashMap<>();
    final Map<Long, Set<String>> cells = new HashMap<>();

    static long cellOf(double x, double y) {
        long cx = (long) Math.floor(x / CELL), cy = (long) Math.floor(y / CELL);
        return (cx << 32) ^ (cy & 0xffffffffL);
    }

    // TODO: ignore (return false) updates with ts <= the last one seen.
    // Move the driver between cell sets when its cell changes.
    boolean updateLocation(String id, double x, double y, long tsMillis) {
        return false;
    }

    void setAvailable(String id, boolean available) {
        Driver d = drivers.get(id);
        if (d != null) d.available = available;
    }

    // TODO: ring search outward from the query cell. Skip unavailable drivers and
    // drivers whose last ping is older than STALE_MS. Sort by (distance, id).
    List<String> nearest(double x, double y, int k, double maxDist, long now) {
        return new ArrayList<>();
    }

    static int cmp(Object[] a, Object[] b) {
        int c = Double.compare((double) a[0], (double) b[0]);
        return c != 0 ? c : ((String) a[1]).compareTo((String) b[1]);
    }

    // TODO: nearest qualifying driver, reserved (made unavailable); null if none.
    String dispatch(double x, double y, double maxDist, long now) {
        return null;
    }

    // TODO: candidate edges (up to 5 nearest per rider), globally shortest edge
    // first (ties: driver id, then rider index), each rider and driver used once.
    String[] batchMatch(double[][] riders, double maxDist, long now) {
        return new String[riders.length];
    }

    public static void main(String[] args) {
        int failed = 0;
        DispatchIndex e = new DispatchIndex();
        failed += check("empty index", e.nearest(0, 0, 3, 5000, 0).isEmpty() && e.dispatch(0, 0, 5000, 0) == null);

        DispatchIndex g = new DispatchIndex();
        g.updateLocation("a", 100, 100, 1000);
        g.updateLocation("b", 900, 100, 1000);     // next cell east
        g.updateLocation("c", 3000, 3000, 1000);
        failed += check("nearest order", g.nearest(0, 0, 3, 10_000, 2000).equals(List.of("a", "b", "c")));
        failed += check("maxDist filter", g.nearest(0, 0, 3, 1000, 2000).equals(List.of("a", "b")));
        failed += check("k limit", g.nearest(0, 0, 1, 10_000, 2000).equals(List.of("a")));

        failed += check("out-of-order update rejected", !g.updateLocation("a", 5000, 5000, 900));
        failed += check("duplicate ts rejected", !g.updateLocation("a", 5000, 5000, 1000));
        failed += check("stale update did not move", g.nearest(0, 0, 1, 10_000, 2000).equals(List.of("a")));
        g.updateLocation("a", 4000, 4000, 1500);    // moves across many cells
        failed += check("move updates cell index", g.nearest(0, 0, 1, 10_000, 2000).equals(List.of("b"))
                && g.cells.values().stream().mapToInt(Set::size).sum() == 3);

        failed += check("stale driver hidden", g.nearest(0, 0, 3, 10_000, 1000 + STALE_MS + 1).equals(List.of("a")));

        g.updateLocation("t1", 2000, 0, 1000);
        g.updateLocation("t2", 0, 2000, 1000);      // same distance as t1
        failed += check("tie broken by id", g.nearest(0, 0, 2, 2000, 2000).equals(List.of("b", "t1")));

        DispatchIndex dsp = new DispatchIndex();
        dsp.updateLocation("d1", 10, 0, 0);
        dsp.updateLocation("d2", 20, 0, 0);
        String first = dsp.dispatch(0, 0, 1000, 1), second = dsp.dispatch(0, 0, 1000, 1), third = dsp.dispatch(0, 0, 1000, 1);
        failed += check("no double dispatch", "d1".equals(first) && "d2".equals(second) && third == null);
        dsp.setAvailable("d1", true);
        failed += check("released driver reusable", "d1".equals(dsp.dispatch(0, 0, 1000, 1)));

        failed += check("negative coordinates", negTest());

        // Batch beats sequential greedy: riders A at 0 and B at 7, drivers at 6 and -10.
        DispatchIndex seq = new DispatchIndex();
        seq.updateLocation("p", 6, 0, 0); seq.updateLocation("q", -10, 0, 0);
        String sa = seq.dispatch(0, 0, 100, 1), sb = seq.dispatch(7, 0, 100, 1);
        DispatchIndex bat = new DispatchIndex();
        bat.updateLocation("p", 6, 0, 0); bat.updateLocation("q", -10, 0, 0);
        String[] m = bat.batchMatch(new double[][]{{0, 0}, {7, 0}}, 100, 1);
        failed += check("sequential greedy total 23", "p".equals(sa) && "q".equals(sb));
        failed += check("batch total 11", "q".equals(m[0]) && "p".equals(m[1]));
        failed += check("batch more riders than drivers", new DispatchIndex().batchMatch(new double[][]{{0, 0}}, 100, 1)[0] == null);

        // Large: 50k drivers in a 20 km square, compare with brute force.
        DispatchIndex big = new DispatchIndex();
        Random r = new Random(7);
        int n = 50_000;
        double[][] pos = new double[n][];
        for (int i = 0; i < n; i++) {
            pos[i] = new double[]{r.nextDouble() * 20_000, r.nextDouble() * 20_000};
            big.updateLocation("d" + i, pos[i][0], pos[i][1], 1);
        }
        boolean ok = true;
        for (int q = 0; q < 50 && ok; q++) {
            double x = r.nextDouble() * 20_000, y = r.nextDouble() * 20_000, md = 200 + r.nextDouble() * 2000;
            List<Object[]> want = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                double d = Math.hypot(pos[i][0] - x, pos[i][1] - y);
                if (d <= md) want.add(new Object[]{d, "d" + i});
            }
            want.sort(DispatchIndex::cmp);
            List<String> w = new ArrayList<>();
            for (int i = 0; i < Math.min(8, want.size()); i++) w.add((String) want.get(i)[1]);
            ok = big.nearest(x, y, 8, md, 2).equals(w);
        }
        failed += check("large matches brute force", ok);
        System.exit(failed == 0 ? 0 : 1);
    }

    static boolean negTest() {
        DispatchIndex n = new DispatchIndex();
        n.updateLocation("w", -10, -10, 5);
        n.updateLocation("x", 10, 10, 5);
        return n.nearest(-1, -1, 2, 100, 5).equals(List.of("w", "x"));
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
