import java.util.*;

public class GeoIndex {
    static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";
    static final double EARTH_R = 6_371_000.0;
    static final int STORE_PRECISION = 9;

    // TODO: alternate longitude bit, latitude bit (longitude first); every 5 bits
    // becomes one BASE32 character. Throw IllegalArgumentException outside 1..12.
    static String encode(double lat, double lon, int precision) {
        return "";
    }

    // TODO: decode a hash to {latLo, latHi, lonLo, lonHi}.
    static double[] bounds(String hash) {
        return new double[]{-90, 90, -180, 180};
    }

    // TODO: the 8 surrounding cells of the same length. Wrap longitude at +/-180,
    // drop cells beyond a pole, no duplicates, never the cell itself.
    static List<String> neighbors(String hash) {
        return new ArrayList<>();
    }

    static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_R * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    // TODO: longest precision (<= STORE_PRECISION) whose cell is at least radius*1.1
    // tall and wide near this latitude; 0 if none.
    static int precisionFor(double lat, double radius) {
        return STORE_PRECISION;
    }

    final TreeMap<String, double[]> byKey = new TreeMap<>();
    final Map<String, String> keyOf = new HashMap<>();

    // TODO: store under key encode(lat, lon, STORE_PRECISION) + "|" + id.
    // Re-adding an id moves it.
    void add(String id, double lat, double lon) {
    }

    // TODO: scan the query cell and its neighbours by prefix range, filter by
    // haversine distance, sort by (distance, id), return at most `limit` ids.
    List<String> search(double lat, double lon, double radiusMeters, int limit) {
        return new ArrayList<>();
    }

    public static void main(String[] args) {
        int failed = 0;
        failed += check("encode known value", encode(57.64911, 10.40744, 11).equals("u4pruydqqvj"));
        failed += check("encode origin", encode(0, 0, 5).equals("s0000"));
        failed += check("prefix property", encode(37.7749, -122.4194, 9).startsWith(encode(37.7749, -122.4194, 6)));
        boolean threw = false;
        try { encode(0, 0, 0); } catch (IllegalArgumentException e) { threw = true; }
        failed += check("rejects precision 0", threw);
        double[] b = bounds("u4pruydqqvj");
        failed += check("bounds contain point", b[0] <= 57.64911 && 57.64911 <= b[1] && b[2] <= 10.40744 && 10.40744 <= b[3]);
        List<String> nb = neighbors("u4pru");
        failed += check("8 distinct neighbours", nb.size() == 8 && new HashSet<>(nb).size() == 8 && !nb.contains("u4pru"));
        failed += check("neighbours same length", nb.stream().allMatch(s -> s.length() == 5));
        String east = encode(0.01, 179.999, 6), west = encode(0.01, -179.999, 6);
        failed += check("neighbours wrap antimeridian", neighbors(east).contains(west));
        failed += check("pole cell has fewer neighbours", neighbors(encode(89.99, 0, 4)).size() < 8);

        GeoIndex empty = new GeoIndex();
        failed += check("empty index", empty.search(37.0, -122.0, 1000, 10).isEmpty());

        GeoIndex g = new GeoIndex();
        // Two cafes 30 m apart but on opposite sides of a geohash boundary (lon 0).
        g.add("left", 51.5, -0.0002);
        g.add("right", 51.5, 0.0002);
        failed += check("boundary: both found", g.search(51.5, -0.0001, 100, 10).equals(List.of("left", "right")));
        failed += check("prefixes differ at boundary", !encode(51.5, -0.0002, 5).equals(encode(51.5, 0.0002, 5)));
        g.add("far", 51.6, 0.0);
        failed += check("radius excludes far", !g.search(51.5, 0, 2000, 10).contains("far"));
        g.add("dupA", 40.0, -74.0);
        g.add("dupB", 40.0, -74.0);
        failed += check("same spot ordered by id", g.search(40.0, -74.0, 50, 10).equals(List.of("dupA", "dupB")));
        failed += check("limit respected", g.search(40.0, -74.0, 50, 1).equals(List.of("dupA")));
        g.add("dupA", 51.5, 0.0);   // move it
        failed += check("re-add moves place", g.search(40.0, -74.0, 50, 10).equals(List.of("dupB")));
        g.add("e", 0.0, 179.9995);
        g.add("w", 0.0, -179.9995);
        failed += check("antimeridian search", g.search(0.0, 179.9999, 500, 10).equals(List.of("e", "w")));
        failed += check("huge radius falls back to scan", g.search(0, 0, 25_000_000, 100).size() == 7);

        // Large: random places around San Francisco, compared with brute force.
        GeoIndex big = new GeoIndex();
        Random r = new Random(42);
        int n = 20_000;
        double[][] pts = new double[n][];
        for (int i = 0; i < n; i++) {
            pts[i] = new double[]{37.70 + r.nextDouble() * 0.12, -122.52 + r.nextDouble() * 0.17};
            big.add("p" + i, pts[i][0], pts[i][1]);
        }
        boolean allOk = true;
        for (int q = 0; q < 50 && allOk; q++) {
            double la = 37.70 + r.nextDouble() * 0.12, lo = -122.52 + r.nextDouble() * 0.17;
            double rad = 100 + r.nextDouble() * 3000;
            List<Object[]> want = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                double d = haversine(la, lo, pts[i][0], pts[i][1]);
                if (d <= rad) want.add(new Object[]{d, "p" + i});
            }
            want.sort((a, c) -> { int x = Double.compare((double) a[0], (double) c[0]); return x != 0 ? x : ((String) a[1]).compareTo((String) c[1]); });
            List<String> w = new ArrayList<>();
            for (int i = 0; i < Math.min(20, want.size()); i++) w.add((String) want.get(i)[1]);
            allOk = big.search(la, lo, rad, 20).equals(w);
        }
        failed += check("large matches brute force", allOk);
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
