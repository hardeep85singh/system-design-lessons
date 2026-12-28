import java.util.*;
import java.util.function.ToLongFunction;

public class Shortener {

    public static void main(String[] args) {
        int failed = 0;

        // ---------- base62 ----------
        failed += check("base62 zero", () -> Base62.encode(0).equals("0") && Base62.decode("0") == 0);
        failed += check("base62 boundaries", () ->
            Base62.encode(9).equals("9") && Base62.encode(10).equals("a") && Base62.encode(61).equals("Z")
            && Base62.encode(62).equals("10") && Base62.encode(3843).equals("ZZ") && Base62.encode(3844).equals("100"));
        failed += check("base62 round trip incl. Long.MAX_VALUE", () -> {
            long[] xs = {1, 125, 1_000_000_007L, 3_521_614_606_207L, Long.MAX_VALUE};
            for (long x : xs) if (Base62.decode(Base62.encode(x)) != x) return false;
            return true;
        });
        failed += check("base62 7 chars hold 62^7 - 1", () ->
            Base62.encode(3_521_614_606_207L).equals("ZZZZZZZ") && Base62.encode(3_521_614_606_208L).length() == 8);
        failed += check("base62 pad to fixed width", () -> Base62.pad(Base62.encode(125), 7).equals("0000021"));
        failed += check("base62 rejects bad input", () -> {
            for (String bad : new String[]{"", "ab-c", "a b"}) {
                try { Base62.decode(bad); return false; } catch (IllegalArgumentException e) { /* ok */ }
            }
            try { Base62.encode(-1); return false; } catch (IllegalArgumentException e) { return true; }
        });

        // ---------- hash + collision retry ----------
        failed += check("shorten is deterministic and resolvable", () -> {
            UrlStore s = new UrlStore(Shortener::hash64);
            String c = s.shorten("https://example.com/a");
            return c.length() == 7 && "https://example.com/a".equals(s.resolve(c));
        });
        failed += check("same long URL returns the same code (dedupe)", () -> {
            UrlStore s = new UrlStore(Shortener::hash64);
            return s.shorten("https://x.io/1").equals(s.shorten("https://x.io/1")) && s.size() == 1;
        });
        failed += check("collision on attempt 0 retries with a new salt", () -> {
            // every input whose salt is 0 hashes to 42, so the second URL collides and must retry
            ToLongFunction<String> h = in -> in.endsWith("#0") ? 42 : hash64(in);
            UrlStore s = new UrlStore(h);
            String a = s.shorten("https://a.com");
            String b = s.shorten("https://b.com");
            return a.equals(Base62.pad(Base62.encode(42), 7)) && !a.equals(b)
                && s.resolve(a).equals("https://a.com") && s.resolve(b).equals("https://b.com");
        });
        failed += check("gives up after max attempts", () -> {
            UrlStore s = new UrlStore(in -> 7);           // everything collides
            s.shorten("https://first.com");
            try { s.shorten("https://second.com"); return false; }
            catch (IllegalStateException e) { return true; }
        });
        failed += check("custom alias: accepted once, rejected when taken or invalid", () -> {
            UrlStore s = new UrlStore(Shortener::hash64);
            s.shortenCustom("https://promo.com", "sale2026");
            boolean taken = false, invalid = false;
            try { s.shortenCustom("https://other.com", "sale2026"); } catch (IllegalArgumentException e) { taken = true; }
            try { s.shortenCustom("https://other.com", "bad/alias"); } catch (IllegalArgumentException e) { invalid = true; }
            return taken && invalid && s.resolve("sale2026").equals("https://promo.com");
        });
        failed += check("unknown code resolves to null", () -> new UrlStore(Shortener::hash64).resolve("abcdefg") == null);
        failed += check("100k URLs: all codes unique and resolvable", () -> {
            UrlStore s = new UrlStore(Shortener::hash64);
            Set<String> codes = new HashSet<>();
            for (int i = 0; i < 100_000; i++) codes.add(s.shorten("https://site.com/p/" + i));
            if (codes.size() != 100_000) return false;
            for (int i = 0; i < 100_000; i += 997)
                if (!s.resolve(s.shorten("https://site.com/p/" + i)).equals("https://site.com/p/" + i)) return false;
            return true;
        });

        // ---------- range allocator ----------
        failed += check("range allocator: two servers never overlap", () -> {
            Counter zk = new Counter();
            RangeAllocator s1 = new RangeAllocator(zk, 1000), s2 = new RangeAllocator(zk, 1000);
            Set<Long> ids = new HashSet<>();
            for (int i = 0; i < 2500; i++) { if (!ids.add(s1.next())) return false; if (!ids.add(s2.next())) return false; }
            return ids.size() == 5000 && zk.value() == 6000;   // 3 blocks each
        });
        failed += check("range allocator: crash wastes the rest of the block, no reuse", () -> {
            Counter zk = new Counter();
            RangeAllocator s1 = new RangeAllocator(zk, 100);
            long first = s1.next();
            s1 = new RangeAllocator(zk, 100);              // "restart": in-memory block lost
            long afterRestart = s1.next();
            return first == 0 && afterRestart == 100;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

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

    static long hash64(String s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) { h ^= s.charAt(i); h *= 0x100000001b3L; }
        h ^= h >>> 33; h *= 0xff51afd7ed558ccdL; h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L; h ^= h >>> 33;
        return h;
    }

    // ---------------------------------------------------------------
    static class Base62 {
        static final String ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

        static String encode(long x) {
            if (x < 0) throw new IllegalArgumentException("negative");
            if (x == 0) return "0";
            StringBuilder sb = new StringBuilder();
            while (x > 0) {
                sb.append(ALPHABET.charAt((int) (x % 62)));
                x /= 62;
            }
            return sb.reverse().toString();
        }

        static long decode(String s) {
            if (s == null || s.isEmpty()) throw new IllegalArgumentException("empty");
            long x = 0;
            for (int i = 0; i < s.length(); i++) {
                int d = ALPHABET.indexOf(s.charAt(i));
                if (d < 0) throw new IllegalArgumentException("bad char " + s.charAt(i));
                x = x * 62 + d;
            }
            return x;
        }

        static String pad(String s, int width) {
            return "0".repeat(Math.max(0, width - s.length())) + s;
        }
    }

    // ---------------------------------------------------------------
    // Hash-based codes: base62 of (hash(url#salt) mod 62^7), retry with the next salt on collision.
    static class UrlStore {
        static final long SPACE = 3_521_614_606_208L;   // 62^7
        static final int MAX_ATTEMPTS = 5;
        final ToLongFunction<String> hash;
        final Map<String, String> codeToUrl = new HashMap<>();
        final Map<String, String> urlToCode = new HashMap<>();

        UrlStore(ToLongFunction<String> hash) { this.hash = hash; }

        String shorten(String url) {
            String existing = urlToCode.get(url);
            if (existing != null) return existing;
            for (int salt = 0; salt < MAX_ATTEMPTS; salt++) {
                long h = hash.applyAsLong(url + "#" + salt);
                String code = Base62.pad(Base62.encode(Math.floorMod(h, SPACE)), 7);
                // In a real store this is a conditional insert (put-if-absent), not check-then-put.
                if (codeToUrl.putIfAbsent(code, url) == null) {
                    urlToCode.put(url, code);
                    return code;
                }
            }
            throw new IllegalStateException("too many collisions");
        }

        String shortenCustom(String url, String alias) {
            if (alias == null || !alias.matches("[0-9a-zA-Z]{4,16}")) throw new IllegalArgumentException("invalid alias");
            if (codeToUrl.putIfAbsent(alias, url) != null) throw new IllegalArgumentException("alias taken");
            return alias;
        }

        String resolve(String code) { return codeToUrl.get(code); }
        int size() { return codeToUrl.size(); }
    }

    // ---------------------------------------------------------------
    // Stand-in for a strongly consistent counter (ZooKeeper / etcd / a DB row) that hands out blocks.
    static class Counter {
        private long next = 0;
        synchronized long getAndAdd(long n) { long v = next; next += n; return v; }
        long value() { return next; }
    }

    static class RangeAllocator {
        final Counter counter;
        final long blockSize;
        long cur = 0, end = 0;   // empty block: [cur, end)

        RangeAllocator(Counter counter, long blockSize) { this.counter = counter; this.blockSize = blockSize; }

        long next() {
            if (cur >= end) {
                cur = counter.getAndAdd(blockSize);
                end = cur + blockSize;
            }
            return cur++;
        }
    }
}
