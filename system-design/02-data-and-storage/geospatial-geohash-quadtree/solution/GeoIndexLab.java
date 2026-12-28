import java.util.*;
import java.util.function.BooleanSupplier;

public class GeoIndexLab {
    static int failures = 0;

    static void test(String name, BooleanSupplier t) {
        boolean ok;
        try { ok = t.getAsBoolean(); }
        catch (RuntimeException e) { ok = false; name += " (threw " + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    static boolean near(double a, double b) { return Math.abs(a - b) < 1e-9; }

    static List<String> ids(List<GeoIndex.Place> ps) {
        List<String> out = new ArrayList<>();
        for (GeoIndex.Place p : ps) out.add(p.id());
        return out;
    }

    static List<String> brute(Collection<GeoIndex.Place> all, double lat, double lon, double r, int limit) {
        List<GeoIndex.Place> hits = new ArrayList<>();
        for (GeoIndex.Place p : all) if (GeoIndex.haversineKm(lat, lon, p.lat(), p.lon()) <= r) hits.add(p);
        hits.sort(Comparator.comparingDouble((GeoIndex.Place p) -> GeoIndex.haversineKm(lat, lon, p.lat(), p.lon()))
            .thenComparing(GeoIndex.Place::id));
        return ids(hits.subList(0, Math.min(limit, hits.size())));
    }

    public static void main(String[] args) {
        test("encode matches the reference geohash u4pruydqqvj", () ->
            Geohash.encode(57.64911, 10.40744, 11).equals("u4pruydqqvj"));
        test("encode (0, 0) starts with s; precision 1 cells", () ->
            Geohash.encode(0, 0, 5).equals("s0000") && Geohash.encode(-45, -100, 1).equals("3")
            && Geohash.encode(89.9, 179.9, 1).equals("z") && Geohash.encode(-89.9, -179.9, 1).equals("0"));
        test("prefix property: a shorter hash is a prefix of a longer one for the same point", () ->
            Geohash.encode(37.7749, -122.4194, 9).startsWith(Geohash.encode(37.7749, -122.4194, 5)));
        test("decodeBox contains the point and has the right size", () -> {
            double[] b = Geohash.decodeBox(Geohash.encode(57.64911, 10.40744, 5)); // minLat, minLon, maxLat, maxLon
            return b[0] <= 57.64911 && 57.64911 < b[2] && b[1] <= 10.40744 && 10.40744 < b[3]
                && near(b[2] - b[0], 180.0 / (1 << 12)) && near(b[3] - b[1], 360.0 / (1 << 13));
        });
        test("neighbors share an edge; east of the antimeridian wraps; north of the pole is null", () -> {
            String h = Geohash.encode(40.0, 116.0, 6);
            double[] c = Geohash.decodeBox(h), n = Geohash.decodeBox(Geohash.neighbor(h, 1, 0)),
                     e = Geohash.decodeBox(Geohash.neighbor(h, 0, 1));
            String edge = Geohash.encode(10.0, 179.999, 4);
            double[] w = Geohash.decodeBox(Geohash.neighbor(edge, 0, 1));
            return near(n[0], c[2]) && near(n[1], c[1]) && near(e[1], c[3]) && near(e[0], c[0])
                && near(w[1], -180.0) && Geohash.neighbor(Geohash.encode(89.99, 0, 3), 1, 0) == null;
        });
        test("precisionFor picks the finest cell that still covers the radius", () ->
            GeoIndex.precisionFor(0, 1.0) == 5 && GeoIndex.precisionFor(0, 0.5) == 6
            && GeoIndex.precisionFor(0, 0.0) == 12 && GeoIndex.precisionFor(89.95, 20) == 0);
        test("empty index returns nothing", () -> new GeoIndex().nearby(0, 0, 10, 5).isEmpty());
        test("boundary: points 22 m apart across the prime meridian share no prefix but are found", () -> {
            GeoIndex ix = new GeoIndex();
            ix.add(new GeoIndex.Place("west", 0.0001, -0.0001));
            ix.add(new GeoIndex.Place("east", 0.0001, 0.0001));
            boolean noPrefix = Geohash.encode(0.0001, -0.0001, 12).charAt(0) != Geohash.encode(0.0001, 0.0001, 12).charAt(0);
            return noPrefix && ids(ix.nearby(0.0001, 0.00011, 1.0, 10)).equals(List.of("east", "west"));
        });
        test("radius filter, distance order and limit", () -> {
            GeoIndex ix = new GeoIndex();
            ix.add(new GeoIndex.Place("cafe", 12.9716, 77.5946));
            ix.add(new GeoIndex.Place("park", 12.9760, 77.5946));  // ~0.49 km north
            ix.add(new GeoIndex.Place("mall", 12.9716, 77.6050));  // ~1.13 km east
            ix.add(new GeoIndex.Place("lake", 12.9900, 77.5946));  // ~2.05 km north
            return ids(ix.nearby(12.9716, 77.5946, 1.5, 10)).equals(List.of("cafe", "park", "mall"))
                && ids(ix.nearby(12.9716, 77.5946, 1.5, 2)).equals(List.of("cafe", "park"));
        });
        test("re-adding an id moves it (driver location update), no duplicates", () -> {
            GeoIndex ix = new GeoIndex();
            ix.add(new GeoIndex.Place("driver-7", 51.5007, -0.1246));
            ix.add(new GeoIndex.Place("driver-7", 48.8584, 2.2945));
            return ix.size() == 1 && ix.nearby(51.5007, -0.1246, 5, 10).isEmpty()
                && ids(ix.nearby(48.8584, 2.2945, 5, 10)).equals(List.of("driver-7"));
        });
        test("antimeridian: a query at 179.99 finds a point at -179.99", () -> {
            GeoIndex ix = new GeoIndex();
            ix.add(new GeoIndex.Place("fiji", -17.0, -179.99));
            return ids(ix.nearby(-17.0, 179.99, 5, 10)).equals(List.of("fiji"));
        });
        test("large: 30,000 seeded points, 300 queries match brute force", () -> {
            GeoIndex ix = new GeoIndex();
            Random rnd = new Random(2026);
            List<GeoIndex.Place> all = new ArrayList<>();
            for (int i = 0; i < 30_000; i++) {
                // dense cluster near (12.97, 77.59) plus points spread over the globe
                GeoIndex.Place p = i % 2 == 0
                    ? new GeoIndex.Place("p" + i, 12.9 + rnd.nextDouble() * 0.2, 77.5 + rnd.nextDouble() * 0.2)
                    : new GeoIndex.Place("p" + i, -70 + rnd.nextDouble() * 140, -180 + rnd.nextDouble() * 360);
                all.add(p);
                ix.add(p);
            }
            for (int q = 0; q < 300; q++) {
                boolean local = q % 2 == 0;
                double lat = local ? 12.9 + rnd.nextDouble() * 0.2 : -70 + rnd.nextDouble() * 140;
                double lon = local ? 77.5 + rnd.nextDouble() * 0.2 : -180 + rnd.nextDouble() * 360;
                double r = local ? 0.2 + rnd.nextDouble() * 3 : 50 + rnd.nextDouble() * 400;
                if (!ids(ix.nearby(lat, lon, r, 25)).equals(brute(all, lat, lon, r, 25))) return false;
            }
            return ix.nearby(0, 0, 8000, 100_000).size() == brute(all, 0, 0, 8000, 100_000).size();
        });

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

class Geohash {
    static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

    /** Interleave bits, longitude first: each bit halves the current range (1 = upper half). 5 bits per base32 char. */
    static String encode(double lat, double lon, int precision) {
        double latLo = -90, latHi = 90, lonLo = -180, lonHi = 180;
        StringBuilder sb = new StringBuilder();
        boolean even = true;
        int bit = 0, ch = 0;
        while (sb.length() < precision) {
            if (even) {
                double mid = (lonLo + lonHi) / 2;
                if (lon >= mid) { ch = ch * 2 + 1; lonLo = mid; } else { ch = ch * 2; lonHi = mid; }
            } else {
                double mid = (latLo + latHi) / 2;
                if (lat >= mid) { ch = ch * 2 + 1; latLo = mid; } else { ch = ch * 2; latHi = mid; }
            }
            even = !even;
            if (++bit == 5) { sb.append(BASE32.charAt(ch)); bit = 0; ch = 0; }
        }
        return sb.toString();
    }

    /** {minLat, minLon, maxLat, maxLon} of the cell. */
    static double[] decodeBox(String hash) {
        double latLo = -90, latHi = 90, lonLo = -180, lonHi = 180;
        boolean even = true;
        for (char c : hash.toCharArray()) {
            int v = BASE32.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("bad geohash char " + c);
            for (int i = 4; i >= 0; i--) {
                int bit = (v >> i) & 1;
                if (even) { double mid = (lonLo + lonHi) / 2; if (bit == 1) lonLo = mid; else lonHi = mid; }
                else { double mid = (latLo + latHi) / 2; if (bit == 1) latLo = mid; else latHi = mid; }
                even = !even;
            }
        }
        return new double[]{latLo, lonLo, latHi, lonHi};
    }

    /** Cell dLat rows north and dLon columns east (each -1, 0 or 1), same precision. Longitude wraps; past a pole -> null. */
    static String neighbor(String hash, int dLat, int dLon) {
        double[] b = decodeBox(hash);
        double h = b[2] - b[0], w = b[3] - b[1];
        double lat = (b[0] + b[2]) / 2 + dLat * h;
        double lon = (b[1] + b[3]) / 2 + dLon * w;
        if (lat > 90 || lat < -90) return null;
        if (lon >= 180) lon -= 360;
        if (lon < -180) lon += 360;
        return encode(lat, lon, hash.length());
    }
}

class GeoIndex {
    record Place(String id, double lat, double lon) {}

    static final int INDEX_PRECISION = 12;
    static final double EARTH_RADIUS_KM = 6371.0;

    private final TreeMap<String, List<Place>> byHash = new TreeMap<>(); // full geohash -> places (sorted, like a Redis ZSET)
    private final Map<String, Place> byId = new HashMap<>();

    static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    int size() { return byId.size(); }

    /** Insert, or move an existing id to its new position. */
    void add(Place p) {
        Place old = byId.put(p.id(), p);
        if (old != null) {
            String oh = Geohash.encode(old.lat(), old.lon(), INDEX_PRECISION);
            List<Place> l = byHash.get(oh);
            l.removeIf(x -> x.id().equals(p.id()));
            if (l.isEmpty()) byHash.remove(oh);
        }
        byHash.computeIfAbsent(Geohash.encode(p.lat(), p.lon(), INDEX_PRECISION), k -> new ArrayList<>()).add(p);
    }

    /**
     * Finest precision p (1..12) whose cells are at least as tall and as wide as the search circle around lat,
     * so the 3x3 block of cells around the query cell must contain the whole circle. Return 0 if even p = 1 cannot
     * (huge radius or circle reaching a pole). Use the angular radius d = radiusKm / EARTH_RADIUS_KM (radians):
     * latitude reach = d; longitude reach = asin(sin d / cos lat), valid only when d < 90 deg - |lat|.
     * Cell height = 180 / 2^floor(5p/2) degrees, width = 360 / 2^ceil(5p/2) degrees.
     */
    static int precisionFor(double lat, double radiusKm) {
        double d = radiusKm / EARTH_RADIUS_KM;
        double phi = Math.toRadians(Math.abs(lat));
        if (d >= Math.PI / 2 - phi) return 0;
        double latReach = Math.toDegrees(d);
        double lonReach = Math.toDegrees(Math.asin(Math.min(1, Math.sin(d) / Math.cos(phi))));
        for (int p = INDEX_PRECISION; p >= 1; p--) {
            int bits = 5 * p;
            double height = 180.0 / Math.pow(2, bits / 2);
            double width = 360.0 / Math.pow(2, (bits + 1) / 2);
            if (height >= latReach && width >= lonReach) return p;
        }
        return 0;
    }

    /** Places within radiusKm (great-circle), nearest first, ties by id, at most limit. */
    List<Place> nearby(double lat, double lon, double radiusKm, int limit) {
        int p = precisionFor(lat, radiusKm);
        List<Place> cand = new ArrayList<>();
        if (p == 0) {
            cand.addAll(byId.values());
        } else {
            String center = Geohash.encode(lat, lon, p);
            Set<String> cells = new LinkedHashSet<>();
            for (int dy = -1; dy <= 1; dy++)
                for (int dx = -1; dx <= 1; dx++) {
                    String n = Geohash.neighbor(center, dy, dx);
                    if (n != null) cells.add(n);
                }
            for (String cell : cells)
                for (List<Place> l : byHash.subMap(cell, true, cell + "{", false).values()) cand.addAll(l);
        }
        List<Place> hits = new ArrayList<>();
        for (Place pl : cand) if (haversineKm(lat, lon, pl.lat(), pl.lon()) <= radiusKm) hits.add(pl);
        hits.sort(Comparator.comparingDouble((Place x) -> haversineKm(lat, lon, x.lat(), x.lon())).thenComparing(Place::id));
        return new ArrayList<>(hits.subList(0, Math.min(limit, hits.size())));
    }
}
