import java.util.*;

public class DispatchIndex {
    // City-scale planar coordinates in metres. Cells are square buckets of
    // CELL metres, the same idea as an H3/S2 cell id used as a shard key.
    static final double CELL = 500.0;
    static final long STALE_MS = 30_000;   // no ping for 30 s: treat as offline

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

    // Returns false if the update is older than what we already hold (out-of-order
    // delivery from a mobile network must not move a driver backwards).
    boolean updateLocation(String id, double x, double y, long tsMillis) {
        Driver d = drivers.computeIfAbsent(id, Driver::new);
        if (tsMillis <= d.ts) return false;
        long c = cellOf(x, y);
        if (d.ts != Long.MIN_VALUE && c != d.cell) {
            Set<String> s = cells.get(d.cell);
            s.remove(id);
            if (s.isEmpty()) cells.remove(d.cell);
        }
        if (d.ts == Long.MIN_VALUE || c != d.cell) cells.computeIfAbsent(c, k -> new HashSet<>()).add(id);
        d.x = x; d.y = y; d.ts = tsMillis; d.cell = c;
        return true;
    }

    void setAvailable(String id, boolean available) {
        Driver d = drivers.get(id);
        if (d != null) d.available = available;
    }

    // k nearest available, fresh drivers within maxDist, sorted by (distance, id).
    // Expands rings of cells; stops when the ring's inner edge is beyond maxDist,
    // or beyond the k-th best distance found so far.
    List<String> nearest(double x, double y, int k, double maxDist, long now) {
        List<String> out = new ArrayList<>();
        if (k <= 0) return out;
        long cx = (long) Math.floor(x / CELL), cy = (long) Math.floor(y / CELL);
        List<Object[]> found = new ArrayList<>();
        int maxRing = (int) Math.ceil(maxDist / CELL) + 1;
        for (int ring = 0; ring <= maxRing; ring++) {
            double innerEdge = (ring - 1) * CELL;   // any point in this ring is at least this far
            if (ring > 0 && innerEdge > maxDist) break;
            if (found.size() >= k) {
                found.sort(DispatchIndex::cmp);
                if (innerEdge > (double) found.get(k - 1)[0]) break;
            }
            for (long dx = -ring; dx <= ring; dx++) {
                for (long dy = -ring; dy <= ring; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != ring) continue;
                    long c = ((cx + dx) << 32) ^ ((cy + dy) & 0xffffffffL);
                    Set<String> s = cells.get(c);
                    if (s == null) continue;
                    for (String id : s) {
                        Driver d = drivers.get(id);
                        if (!d.available || now - d.ts > STALE_MS) continue;
                        double dist = Math.hypot(d.x - x, d.y - y);
                        if (dist <= maxDist) found.add(new Object[]{dist, id});
                    }
                }
            }
        }
        found.sort(DispatchIndex::cmp);
        for (int i = 0; i < found.size() && out.size() < k; i++) out.add((String) found.get(i)[1]);
        return out;
    }

    static int cmp(Object[] a, Object[] b) {
        int c = Double.compare((double) a[0], (double) b[0]);
        return c != 0 ? c : ((String) a[1]).compareTo((String) b[1]);
    }

    // Greedy single-rider dispatch: offer to the nearest driver and reserve it so
    // a concurrent request cannot get the same driver. null if nobody qualifies.
    String dispatch(double x, double y, double maxDist, long now) {
        List<String> c = nearest(x, y, 1, maxDist, now);
        if (c.isEmpty()) return null;
        drivers.get(c.get(0)).available = false;
        return c.get(0);
    }

    // Batch matching over a short window: collect candidate (rider, driver) edges,
    // take globally shortest edges first. Result[i] = driver for rider i or null.
    String[] batchMatch(double[][] riders, double maxDist, long now) {
        String[] res = new String[riders.length];
        List<Object[]> edges = new ArrayList<>();   // {dist, driverId, riderIdx}
        for (int i = 0; i < riders.length; i++) {
            for (String id : nearest(riders[i][0], riders[i][1], 5, maxDist, now)) {
                Driver d = drivers.get(id);
                edges.add(new Object[]{Math.hypot(d.x - riders[i][0], d.y - riders[i][1]), id, i});
            }
        }
        edges.sort((a, b) -> {
            int c = cmp(a, b);
            return c != 0 ? c : Integer.compare((int) a[2], (int) b[2]);
        });
        Set<String> used = new HashSet<>();
        for (Object[] e : edges) {
            int r = (int) e[2];
            String id = (String) e[1];
            if (res[r] != null || used.contains(id)) continue;
            res[r] = id;
            used.add(id);
            drivers.get(id).available = false;
        }
        return res;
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
