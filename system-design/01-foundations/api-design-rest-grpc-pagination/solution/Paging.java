import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class Paging {

    public static void main(String[] args) {
        // Feed ordered newest first: createdAt DESC, id DESC (id breaks ties between equal timestamps).
        Feed feed = new Feed();
        for (int i = 1; i <= 7; i++) feed.add(new Item(i, 100 + i));      // ids 1..7, times 101..107
        feed.add(new Item(8, 107));                                           // same timestamp as id 7

        check("offset page 1", () -> ids(feed.offsetPage(0, 3)), "[8, 7, 6]");
        check("offset past the end is empty", () -> ids(feed.offsetPage(50, 3)), "[]");

        check("cursor first page", () -> ids(feed.cursorPage(null, 3).items()), "[8, 7, 6]");
        check("cursor walks every item exactly once", () -> {
            List<Long> all = new ArrayList<>();
            String c = null;
            do { Page p = feed.cursorPage(c, 3); p.items().forEach(it -> all.add(it.id())); c = p.nextCursor(); } while (c != null);
            return all.toString();
        }, "[8, 7, 6, 5, 4, 3, 2, 1]");
        check("last page has no next cursor", () -> {
            Page p1 = feed.cursorPage(null, 4), p2 = feed.cursorPage(p1.nextCursor(), 4);
            return ids(p2.items()) + " " + p2.nextCursor();
        }, "[4, 3, 2, 1] null");
        check("ties on createdAt are ordered by id", () -> {
            Page p = feed.cursorPage(null, 1);                        // id 8 @107
            return ids(feed.cursorPage(p.nextCursor(), 1).items());   // id 7 @107 must not be skipped
        }, "[7]");
        check("cursor is opaque (not a raw number)", () -> {
            String c = feed.cursorPage(null, 2).nextCursor();
            return c != null && !c.matches("\\d+") && !c.contains(":");
        }, true);
        check("garbage cursor rejected", () -> { try { feed.cursorPage("!!not-a-cursor!!", 2); return "accepted"; }
                                                  catch (IllegalArgumentException e) { return "rejected"; } }, "rejected");
        check("limit 0 rejected", () -> { try { feed.cursorPage(null, 0); return "accepted"; }
                                          catch (IllegalArgumentException e) { return "rejected"; } }, "rejected");
        check("limit above max is clamped to 100", () -> {
            Feed big = new Feed();
            for (int i = 1; i <= 250; i++) big.add(new Item(i, i));
            return big.cursorPage(null, 1_000).items().size();
        }, 100);
        check("empty feed", () -> { Page p = new Feed().cursorPage(null, 5); return ids(p.items()) + " " + p.nextCursor(); }, "[] null");

        // New posts arrive between page 1 and page 2.
        check("offset paging duplicates items when new rows arrive", () -> {
            Feed f = new Feed();
            for (int i = 1; i <= 6; i++) f.add(new Item(i, i));
            List<Long> seen = new ArrayList<>(f.offsetPage(0, 3).stream().map(Item::id).toList());
            f.add(new Item(7, 7)); f.add(new Item(9, 9));
            seen.addAll(f.offsetPage(3, 3).stream().map(Item::id).toList());
            return seen.toString();
        }, "[6, 5, 4, 5, 4, 3]");
        check("cursor paging is stable when new rows arrive", () -> {
            Feed f = new Feed();
            for (int i = 1; i <= 6; i++) f.add(new Item(i, i));
            Page p1 = f.cursorPage(null, 3);
            f.add(new Item(7, 7)); f.add(new Item(9, 9));
            List<Long> seen = new ArrayList<>(p1.items().stream().map(Item::id).toList());
            seen.addAll(f.cursorPage(p1.nextCursor(), 3).items().stream().map(Item::id).toList());
            return seen.toString();
        }, "[6, 5, 4, 3, 2, 1]");
        check("cursor survives deletion of the item it points at", () -> {
            Feed f = new Feed();
            for (int i = 1; i <= 6; i++) f.add(new Item(i, i));
            Page p1 = f.cursorPage(null, 3);                // ends at id 4
            f.remove(4);
            return ids(f.cursorPage(p1.nextCursor(), 3).items());
        }, "[3, 2, 1]");

        // ---- idempotency keys ----
        long[] now = {0};
        check("first call runs the operation", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            int[] runs = {0};
            String r = store.execute("key-1", "hashA", () -> "charged #" + (++runs[0]));
            return r + " runs=" + runs[0];
        }, "charged #1 runs=1");
        check("retry with same key and body replays the stored response", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            int[] runs = {0};
            store.execute("key-1", "hashA", () -> "charged #" + (++runs[0]));
            String r = store.execute("key-1", "hashA", () -> "charged #" + (++runs[0]));
            return r + " runs=" + runs[0];
        }, "charged #1 runs=1");
        check("same key with a different body is a conflict", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            store.execute("key-1", "hashA", () -> "ok");
            try { store.execute("key-1", "hashB", () -> "ok"); return "accepted"; }
            catch (IllegalStateException e) { return "conflict"; }
        }, "conflict");
        check("different keys run independently", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            int[] runs = {0};
            store.execute("a", "h", () -> "r" + (++runs[0]));
            store.execute("b", "h", () -> "r" + (++runs[0]));
            return runs[0];
        }, 2);
        check("key expires after the TTL and the op runs again", () -> {
            long[] t = {1_000};
            Idempotency store = new Idempotency(() -> t[0], 60_000L);
            int[] runs = {0};
            store.execute("k", "h", () -> "r" + (++runs[0]));
            t[0] += 59_999; store.execute("k", "h", () -> "r" + (++runs[0]));
            t[0] += 1;      String r = store.execute("k", "h", () -> "r" + (++runs[0]));
            return r;
        }, "r2");
        check("a failed operation is not cached", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            try { store.execute("k", "h", () -> { throw new RuntimeException("payment gateway down"); }); } catch (RuntimeException ignored) {}
            return store.execute("k", "h", () -> "ok on retry");
        }, "ok on retry");
        check("many keys", () -> {
            Idempotency store = new Idempotency(() -> now[0], 86_400_000L);
            int[] runs = {0};
            for (int round = 0; round < 3; round++)
                for (int k = 0; k < 1_000; k++) store.execute("k" + k, "h", () -> "r" + (++runs[0]));
            return runs[0];
        }, 1_000);
        if (failed > 0) { System.out.println(failed + " test(s) failed"); System.exit(1); }
        System.out.println("all tests passed");
    }

    static String ids(List<Item> items) { return items.stream().map(Item::id).toList().toString(); }

    static int failed = 0;

    static void check(String name, Supplier<Object> actual, Object expected) {
        Object got;
        try { got = actual.get(); }
        catch (RuntimeException e) { got = "threw " + e.getClass().getSimpleName(); }
        if (Objects.equals(got, expected)) System.out.println("PASS " + name);
        else { failed++; System.out.println("FAIL " + name + ": expected " + expected + ", got " + got); }
    }
}

record Item(long id, long createdAt) {}

record Page(List<Item> items, String nextCursor) {}

class Feed {
    static final int MAX_LIMIT = 100;
    /** Newest first: createdAt DESC, then id DESC. */
    static final Comparator<Item> ORDER = Comparator.comparingLong(Item::createdAt).reversed()
                                                    .thenComparing(Comparator.comparingLong(Item::id).reversed());
    final TreeSet<Item> items = new TreeSet<>(ORDER);
    final Map<Long, Item> byId = new HashMap<>();

    void add(Item it) { items.add(it); byId.put(it.id(), it); }
    void remove(long id) { Item it = byId.remove(id); if (it != null) items.remove(it); }

    /** Given: classic LIMIT/OFFSET. */
    List<Item> offsetPage(int offset, int limit) {
        return items.stream().skip(offset).limit(limit).toList();
    }

    /** Keyset (cursor) pagination.
     *  - cursor null means first page; otherwise decode it and return items strictly AFTER that position in ORDER.
     *  - limit must be >= 1 (else IllegalArgumentException); clamp it to MAX_LIMIT.
     *  - nextCursor encodes the last returned item, or is null when nothing comes after it.
     *  Use encode/decode below so cursors are opaque. */
    Page cursorPage(String cursor, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be >= 1");
        limit = Math.min(limit, MAX_LIMIT);
        NavigableSet<Item> rest = cursor == null ? items : items.tailSet(decode(cursor), false);
        List<Item> out = new ArrayList<>(limit);
        for (Item it : rest) {
            if (out.size() == limit) break;
            out.add(it);
        }
        if (out.isEmpty()) return new Page(out, null);
        Item last = out.get(out.size() - 1);
        boolean more = items.higher(last) != null;
        return new Page(out, more ? encode(last) : null);
    }

    /** Opaque cursor: base64url("v1|createdAt|id"). The version lets the server change the format later. */
    static String encode(Item last) {
        String raw = "v1|" + last.createdAt() + "|" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Inverse of encode. Anything malformed -> IllegalArgumentException. */
    static Item decode(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] p = raw.split("\\|");
            if (p.length != 3 || !p[0].equals("v1")) throw new IllegalArgumentException("bad cursor");
            return new Item(Long.parseLong(p[2]), Long.parseLong(p[1]));
        } catch (IllegalArgumentException e) { // NumberFormatException is a subclass
            throw new IllegalArgumentException("bad cursor", e);
        }
    }
}

/** Server-side idempotency keys, as payment APIs use them. */
class Idempotency {
    record Entry(String requestHash, String response, long storedAt) {}

    final LongSupplier clockMillis;
    final long ttlMillis;
    final Map<String, Entry> entries = new HashMap<>();

    Idempotency(LongSupplier clockMillis, long ttlMillis) { this.clockMillis = clockMillis; this.ttlMillis = ttlMillis; }

    /** - unseen (or expired: age >= ttl) key: run op, store its response with the request hash, return it.
     *  - seen key, same hash: return the stored response WITHOUT running op.
     *  - seen key, different hash: IllegalStateException (the client reused a key for a different request).
     *  - if op throws, store nothing and rethrow, so a retry can run it again. */
    String execute(String key, String requestHash, Supplier<String> op) {
        long now = clockMillis.getAsLong();
        Entry e = entries.get(key);
        if (e != null && now - e.storedAt() >= ttlMillis) { entries.remove(key); e = null; }
        if (e != null) {
            if (!e.requestHash().equals(requestHash)) throw new IllegalStateException("key reused with a different request");
            return e.response();
        }
        String response = op.get();
        entries.put(key, new Entry(requestHash, response, now));
        return response;
    }
}
