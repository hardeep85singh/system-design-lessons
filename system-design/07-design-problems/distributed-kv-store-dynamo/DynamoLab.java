import java.util.*;

public class DynamoLab {
    static int failures = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    static VClock vc(Object... kv) {
        VClock c = new VClock();
        for (int i = 0; i < kv.length; i += 2) c.counters.put((String) kv[i], (Long) (long) (int) kv[i + 1]);
        return c;
    }

    static Set<String> values(List<Versioned> vs) {
        Set<String> s = new TreeSet<>();
        if (vs != null) for (Versioned v : vs) s.add(v.value());
        return s;
    }

    /** Five nodes A..E, two vnodes each, at fixed tokens on a ring of size 1000. */
    static Dynamo fiveNodes(int n, int r, int w) {
        Dynamo d = new Dynamo(n, r, w);
        String[] names = {"A", "B", "C", "D", "E"};
        for (int i = 0; i < 5; i++) {
            d.ring.addVnode(i * 100 + 50, names[i]);        // 50 A, 150 B, 250 C, 350 D, 450 E
            d.ring.addVnode(i * 100 + 550, names[i]);       // 550 A, 650 B, 750 C, 850 D, 950 E
        }
        return d;
    }

    public static void main(String[] args) {
        // ---------- vector clocks ----------
        check("empty vs empty is EQUAL", new VClock().compare(new VClock()) == VClock.Order.EQUAL);
        check("{A:1} BEFORE {A:1,B:1}", vc("A", 1).compare(vc("A", 1, "B", 1)) == VClock.Order.BEFORE);
        check("{A:2,B:1} AFTER {A:1}", vc("A", 2, "B", 1).compare(vc("A", 1)) == VClock.Order.AFTER);
        check("{A:2} vs {A:1,B:1} CONCURRENT", vc("A", 2).compare(vc("A", 1, "B", 1)) == VClock.Order.CONCURRENT);
        check("missing entry counts as 0: {A:1,B:0} EQUAL {A:1}", vc("A", 1, "B", 0).compare(vc("A", 1)) == VClock.Order.EQUAL);
        {
            VClock m = vc("A", 3, "B", 1).merge(vc("A", 1, "C", 2));
            check("merge takes per-node max", m.compare(vc("A", 3, "B", 1, "C", 2)) == VClock.Order.EQUAL);
            VClock a = vc("A", 1);
            VClock b = a.incremented("A");
            check("increment returns a new clock and leaves the old one alone",
                  b.compare(vc("A", 2)) == VClock.Order.EQUAL && a.compare(vc("A", 1)) == VClock.Order.EQUAL);
        }

        // ---------- preference list ----------
        {
            Ring empty = new Ring();
            check("empty ring gives empty preference list", empty.preferenceList(10, 3).isEmpty());
            Dynamo d = fiveNodes(3, 2, 2);
            check("key 100 -> B, C, D", d.ring.preferenceList(100, 3).equals(List.of("B", "C", "D")));
            check("key exactly on a token belongs to that token (150 -> B, C, D)", d.ring.preferenceList(150, 3).equals(List.of("B", "C", "D")));
            check("wraps around: key 960 -> A, B, C", d.ring.preferenceList(960, 3).equals(List.of("A", "B", "C")));
            check("asks for more than the physical nodes: returns each node once",
                  d.ring.preferenceList(0, 9).equals(List.of("A", "B", "C", "D", "E")));
            Ring r = new Ring();
            r.addVnode(10, "X"); r.addVnode(20, "X"); r.addVnode(30, "Y"); r.addVnode(40, "X"); r.addVnode(50, "Z");
            check("skips repeated vnodes of the same physical node", r.preferenceList(5, 3).equals(List.of("X", "Y", "Z")));
        }

        // ---------- quorum reads and writes ----------
        {
            Dynamo d = fiveNodes(3, 2, 2);
            List<Versioned> g0 = d.get(100, "k");
            check("get of unknown key returns empty list", g0 != null && g0.isEmpty());
            check("put succeeds with all nodes up", d.put(100, "k", "v1", new VClock(), null));
            List<Versioned> got = d.get(100, "k");
            check("get returns the single version", values(got).equals(Set.of("v1")) && got != null && got.size() == 1);
            check("stored on exactly the 3 preference nodes", d.replicaCount("k") == 3);
            d.put(100, "k", "v2", got == null || got.isEmpty() ? new VClock() : got.get(0).clock(), null);
            List<Versioned> g2 = d.get(100, "k");
            check("write with context supersedes: one version v2", values(g2).equals(Set.of("v2")) && g2.size() == 1);
        }
        {
            // concurrent writes from two coordinators without context -> siblings
            Dynamo d = fiveNodes(3, 2, 2);
            d.put(100, "cart", "milk", new VClock(), "B");
            d.put(100, "cart", "eggs", new VClock(), "C");
            List<Versioned> s = d.get(100, "cart");
            check("concurrent writes produce two siblings", values(s).equals(Set.of("milk", "eggs")) && s != null && s.size() == 2);
            VClock ctx = new VClock();
            if (s != null) for (Versioned v : s) ctx = ctx.merge(v.clock());
            d.put(100, "cart", "milk+eggs", ctx, "B");
            check("write with merged context reconciles siblings", values(d.get(100, "cart")).equals(Set.of("milk+eggs")));
            d.put(100, "cart", "milk+eggs", ctx, "C");    // a stale duplicate of the context, different coordinator
            List<Versioned> s2 = d.get(100, "cart");
            check("same context from another coordinator is concurrent again", s2 != null && s2.size() == 2);
        }

        // ---------- sloppy quorum and hinted handoff ----------
        {
            Dynamo d = fiveNodes(3, 2, 2);
            d.setUp("C", false);                          // C is in the preference list B, C, D
            check("put succeeds with one preference node down (sloppy quorum)", d.put(100, "k", "v", new VClock(), null));
            check("E holds a hint for C", d.hintsHeldBy("E").equals(List.of("C:k")));
            check("read still sees the value", values(d.get(100, "k")).equals(Set.of("v")));
            d.setUp("C", true);
            int delivered = d.handoff();
            check("handoff delivers 1 hint after C recovers", delivered == 1);
            check("hint removed from E and C now has the data",
                  d.hintsHeldBy("E").isEmpty() && d.has("C", "k") && !d.has("E", "k"));
            check("handoff again delivers nothing", d.handoff() == 0);
        }
        {
            Dynamo d = fiveNodes(3, 2, 2);
            d.setUp("C", false); d.setUp("D", false);
            d.put(100, "k", "v", new VClock(), null);
            check("hints are held while the target is still down", d.handoff() == 0 && d.hintsHeldBy("E").size() == 1);
            d.setUp("D", true);
            check("partial recovery delivers only D's hint", d.handoff() == 1);
        }
        {
            Dynamo d = fiveNodes(3, 2, 3);
            for (String n : List.of("A", "B", "C")) d.setUp(n, false);
            check("W=3 with only 2 healthy nodes in the cluster fails", !d.put(100, "k", "v", new VClock(), null));
            Dynamo d2 = fiveNodes(3, 3, 2);
            d2.put(100, "k", "v", new VClock(), null);
            for (String n : List.of("A", "B", "C")) d2.setUp(n, false);
            check("R=3 with only 2 healthy nodes returns null", d2.get(100, "k") == null);
        }

        // ---------- larger randomized check ----------
        {
            Dynamo d = fiveNodes(3, 2, 2);
            Random rnd = new Random(5);
            Map<String, String> latest = new HashMap<>();
            String[] names = {"A", "B", "C", "D", "E"};
            boolean ok = true;
            for (int step = 0; step < 3_000; step++) {
                for (String n : names) d.setUp(n, true);
                d.setUp(names[rnd.nextInt(5)], false);           // one random node down per step
                if (step % 7 == 0) d.handoff();
                String key = "k" + rnd.nextInt(200);
                long pos = Math.floorMod(key.hashCode() * 31L, 1000);
                List<Versioned> cur = d.get(pos, key);
                VClock ctx = new VClock();
                if (cur != null) for (Versioned v : cur) ctx = ctx.merge(v.clock());
                String val = "v" + step;
                if (d.put(pos, key, val, ctx, null)) latest.put(key, val);
            }
            for (String n : names) d.setUp(n, true);
            d.handoff();
            for (Map.Entry<String, String> e : latest.entrySet()) {
                long pos = Math.floorMod(e.getKey().hashCode() * 31L, 1000);
                List<Versioned> got = d.get(pos, e.getKey());
                if (got == null || got.size() != 1 || !got.get(0).value().equals(e.getValue())) { ok = false; break; }
            }
            check("3,000 read-modify-writes with rolling failures: every key reads its latest write, no siblings", ok && !latest.isEmpty());
            int hints = 0;
            for (String n : names) hints += d.hintsHeldBy(n).size();
            check("all hints drained after full recovery", hints == 0);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures > 0) System.exit(1);
    }
}

/** Vector clock: node -> counter. A missing node counts as 0. */
final class VClock {
    enum Order { BEFORE, AFTER, EQUAL, CONCURRENT }
    final TreeMap<String, Long> counters = new TreeMap<>();

    /** BEFORE if every entry <= o's and one is <; AFTER the reverse; EQUAL if all equal; else CONCURRENT. */
    Order compare(VClock o) {
        return Order.EQUAL; // TODO
    }

    /** New clock with the per-node maximum. */
    VClock merge(VClock o) {
        return new VClock(); // TODO
    }

    /** New clock equal to this one with node's counter + 1. Do not modify this clock. */
    VClock incremented(String node) {
        return new VClock(); // TODO
    }

    @Override public String toString() { return counters.toString(); }
}

record Versioned(String value, VClock clock) {}

/** Consistent-hash ring of virtual nodes (token -> physical node). */
final class Ring {
    final TreeMap<Long, String> tokens = new TreeMap<>();

    void addVnode(long token, String node) { tokens.put(token, node); }

    /** Walk clockwise from the first token >= pos (wrapping), collecting up to n distinct physical nodes. */
    List<String> preferenceList(long pos, int n) {
        return new ArrayList<>(); // TODO
    }
}

/** A tiny Dynamo: N replicas, R/W quorums, sloppy quorum with hinted handoff, vector-clock siblings. */
final class Dynamo {
    final int n, r, w;
    final Ring ring = new Ring();
    private final Map<String, Boolean> up = new HashMap<>();
    /** node -> key -> sibling versions (none dominates another). */
    private final Map<String, Map<String, List<Versioned>>> store = new HashMap<>();
    /** holder -> list of {intended node, key} hints, in arrival order. */
    private final Map<String, List<String[]>> hints = new HashMap<>();

    Dynamo(int n, int r, int w) { this.n = n; this.r = r; this.w = w; }

    void setUp(String node, boolean isUp) { up.put(node, isUp); }
    boolean isUp(String node) { return up.getOrDefault(node, true); }

    /**
     * put: targets = the first n HEALTHY nodes walking the full preference list. Each of the top-n nodes that is
     * down is covered by one substitute beyond the top n, which records a hint {intended, key}.
     * Fail (return false) if fewer than w targets. Coordinator = given node, else the first target.
     * New version clock = context incremented at the coordinator. Store it on every target:
     * drop versions it dominates; skip it if an existing version dominates or equals it.
     */
    boolean put(long pos, String key, String value, VClock context, String coordinator) {
        return false; // TODO
    }

    /** Read the same targets as put; null if fewer than r; else all non-dominated versions, sorted by value. */
    List<Versioned> get(long pos, String key) {
        return new ArrayList<>(); // TODO
    }

    /**
     * For every hint whose intended node and holder are up: copy the holder's versions of that key to the
     * intended node, drop the hint, and drop the holder's copy once it holds no other hint for that key.
     * Return the number of hints delivered.
     */
    int handoff() {
        return 0; // TODO
    }

    // ----- test helpers -----
    List<String> hintsHeldBy(String node) {
        List<String> out = new ArrayList<>();
        for (String[] h : hints.getOrDefault(node, List.of())) out.add(h[0] + ":" + h[1]);
        return out;
    }
    boolean has(String node, String key) { return !store.getOrDefault(node, Map.of()).getOrDefault(key, List.of()).isEmpty(); }
    int replicaCount(String key) {
        int c = 0;
        for (String node : store.keySet()) if (has(node, key)) c++;
        return c;
    }
}
