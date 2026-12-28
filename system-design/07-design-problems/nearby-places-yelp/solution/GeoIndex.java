import java.util.*;

public class GeoIndex {
    // ---- Geohash: interleave lon/lat bisection bits, 5 bits per base32 char ----
    static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";
    static final double EARTH_R = 6_371_000.0;
    static final int STORE_PRECISION = 9;          // ~4.8 m x 4.8 m cells for stored keys

    static String encode(double lat, double lon, int precision) {
        if (precision < 1 || precision > 12) throw new IllegalArgumentException("precision");
        double latLo = -90, latHi = 90, lonLo = -180, lonHi = 180;
        StringBuilder sb = new StringBuilder();
        boolean evenBit = true; // even bits are longitude
        int bit = 0, ch = 0;
        while (sb.length() < precision) {
            if (evenBit) {
                double mid = (lonLo + lonHi) / 2;
                if (lon >= mid) { ch = (ch << 1) | 1; lonLo = mid; } else { ch <<= 1; lonHi = mid; }
            } else {
                double mid = (latLo + latHi) / 2;
                if (lat >= mid) { ch = (ch << 1) | 1; latLo = mid; } else { ch <<= 1; latHi = mid; }
            }
            evenBit = !evenBit;
            if (++bit == 5) { sb.append(BASE32.charAt(ch)); bit = 0; ch = 0; }
        }
        return sb.toString();
    }

    // returns {latLo, latHi, lonLo, lonHi}
    static double[] bounds(String hash) {
        double latLo = -90, latHi = 90, lonLo = -180, lonHi = 180;
        boolean evenBit = true;
        for (char c : hash.toCharArray()) {
            int v = BASE32.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("bad char " + c);
            for (int b = 4; b >= 0; b--) {
                int bitv = (v >> b) & 1;
                if (evenBit) { double mid = (lonLo + lonHi) / 2; if (bitv == 1) lonLo = mid; else lonHi = mid; }
                else { double mid = (latLo + latHi) / 2; if (bitv == 1) latLo = mid; else latHi = mid; }
                evenBit = !evenBit;
            }
        }
        return new double[]{latLo, latHi, lonLo, lonHi};
    }

    // The 8 surrounding cells (fewer near a pole), wrapping longitude at +/-180.
    static List<String> neighbors(String hash) {
        double[] b = bounds(hash);
        double h = b[1] - b[0], w = b[3] - b[2];
        double cLat = (b[0] + b[1]) / 2, cLon = (b[2] + b[3]) / 2;
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                double lat = cLat + dy * h;
                if (lat > 90 || lat < -90) continue;          // no cell beyond a pole
                double lon = cLon + dx * w;
                if (lon >= 180) lon -= 360;
                if (lon < -180) lon += 360;
                String n = encode(lat, lon, hash.length());
                if (!n.equals(hash)) out.add(n);
            }
        }
        return new ArrayList<>(out);
    }

    static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_R * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    // Longest prefix whose cell is still at least `radius` tall and wide, so the
    // 3x3 block around the query cell must contain every point within radius.
    static int precisionFor(double lat, double radius) {
        for (int p = STORE_PRECISION; p >= 1; p--) {
            int bits = 5 * p, lonBits = (bits + 1) / 2, latBits = bits / 2;
            double latDeg = 180.0 / (1L << latBits), lonDeg = 360.0 / (1L << lonBits);
            double heightM = latDeg * 111_320.0;
            double edge = Math.min(89.9, Math.abs(lat) + latDeg + Math.toDegrees(radius / EARTH_R));
            double widthM = lonDeg * 111_320.0 * Math.cos(Math.toRadians(edge));
            if (Math.min(heightM, widthM) >= radius * 1.1) return p;
        }
        return 0; // radius too big: caller scans everything
    }

    // Sorted key -> ids: "geohash|id". A prefix scan is a range scan, as in Redis
    // sorted sets, Bigtable row ranges or a B-tree index on a geohash column.
    final TreeMap<String, double[]> byKey = new TreeMap<>();
    final Map<String, String> keyOf = new HashMap<>();

    void add(String id, double lat, double lon) {
        String old = keyOf.remove(id);
        if (old != null) byKey.remove(old);                 // re-adding moves the place
        String key = encode(lat, lon, STORE_PRECISION) + "|" + id;
        byKey.put(key, new double[]{lat, lon});
        keyOf.put(id, key);
    }

    List<String> search(double lat, double lon, double radiusMeters, int limit) {
        List<String> res = new ArrayList<>();
        if (limit <= 0 || byKey.isEmpty()) return res;
        int p = precisionFor(lat, radiusMeters);
        List<String> prefixes = new ArrayList<>();
        if (p == 0) prefixes.add("");
        else { String c = encode(lat, lon, p); prefixes.add(c); prefixes.addAll(neighbors(c)); }
        List<Object[]> hits = new ArrayList<>();
        for (String pre : prefixes) {
            for (Map.Entry<String, double[]> e : byKey.subMap(pre, true, pre + "{", false).entrySet()) {
                double d = haversine(lat, lon, e.getValue()[0], e.getValue()[1]);
                if (d <= radiusMeters) hits.add(new Object[]{d, e.getKey().substring(e.getKey().indexOf('|') + 1)});
            }
        }
        hits.sort((a, b) -> {
            int c = Double.compare((double) a[0], (double) b[0]);
            return c != 0 ? c : ((String) a[1]).compareTo((String) b[1]);
        });
        for (int i = 0; i < hits.size() && res.size() < limit; i++) res.add((String) hits.get(i)[1]);
        return res;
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
