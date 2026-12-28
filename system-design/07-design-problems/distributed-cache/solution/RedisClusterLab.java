import java.nio.charset.StandardCharsets;
import java.util.*;

public class RedisClusterLab {
    static int failures = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        // ---------- Part 1: key -> slot ----------
        check("CRC16 check value: '123456789' -> 0x31C3 % 16384 = 12739", Slots.keySlot("123456789") == 12739);
        check("Redis docs example: 'foo' -> 12182", Slots.keySlot("foo") == 12182);
        check("empty key maps to slot 0", Slots.keySlot("") == 0);
        check("slot always in [0, 16384)", Slots.keySlot("some-long-key-" + "x".repeat(500)) < 16384);
        check("hash tag: {user1000}.following and {user1000}.followers share a slot",
              Slots.keySlot("{user1000}.following") == Slots.keySlot("{user1000}.followers"));
        check("hash tag hashes only the tag", Slots.keySlot("{user1000}.following") == Slots.keySlot("user1000"));
        check("first {...} wins: foo{bar}{zap} hashes 'bar'", Slots.keySlot("foo{bar}{zap}") == Slots.keySlot("bar"));
        check("empty tag {} is ignored: foo{}{bar} hashes the whole key",
              Slots.keySlot("foo{}{bar}") == Slots.crc16("foo{}{bar}".getBytes(StandardCharsets.UTF_8)) % 16384);
        check("nested brace: foo{{bar}}zap hashes '{bar'", Slots.keySlot("foo{{bar}}zap") == Slots.keySlot("{bar"));
        check("unclosed brace hashes the whole key",
              Slots.keySlot("foo{bar") == Slots.crc16("foo{bar".getBytes(StandardCharsets.UTF_8)) % 16384);
        {
            int[] counts = new int[3];
            for (int i = 0; i < 30_000; i++) counts[Slots.keySlot("key:" + i) * 3 / 16384]++;
            boolean even = Arrays.stream(counts).allMatch(c -> c > 9_000 && c < 11_000);
            check("30k keys spread evenly over three slot ranges " + Arrays.toString(counts), even);
        }

        // ---------- Part 2: client routing with MOVED / ASK ----------
        {
            Cluster c = Cluster.threeMasters();
            ClusterClient cl = new ClusterClient(c, c.snapshotTable());
            check("set with fresh table: no redirects", cl.set("a", "1").equals("OK") && cl.redirects() == 0);
            check("get returns value", "1".equals(cl.get("a")));
            check("get of missing key returns null", cl.get("nope") == null);
        }
        {
            // stale client: it thinks node 0 owns every slot
            Cluster c = Cluster.threeMasters();
            int[] stale = new int[Slots.SLOTS];
            ClusterClient cl = new ClusterClient(c, stale);
            String k = null;
            for (int i = 0; k == null && i < 100_000; i++) if (c.ownerOf(Slots.keySlot("user:" + i)) == 2) k = "user:" + i;
            if (k == null) { check("found a key owned by node 2 (keySlot looks broken)", false); k = "user:0"; }
            int slot = Slots.keySlot(k);
            cl.set(k, "v");
            check("stale table: first request follows exactly one MOVED", cl.moved() == 1 && cl.ask() == 0);
            check("value landed on the real owner", "v".equals(c.node(2).data.getOrDefault(slot, Map.of()).get(k)));
            cl.get(k);
            check("MOVED updates the slot table, so the next request goes direct",
                  cl.table()[slot] == 2 && cl.moved() == 1);
        }
        {
            // live migration of one slot from node 0 to node 2
            Cluster c = Cluster.threeMasters();
            ClusterClient cl = new ClusterClient(c, c.snapshotTable());
            int slot = -1; String kOld = null, kNew = null;
            for (int i = 0; (slot < 0 || kNew == null) && i < 100_000; i++) {     // find two keys in one slot owned by node 0
                String k = "{m" + i + "}";
                int s = Slots.keySlot(k);
                if (c.ownerOf(s) == 0) { slot = s; kOld = k + ":old"; kNew = k + ":new"; }
            }
            if (slot < 0) { check("found a slot owned by node 0 (keySlot looks broken)", false); slot = 0; kOld = "{m}:old"; kNew = "{m}:new"; }
            cl.set(kOld, "x");
            c.beginMigration(slot, 0, 2);
            check("during migration: key still on source is served by source",
                  "x".equals(cl.get(kOld)) && cl.ask() == 0);
            check("during migration: new key is written to target via ASK", cl.set(kNew, "y").equals("OK") && cl.ask() == 1);
            check("ASK does not update the slot table", cl.table()[slot] == 0);
            check("target refuses the slot without ASKING (direct call gets MOVED)",
                  c.node(2).handle(new Request("GET", kNew, null), false).type == Reply.Type.MOVED);
            check("new key readable during migration via ASK", "y".equals(cl.get(kNew)) && cl.ask() == 2);
            c.moveKey(slot, kOld, 0, 2);
            check("moved key: source answers ASK, client follows", "x".equals(cl.get(kOld)) && cl.ask() == 3);
            c.finishMigration(slot, 2);
            check("after migration: MOVED to new owner", "x".equals(cl.get(kOld)) && cl.table()[slot] == 2);
            long before = cl.redirects();
            cl.get(kNew);
            check("after MOVED, requests go straight to the new owner", cl.redirects() == before);
        }
        {
            // redirect loop protection
            Cluster c = Cluster.threeMasters();
            int slot = Slots.keySlot("loop");
            c.breakSlot(slot);   // every node says MOVED to another: a broken config
            ClusterClient cl = new ClusterClient(c, c.snapshotTable());
            boolean threw = false;
            try { cl.get("loop"); } catch (IllegalStateException e) { threw = true; }
            check("gives up after 5 redirects instead of looping forever", threw);
        }
        {
            // many keys after a full reshuffle: every key still reachable, table converges
            Cluster c = Cluster.threeMasters();
            ClusterClient cl = new ClusterClient(c, c.snapshotTable());
            for (int i = 0; i < 2_000; i++) cl.set("k" + i, "v" + i);
            c.rotateOwnership();          // moves every slot (and its keys) to the next node
            boolean all = true;
            for (int i = 0; i < 2_000; i++) all &= ("v" + i).equals(cl.get("k" + i));
            long afterFirstPass = cl.moved();
            for (int i = 0; i < 2_000; i++) all &= ("v" + i).equals(cl.get("k" + i));
            check("all keys readable after reshard", all);
            check("second pass has no new MOVED (table converged)", cl.moved() == afterFirstPass && afterFirstPass > 0);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures > 0) System.exit(1);
    }
}

// ===================== provided: request/reply and a simulated cluster =====================

record Request(String op, String key, String value) {}

final class Reply {
    enum Type { OK, VALUE, MOVED, ASK }
    final Type type; final String value; final int slot; final int node;
    private Reply(Type t, String v, int s, int n) { type = t; value = v; slot = s; node = n; }
    static Reply ok() { return new Reply(Type.OK, null, -1, -1); }
    static Reply value(String v) { return new Reply(Type.VALUE, v, -1, -1); }
    static Reply moved(int slot, int node) { return new Reply(Type.MOVED, null, slot, node); }
    static Reply ask(int slot, int node) { return new Reply(Type.ASK, null, slot, node); }
}

/** One master. Follows the Redis Cluster rules for owned, MIGRATING and IMPORTING slots. */
final class Node {
    final int id; final Cluster cluster;
    final Map<Integer, Map<String, String>> data = new HashMap<>();
    final Map<Integer, Integer> migratingTo = new HashMap<>();
    final Map<Integer, Integer> importingFrom = new HashMap<>();
    Node(int id, Cluster c) { this.id = id; this.cluster = c; }

    Reply handle(Request r, boolean asking) {
        int slot = Slots.keySlot(r.key());
        if (cluster.isBroken(slot)) return Reply.moved(slot, (id + 1) % 3);
        int owner = cluster.ownerOf(slot);
        boolean importing = importingFrom.containsKey(slot);
        if (owner != id && !(importing && asking)) return Reply.moved(slot, owner);
        Map<String, String> m = data.computeIfAbsent(slot, s -> new HashMap<>());
        if (owner == id && migratingTo.containsKey(slot) && !m.containsKey(r.key()))
            return Reply.ask(slot, migratingTo.get(slot));   // key already moved, or new key: goes to target
        if (r.op().equals("SET")) { m.put(r.key(), r.value()); return Reply.ok(); }
        return Reply.value(m.get(r.key()));
    }
}

final class Cluster {
    private final Node[] nodes;
    private final int[] owner = new int[Slots.SLOTS];
    private boolean broken = false; private int brokenSlot = -1;

    Cluster(int n) { nodes = new Node[n]; for (int i = 0; i < n; i++) nodes[i] = new Node(i, this); }

    static Cluster threeMasters() {
        Cluster c = new Cluster(3);
        for (int s = 0; s < Slots.SLOTS; s++) c.owner[s] = s * 3 / Slots.SLOTS;   // 0-5460, 5461-10922, 10923-16383
        return c;
    }

    Node node(int i) { return nodes[i]; }
    int ownerOf(int slot) {
        return owner[slot];
    }
    int[] snapshotTable() { return owner.clone(); }

    void beginMigration(int slot, int from, int to) {
        nodes[from].migratingTo.put(slot, to);
        nodes[to].importingFrom.put(slot, from);
    }
    void moveKey(int slot, String key, int from, int to) {
        String v = nodes[from].data.getOrDefault(slot, Map.of()).get(key);
        if (v != null) {
            nodes[to].data.computeIfAbsent(slot, s -> new HashMap<>()).put(key, v);
            nodes[from].data.get(slot).remove(key);
        }
    }
    void finishMigration(int slot, int to) {
        int from = nodes[to].importingFrom.remove(slot);
        nodes[from].migratingTo.remove(slot);
        owner[slot] = to;
    }
    /** Simulate a broken config: every node redirects this slot to the next node, forever. */
    void breakSlot(int slot) { broken = true; brokenSlot = slot; }
    boolean isBroken(int slot) { return broken && slot == brokenSlot; }
    void rotateOwnership() {
        for (int s = 0; s < Slots.SLOTS; s++) {
            int from = owner[s], to = (from + 1) % nodes.length;
            Map<String, String> m = nodes[from].data.remove(s);
            if (m != null) nodes[to].data.put(s, m);
            owner[s] = to;
        }
    }
}

// ===================== your code =====================

final class Slots {
    static final int SLOTS = 16384;

    /** CRC16-CCITT (XMODEM): poly 0x1021, init 0, no reflection, no final xor. */
    static int crc16(byte[] buf) {
        int crc = 0;
        for (byte b : buf) {
            crc ^= (b & 0xFF) << 8;
            for (int i = 0; i < 8; i++) {
                crc = (crc & 0x8000) != 0 ? (crc << 1) ^ 0x1021 : crc << 1;
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    /** Redis Cluster: if the key has '{', a later '}', and at least one char between, hash only that part. */
    static int keySlot(String key) {
        byte[] b = key.getBytes(StandardCharsets.UTF_8);
        int s = -1;
        for (int i = 0; i < b.length; i++) if (b[i] == '{') { s = i; break; }
        if (s >= 0) {
            int e = -1;
            for (int i = s + 1; i < b.length; i++) if (b[i] == '}') { e = i; break; }
            if (e > s + 1) b = Arrays.copyOfRange(b, s + 1, e);
        }
        return crc16(b) & (SLOTS - 1);
    }
}

/** Smart client: caches slot -> node, follows MOVED (and updates the cache) and ASK (one-shot, with ASKING). */
final class ClusterClient {
    private final Cluster cluster;
    private final int[] table;
    private long moved = 0, ask = 0;

    ClusterClient(Cluster cluster, int[] initialTable) {
        this.cluster = cluster;
        this.table = initialTable.clone();
    }

    String set(String key, String value) {
        Reply r = execute(new Request("SET", key, value));
        return r.type == Reply.Type.OK ? "OK" : "ERR";
    }

    String get(String key) { return execute(new Request("GET", key, null)).value; }

    private Reply execute(Request req) {
        int slot = Slots.keySlot(req.key());
        int target = table[slot];
        boolean asking = false;
        for (int hop = 0; hop <= 5; hop++) {
            Reply r = cluster.node(target).handle(req, asking);
            switch (r.type) {
                case MOVED -> { moved++; table[r.slot] = r.node; target = r.node; asking = false; }
                case ASK -> { ask++; target = r.node; asking = true; }
                default -> { return r; }
            }
        }
        throw new IllegalStateException("too many redirects for slot " + slot);
    }

    int[] table() { return table; }
    long moved() { return moved; }
    long ask() { return ask; }
    long redirects() { return moved + ask; }
}
