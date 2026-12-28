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

    Order compare(VClock o) {
        boolean less = false, greater = false;
        Set<String> keys = new TreeSet<>(counters.keySet());
        keys.addAll(o.counters.keySet());
        for (String k : keys) {
            long a = counters.getOrDefault(k, 0L), b = o.counters.getOrDefault(k, 0L);
            if (a < b) less = true;
            if (a > b) greater = true;
        }
        if (less && greater) return Order.CONCURRENT;
        if (less) return Order.BEFORE;
        if (greater) return Order.AFTER;
        return Order.EQUAL;
    }

    VClock merge(VClock o) {
        VClock m = new VClock();
        m.counters.putAll(counters);
        for (Map.Entry<String, Long> e : o.counters.entrySet()) m.counters.merge(e.getKey(), e.getValue(), Math::max);
        return m;
    }

    VClock incremented(String node) {
        VClock c = new VClock();
        c.counters.putAll(counters);
        c.counters.merge(node, 1L, Long::sum);
        return c;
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
        List<String> out = new ArrayList<>();
        if (tokens.isEmpty()) return out;
        List<String> walk = new ArrayList<>(tokens.tailMap(pos, true).values());
        walk.addAll(tokens.headMap(pos, false).values());
        for (String node : walk) {
            if (out.size() == n) break;
            if (!out.contains(node)) out.add(node);
        }
        return out;
    }
}

/** A tiny Dynamo: N replicas, R/W quorums, sloppy quorum with hinted handoff, vector-clock siblings. */
final class Dynamo {
    final int n, r, w;
    final Ring ring = new Ring();
    private final Map<String, Boolean> up = new HashMap<>();
    private final Map<String, Map<String, List<Versioned>>> store = new HashMap<>();
    /** holder -> list of (intended node, key) hints, in arrival order. */
    private final Map<String, List<String[]>> hints = new HashMap<>();

    Dynamo(int n, int r, int w) { this.n = n; this.r = r; this.w = w; }

    void setUp(String node, boolean isUp) { up.put(node, isUp); }
    boolean isUp(String node) { return up.getOrDefault(node, true); }

    /** Store a version on one replica: drop versions it dominates; skip it if an existing version dominates or equals it. */
    private void apply(String node, String key, Versioned v) {
        List<Versioned> cur = store.computeIfAbsent(node, x -> new HashMap<>()).computeIfAbsent(key, x -> new ArrayList<>());
        for (Versioned e : cur) {
            VClock.Order o = v.clock().compare(e.clock());
            if (o == VClock.Order.BEFORE || o == VClock.Order.EQUAL) return;
        }
        cur.removeIf(e -> v.clock().compare(e.clock()) == VClock.Order.AFTER);
        cur.add(v);
    }

    /**
     * Healthy nodes to contact: walk the full preference list; the first n healthy nodes are used.
     * For each of the top-n nodes that is down, the substitute stores a hint naming it.
     */
    private List<String[]> targets(long pos) {
        List<String> all = ring.preferenceList(pos, Integer.MAX_VALUE);
        List<String> top = all.subList(0, Math.min(n, all.size()));
        Deque<String> missing = new ArrayDeque<>();
        for (String t : top) if (!isUp(t)) missing.add(t);
        List<String[]> out = new ArrayList<>();
        for (String node : all) {
            if (out.size() == n) break;
            if (!isUp(node)) continue;
            String hintFor = top.contains(node) ? null : missing.poll();
            out.add(new String[]{node, hintFor});
        }
        return out;
    }

    /** Coordinator = given node, or first healthy node of the preference list. Returns true if >= w replicas stored it. */
    boolean put(long pos, String key, String value, VClock context, String coordinator) {
        List<String[]> t = targets(pos);
        if (t.size() < w) return false;
        String coord = coordinator != null ? coordinator : t.get(0)[0];
        Versioned v = new Versioned(value, context.incremented(coord));
        for (String[] target : t) {
            apply(target[0], key, v);
            if (target[1] != null) hints.computeIfAbsent(target[0], x -> new ArrayList<>()).add(new String[]{target[1], key});
        }
        return true;
    }

    /** Read from the first n healthy nodes; null if fewer than r; otherwise the reconciled, non-dominated versions. */
    List<Versioned> get(long pos, String key) {
        List<String[]> t = targets(pos);
        if (t.size() < r) return null;
        List<Versioned> result = new ArrayList<>();
        for (String[] target : t) {
            for (Versioned v : store.getOrDefault(target[0], Map.of()).getOrDefault(key, List.of())) {
                boolean dominated = false;
                for (Versioned e : result) {
                    VClock.Order o = v.clock().compare(e.clock());
                    if (o == VClock.Order.BEFORE || o == VClock.Order.EQUAL) { dominated = true; break; }
                }
                if (dominated) continue;
                result.removeIf(e -> v.clock().compare(e.clock()) == VClock.Order.AFTER);
                result.add(v);
            }
        }
        result.sort(Comparator.comparing(Versioned::value));
        return result;
    }

    /** Deliver hints whose intended node is up; the holder then drops its hinted copy. Returns hints delivered. */
    int handoff() {
        int delivered = 0;
        for (Map.Entry<String, List<String[]>> e : hints.entrySet()) {
            String holder = e.getKey();
            Iterator<String[]> it = e.getValue().iterator();
            while (it.hasNext()) {
                String[] h = it.next();
                if (!isUp(h[0]) || !isUp(holder)) continue;
                for (Versioned v : store.getOrDefault(holder, Map.of()).getOrDefault(h[1], List.of())) apply(h[0], h[1], v);
                it.remove();
                delivered++;
                boolean stillHinted = false;
                for (String[] other : e.getValue()) if (other[1].equals(h[1])) stillHinted = true;
                if (!stillHinted) store.getOrDefault(holder, new HashMap<>()).remove(h[1]);
            }
        }
        return delivered;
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
