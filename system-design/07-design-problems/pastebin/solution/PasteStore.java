import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class PasteStore {

    public static void main(String[] args) {
        int failed = 0;

        failed += check("create then get returns content", () -> {
            Env e = new Env();
            String id = e.s.create("hello world", 0);
            return "hello world".equals(e.s.get(id)) && e.s.blobCount() == 1;
        });
        failed += check("unknown id returns null", () -> new Env().s.get("nope") == null);
        failed += check("empty and oversized content rejected", () -> {
            Env e = new Env();
            boolean empty = false, big = false;
            try { e.s.create("", 0); } catch (IllegalArgumentException x) { empty = true; }
            try { e.s.create("x".repeat(1025), 0); } catch (IllegalArgumentException x) { big = true; }
            return empty && big && e.s.pasteCount() == 0;
        });
        failed += check("exactly max size accepted", () -> {
            Env e = new Env();
            return e.s.get(e.s.create("x".repeat(1024), 0)).length() == 1024;
        });
        failed += check("duplicate content shares one blob", () -> {
            Env e = new Env();
            String a = e.s.create("same text", 0), b = e.s.create("same text", 0);
            return !a.equals(b) && e.s.blobCount() == 1 && e.s.storedBytes() == 9 && e.s.pasteCount() == 2;
        });
        failed += check("delete keeps a shared blob until the last reference goes", () -> {
            Env e = new Env();
            String a = e.s.create("shared", 0), b = e.s.create("shared", 0);
            e.s.delete(a);
            boolean stillThere = "shared".equals(e.s.get(b)) && e.s.blobCount() == 1;
            e.s.delete(b);
            return stillThere && e.s.blobCount() == 0 && e.s.storedBytes() == 0 && e.s.get(a) == null;
        });
        failed += check("delete twice is harmless", () -> {
            Env e = new Env();
            String a = e.s.create("once", 0), b = e.s.create("once", 0);
            e.s.delete(a); e.s.delete(a);
            return "once".equals(e.s.get(b)) && e.s.blobCount() == 1;
        });
        failed += check("lazy expiry: readable before, gone at expiresAt", () -> {
            Env e = new Env();
            String id = e.s.create("temp", 1000);      // expires at t = 1000
            e.now = 999;
            boolean before = "temp".equals(e.s.get(id));
            e.now = 1000;
            boolean after = e.s.get(id) == null;
            return before && after && e.s.pasteCount() == 0 && e.s.blobCount() == 0;
        });
        failed += check("sweep removes at most limit, oldest expiry first", () -> {
            Env e = new Env();
            List<String> ids = new ArrayList<>();
            for (int i = 1; i <= 10; i++) ids.add(e.s.create("p" + i, i * 100L));   // expire at 100..1000
            e.s.create("forever", 0);
            e.now = 2000;
            int first = e.s.sweep(3);
            boolean oldestGone = e.s.peek(ids.get(0)) == null && e.s.peek(ids.get(2)) == null && e.s.peek(ids.get(3)) != null;
            int rest = e.s.sweep(100);
            return first == 3 && oldestGone && rest == 7 && e.s.pasteCount() == 1 && e.s.sweep(100) == 0;
        });
        failed += check("sweep leaves unexpired pastes alone", () -> {
            Env e = new Env();
            e.s.create("a", 500); e.s.create("b", 1500);
            e.now = 1000;
            return e.s.sweep(10) == 1 && e.s.pasteCount() == 1;
        });
        failed += check("sweep skips pastes already deleted", () -> {
            Env e = new Env();
            String a = e.s.create("a", 100);
            e.s.delete(a);
            e.now = 500;
            return e.s.sweep(10) == 0 && e.s.pasteCount() == 0;
        });
        failed += check("10k pastes over 100 distinct contents -> 100 blobs", () -> {
            Env e = new Env();
            for (int i = 0; i < 10_000; i++) e.s.create("content-" + (i % 100), 0);
            return e.s.pasteCount() == 10_000 && e.s.blobCount() == 100;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    // Test fixture: a controllable clock and a deterministic id generator.
    static class Env {
        long now = 0;
        int seq = 0;
        final Store s = new Store(() -> now, () -> "id" + (seq++), 1024);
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

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    record Meta(String id, String blobKey, long expiresAt) {}   // expiresAt 0 = never
    static class Blob { final byte[] bytes; int refs; Blob(byte[] b) { bytes = b; } }

    // ---------------------------------------------------------------
    // Metadata (id -> blob key, expiry) is separate from content (blob key -> bytes),
    // like a metadata table in a KV store plus objects in S3.
    static class Store {
        final LongSupplier clock;
        final Supplier<String> ids;
        final int maxBytes;
        final Map<String, Meta> meta = new HashMap<>();
        final Map<String, Blob> blobs = new HashMap<>();
        // expiry index: (expiresAt, id) ordered, for the active sweeper
        final TreeSet<Meta> byExpiry = new TreeSet<>(
            Comparator.comparingLong(Meta::expiresAt).thenComparing(Meta::id));
        long storedBytes;

        Store(LongSupplier clock, Supplier<String> ids, int maxBytes) {
            this.clock = clock; this.ids = ids; this.maxBytes = maxBytes;
        }

        // ttlMillis = 0 means never expires.
        String create(String content, long ttlMillis) {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0 || bytes.length > maxBytes) throw new IllegalArgumentException("size");
            String key = sha256(content);
            Blob b = blobs.get(key);
            if (b == null) {
                b = new Blob(bytes);
                blobs.put(key, b);
                storedBytes += bytes.length;
            }
            b.refs++;
            String id = ids.get();
            Meta m = new Meta(id, key, ttlMillis == 0 ? 0 : clock.getAsLong() + ttlMillis);
            meta.put(id, m);
            if (m.expiresAt() != 0) byExpiry.add(m);
            return id;
        }

        // Lazy expiry: an expired paste is never served, and is removed on the read that finds it.
        String get(String id) {
            Meta m = meta.get(id);
            if (m == null) return null;
            if (expired(m)) { remove(m); return null; }
            return new String(blobs.get(m.blobKey()).bytes, StandardCharsets.UTF_8);
        }

        // Metadata lookup without side effects (for tests and admin tools).
        Meta peek(String id) { return meta.get(id); }

        boolean expired(Meta m) { return m.expiresAt() != 0 && clock.getAsLong() >= m.expiresAt(); }

        void delete(String id) {
            Meta m = meta.get(id);
            if (m != null) remove(m);
        }

        void remove(Meta m) {
            if (meta.remove(m.id()) == null) return;
            byExpiry.remove(m);
            Blob b = blobs.get(m.blobKey());
            if (--b.refs == 0) {
                blobs.remove(m.blobKey());
                storedBytes -= b.bytes.length;
            }
        }

        // Active expiry: remove up to `limit` expired pastes, earliest expiry first. Returns how many.
        int sweep(int limit) {
            int n = 0;
            while (n < limit && !byExpiry.isEmpty()) {
                Meta m = byExpiry.first();
                if (!expired(m)) break;
                remove(m);
                n++;
            }
            return n;
        }

        int pasteCount() { return meta.size(); }
        int blobCount() { return blobs.size(); }
        long storedBytes() { return storedBytes; }
    }
}
