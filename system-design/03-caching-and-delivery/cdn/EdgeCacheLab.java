import java.util.*;
import java.util.function.LongSupplier;

public class EdgeCacheLab {
    public static void main(String[] args) {
        int failed = 0;
        // ---- cache keys ----
        failed += t("key: host lowercased, query sorted, path case kept", () ->
            CacheKey.of("https://WWW.Shop.com/Img/A.png?b=2&a=1", Map.of(), List.of())
                .equals("www.shop.com/Img/A.png?a=1&b=2"));
        failed += t("key: tracking params dropped, no query left", () ->
            CacheKey.of("https://shop.com/p?utm_source=x&fbclid=y&utm_medium=z", Map.of(), List.of())
                .equals("shop.com/p"));
        failed += t("key: empty query and bare host", () ->
            CacheKey.of("http://shop.com", Map.of(), List.of()).equals("shop.com/")
            && CacheKey.of("http://shop.com/x?", Map.of(), List.of()).equals("shop.com/x"));
        failed += t("key: duplicate params keep their values, sorted by name then value", () ->
            CacheKey.of("https://a.com/s?tag=z&tag=b&id=7", Map.of(), List.of()).equals("a.com/s?id=7&tag=b&tag=z"));
        failed += t("key: a name that is a prefix of another sorts first", () ->
            CacheKey.of("https://a.com/s?ab=1&a=2", Map.of(), List.of()).equals("a.com/s?a=2&ab=1"));
        failed += t("key: Vary headers included, names case-insensitive, others ignored", () -> {
            Map<String, String> h1 = Map.of("Accept-Encoding", "br", "User-Agent", "curl/8");
            Map<String, String> h2 = Map.of("accept-encoding", "br", "User-Agent", "Firefox");
            Map<String, String> h3 = Map.of("accept-encoding", "gzip");
            List<String> vary = List.of("Accept-Encoding");
            String k1 = CacheKey.of("https://a.com/x", h1, vary), k2 = CacheKey.of("https://a.com/x", h2, vary);
            return k1.equals(k2) && !k1.equals(CacheKey.of("https://a.com/x", h3, vary))
                && k1.equals("a.com/x|accept-encoding=br");
        });
        failed += t("key: missing Vary header still produces a stable key", () ->
            CacheKey.of("https://a.com/x", Map.of(), List.of("Accept-Language")).equals("a.com/x|accept-language="));
        // ---- TTL from Cache-Control ----
        failed += t("ttl: max-age, s-maxage wins for shared caches", () ->
            Ttl.fresh("public, max-age=60") == 60 && Ttl.fresh("max-age=60, s-maxage=600") == 600);
        failed += t("ttl: private, no-store, missing, garbage => not cacheable", () ->
            Ttl.fresh("private, max-age=600") == 0 && Ttl.fresh("no-store") == 0 && Ttl.fresh(null) == 0
            && Ttl.fresh("") == 0 && Ttl.fresh("max-age=abc") == 0);
        failed += t("ttl: stale-while-revalidate window parsed", () ->
            Ttl.swr("max-age=10, stale-while-revalidate=30") == 30 && Ttl.swr("max-age=10") == 0);
        // ---- edge cache ----
        failed += t("edge: miss, then hit, then stale, then miss", () -> {
            Clock c = new Clock();
            EdgeCache e = new EdgeCache(c);
            boolean m1 = e.lookup("k") == State.MISS;
            e.store("k", "body", "max-age=10, stale-while-revalidate=5", List.of());
            boolean h = e.lookup("k") == State.HIT;
            c.now = 9_999; boolean h2 = e.lookup("k") == State.HIT;
            c.now = 10_000; boolean s = e.lookup("k") == State.STALE;
            c.now = 14_999; boolean s2 = e.lookup("k") == State.STALE;
            c.now = 15_000; boolean m2 = e.lookup("k") == State.MISS;
            return m1 && h && h2 && s && s2 && m2 && e.body("k").equals("body");
        });
        failed += t("edge: uncacheable responses are not stored", () -> {
            EdgeCache e = new EdgeCache(new Clock());
            e.store("k", "secret", "private, max-age=600", List.of("user-1"));
            return e.lookup("k") == State.MISS && e.size() == 0;
        });
        failed += t("edge: purge by URL key", () -> {
            EdgeCache e = new EdgeCache(new Clock());
            e.store("a", "1", "max-age=60", List.of());
            e.store("b", "2", "max-age=60", List.of());
            return e.purgeKey("a") && !e.purgeKey("a") && e.lookup("a") == State.MISS && e.lookup("b") == State.HIT;
        });
        failed += t("edge: purge by surrogate key (tag) removes every tagged object", () -> {
            EdgeCache e = new EdgeCache(new Clock());
            e.store("/p/1", "x", "max-age=60", List.of("product-1", "catalog"));
            e.store("/p/1/img", "x", "max-age=60", List.of("product-1"));
            e.store("/p/2", "x", "max-age=60", List.of("product-2", "catalog"));
            int n = e.purgeTag("product-1");
            boolean ok = n == 2 && e.lookup("/p/1") == State.MISS && e.lookup("/p/2") == State.HIT;
            int m = e.purgeTag("catalog");
            return ok && m == 1 && e.size() == 0 && e.purgeTag("nothing") == 0;
        });
        failed += t("edge: re-store replaces old tags", () -> {
            EdgeCache e = new EdgeCache(new Clock());
            e.store("/p", "v1", "max-age=60", List.of("old"));
            e.store("/p", "v2", "max-age=60", List.of("new"));
            return e.purgeTag("old") == 0 && e.lookup("/p") == State.HIT && e.body("/p").equals("v2")
                && e.purgeTag("new") == 1;
        });
        failed += t("edge: large tag purge", () -> {
            EdgeCache e = new EdgeCache(new Clock());
            for (int i = 0; i < 50_000; i++) e.store("/o/" + i, "b", "s-maxage=300", List.of(i % 2 == 0 ? "even" : "odd", "all"));
            int n = e.purgeTag("even");
            return n == 25_000 && e.size() == 25_000 && e.lookup("/o/1") == State.HIT && e.purgeTag("all") == 25_000;
        });
        System.exit(failed == 0 ? 0 : 1);
    }

    static class Clock implements LongSupplier { long now = 0; public long getAsLong() { return now; } }

    interface Case { boolean run(); }

    static int t(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

// Normalized cache key: lowercase host + path (case kept, "/" if empty)
// + "?" + query params sorted by name then value, with utm_* and fbclid removed (omit "?" if none left)
// + for each Vary header in the given order: "|" + lowercased name + "=" + request value (case-insensitive lookup, "" if absent).
class CacheKey {
    static String of(String url, Map<String, String> headers, List<String> vary) {
        throw new UnsupportedOperationException("TODO");
    }
}

// Freshness for a shared (CDN) cache, in seconds. 0 means do not store.
// private or no-store => 0. s-maxage beats max-age. Missing, empty or unparsable => 0.
class Ttl {
    static long fresh(String cc) { throw new UnsupportedOperationException("TODO"); }
    // stale-while-revalidate seconds, 0 if absent or unparsable.
    static long swr(String cc) { throw new UnsupportedOperationException("TODO"); }
}

enum State { HIT, STALE, MISS }

// One edge node. Times from the injected clock are in milliseconds; TTLs are in seconds.
// HIT while now < storedAt + fresh; STALE while now < storedAt + fresh + swr; MISS otherwise.
// store() ignores uncacheable responses and replaces any old entry (and its old tags).
// Surrogate keys (tags) allow purging every object that depends on, say, one product.
class EdgeCache {
    private final LongSupplier clock;

    EdgeCache(LongSupplier clock) { this.clock = clock; }

    State lookup(String key) { throw new UnsupportedOperationException("TODO"); }
    String body(String key) { throw new UnsupportedOperationException("TODO"); }
    void store(String key, String body, String cacheControl, List<String> tags) { throw new UnsupportedOperationException("TODO"); }
    // true if the key was present
    boolean purgeKey(String key) { throw new UnsupportedOperationException("TODO"); }
    // returns how many objects were removed
    int purgeTag(String tag) { throw new UnsupportedOperationException("TODO"); }
    int size() { throw new UnsupportedOperationException("TODO"); }
}
