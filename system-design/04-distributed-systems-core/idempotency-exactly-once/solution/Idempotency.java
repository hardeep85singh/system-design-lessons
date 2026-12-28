import java.util.*;
import java.util.function.*;

public class Idempotency {
    public static void main(String[] args) {
        int failed = 0;

        // ---------- API idempotency-key store (clock injected) ----------
        long[] now = {0};
        KeyStore ks = new KeyStore(() -> now[0], 1000);
        failed += check("key: first request is NEW", ks.begin("k1", "amt=10").kind == Kind.NEW);
        failed += check("key: concurrent retry while running -> IN_PROGRESS", ks.begin("k1", "amt=10").kind == Kind.IN_PROGRESS);
        ks.complete("k1", "201 charge ch_1");
        Outcome r = ks.begin("k1", "amt=10");
        failed += check("key: retry after completion replays stored response", r.kind == Kind.REPLAY && "201 charge ch_1".equals(r.response));
        failed += check("key: same key, different payload -> MISMATCH", ks.begin("k1", "amt=99").kind == Kind.MISMATCH);
        failed += check("key: different key is independent", ks.begin("k2", "amt=10").kind == Kind.NEW);
        ks.release("k2");   // retriable failure before any side effect: let the client try again
        failed += check("key: released key can run again", ks.begin("k2", "amt=10").kind == Kind.NEW);
        ks.complete("k2", "402 card_declined");
        failed += check("key: a completed error response is replayed too", "402 card_declined".equals(ks.begin("k2", "amt=10").response));
        now[0] = 999;
        failed += check("key: still replayed just before TTL", ks.begin("k1", "amt=10").kind == Kind.REPLAY);
        now[0] = 1000;
        failed += check("key: expired key is treated as new", ks.begin("k1", "amt=10").kind == Kind.NEW);
        failed += check("key: complete on unknown key throws", throwsISE(() -> ks.complete("nope", "x")));
        KeyStore big = new KeyStore(() -> 0L, 10);
        int replays = 0;
        for (int i = 0; i < 50_000; i++) big.begin("k" + (i % 10_000), "p");
        for (int i = 0; i < 10_000; i++) big.complete("k" + i, "ok" + i);
        for (int i = 0; i < 10_000; i++) if (("ok" + i).equals(big.begin("k" + i, "p").response)) replays++;
        failed += check("key: large - 10k keys each replay their own response", replays == 10_000);

        // ---------- Kafka-style idempotent producer dedup on the broker ----------
        Partition p = new Partition();
        failed += check("broker: first record seq 0 appended", p.append(7, 0, 0, "a") == Append.APPENDED);
        failed += check("broker: next seq appended", p.append(7, 0, 1, "b") == Append.APPENDED);
        failed += check("broker: retry of seq 1 (lost ack) is a duplicate", p.append(7, 0, 1, "b") == Append.DUPLICATE);
        failed += check("broker: older seq is a duplicate", p.append(7, 0, 0, "a") == Append.DUPLICATE);
        failed += check("broker: gap in sequence is OUT_OF_ORDER", p.append(7, 0, 3, "d") == Append.OUT_OF_ORDER);
        failed += check("broker: log holds each record once", p.log.equals(List.of("a", "b")));
        failed += check("broker: new producer must start at seq 0", p.append(8, 0, 5, "x") == Append.OUT_OF_ORDER);
        failed += check("broker: producers are independent", p.append(8, 0, 0, "x") == Append.APPENDED && p.append(7, 0, 2, "c") == Append.APPENDED);
        failed += check("broker: new epoch (restarted transactional producer) resets seq to 0", p.append(7, 1, 0, "e") == Append.APPENDED);
        failed += check("broker: zombie with old epoch is FENCED", p.append(7, 0, 3, "zombie") == Append.FENCED);
        failed += check("broker: new epoch must start at 0", p.append(8, 1, 1, "y") == Append.OUT_OF_ORDER);
        failed += check("broker: final log", p.log.equals(List.of("a", "b", "x", "c", "e")));
        Partition q = new Partition();
        boolean allOk = true;
        for (int i = 0; i < 100_000; i++) {
            if (q.append(1, 0, i, "r" + i) != Append.APPENDED) allOk = false;
            if (i % 3 == 0 && q.append(1, 0, i, "r" + i) != Append.DUPLICATE) allOk = false;   // retry storm
        }
        failed += check("broker: large - 100k records with retries, no duplicates", allOk && q.log.size() == 100_000);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    static boolean throwsISE(Runnable r) {
        try { r.run(); return false; } catch (IllegalStateException e) { return true; }
    }

    // ===== API idempotency keys =====
    enum Kind { NEW, IN_PROGRESS, REPLAY, MISMATCH }

    record Outcome(Kind kind, String response) {}

    static final class Entry {
        final String fingerprint;
        final long createdAt;
        String response;          // null while in progress
        Entry(String fp, long t) { fingerprint = fp; createdAt = t; }
    }

    // In production this is a table with a unique key (or Redis SET NX) shared by all API servers.
    static final class KeyStore {
        final LongSupplier clock;
        final long ttl;
        final Map<String, Entry> map = new HashMap<>();

        KeyStore(LongSupplier clock, long ttl) { this.clock = clock; this.ttl = ttl; }

        // Called before doing any work for a request carrying idempotency key `key`.
        // fingerprint is a hash of the request body/params. An entry is expired once now - createdAt >= ttl.
        Outcome begin(String key, String fingerprint) {
            long t = clock.getAsLong();
            Entry e = map.get(key);
            if (e != null && t - e.createdAt >= ttl) e = null;          // expired: forget it
            if (e == null) {
                map.put(key, new Entry(fingerprint, t));                  // atomic insert-if-absent in a real store
                return new Outcome(Kind.NEW, null);
            }
            if (!e.fingerprint.equals(fingerprint)) return new Outcome(Kind.MISMATCH, null);
            if (e.response == null) return new Outcome(Kind.IN_PROGRESS, null);
            return new Outcome(Kind.REPLAY, e.response);
        }

        // Store the final response (success or a non-retriable error) to replay later.
        void complete(String key, String response) {
            Entry e = map.get(key);
            if (e == null) throw new IllegalStateException("unknown key " + key);
            e.response = response;
        }

        // The request failed before any side effect (e.g. a downstream timeout before charging): allow a retry.
        void release(String key) {
            map.remove(key);
        }
    }

    // ===== Kafka-style idempotent producer, broker side =====
    enum Append { APPENDED, DUPLICATE, OUT_OF_ORDER, FENCED }

    static final class Partition {
        final List<String> log = new ArrayList<>();
        final Map<Long, int[]> producers = new HashMap<>();   // producerId -> {epoch, lastSeq}

        // Append one record from (producerId, epoch) with per-partition sequence number seq.
        // Rules: unknown producer or a newer epoch must start at seq 0; older epoch is fenced;
        // seq == last+1 appends; seq <= last is a duplicate (ack without appending); anything else is a gap.
        Append append(long producerId, int epoch, int seq, String record) {
            int[] st = producers.get(producerId);
            if (st == null || epoch > st[0]) {
                if (seq != 0) return Append.OUT_OF_ORDER;
                producers.put(producerId, new int[]{epoch, 0});
                log.add(record);
                return Append.APPENDED;
            }
            if (epoch < st[0]) return Append.FENCED;
            if (seq <= st[1]) return Append.DUPLICATE;
            if (seq != st[1] + 1) return Append.OUT_OF_ORDER;
            st[1] = seq;
            log.add(record);
            return Append.APPENDED;
        }
    }
}
