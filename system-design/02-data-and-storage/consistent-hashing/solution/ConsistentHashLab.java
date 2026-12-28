import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.ToLongFunction;

public class ConsistentHashLab {
    static int failures = 0;

    static void test(String name, BooleanSupplier t) {
        boolean ok;
        try { ok = t.getAsBoolean(); }
        catch (RuntimeException e) { ok = false; name += " (threw " + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    // Test hasher for a tiny 0..99 ring that matches the lesson diagrams.
    // Vnode labels "A#0".."E#0" sit at fixed spots; key "k42" hashes to 42.
    static long tiny(String s) {
        switch (s) {
            case "A#0": return 10;
            case "B#0": return 35;
            case "E#0": return 50;
            case "C#0": return 60;
            case "D#0": return 85;
        }
        if (s.startsWith("k")) return Long.parseLong(s.substring(1));
        throw new IllegalArgumentException("unknown label " + s);
    }

    static ConsistentHashRing tinyRing(String... nodes) {
        ConsistentHashRing r = new ConsistentHashRing(1, ConsistentHashLab::tiny);
        for (String n : nodes) r.addNode(n);
        return r;
    }

    static Map<String, String> owners(ConsistentHashRing r, int keys) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < keys; i++) m.put("user:" + i, r.getNode("user:" + i));
        return m;
    }

    public static void main(String[] args) {
        test("empty ring returns null and no replicas", () -> {
            ConsistentHashRing r = new ConsistentHashRing(10);
            return r.getNode("x") == null && r.getNodes("x", 3).isEmpty();
        });
        test("single node owns every key", () -> {
            ConsistentHashRing r = new ConsistentHashRing(50);
            r.addNode("solo");
            for (int i = 0; i < 1000; i++) if (!"solo".equals(r.getNode("k" + i))) return false;
            return true;
        });
        test("clockwise lookup: k42 -> C, exact hit k60 -> C", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D");
            return "C".equals(r.getNode("k42")) && "C".equals(r.getNode("k60"));
        });
        test("wrap-around: k90 and k5 -> A", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D");
            return "A".equals(r.getNode("k90")) && "A".equals(r.getNode("k5"));
        });
        test("adding E at 50 steals only (35,50] from C", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D", "E");
            return "E".equals(r.getNode("k42")) && "C".equals(r.getNode("k55"))
                && "B".equals(r.getNode("k20"));
        });
        test("removing B hands (10,35] to C", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D");
            r.removeNode("B");
            return "C".equals(r.getNode("k20")) && "A".equals(r.getNode("k95"));
        });
        test("duplicate add is a no-op", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D");
            r.addNode("C");
            return r.nodeCount() == 4;
        });
        test("replicas: next distinct nodes clockwise, with wrap", () -> {
            ConsistentHashRing r = tinyRing("A", "B", "C", "D");
            return r.getNodes("k42", 2).equals(List.of("C", "D"))
                && r.getNodes("k90", 3).equals(List.of("A", "B", "C"))
                && r.getNodes("k1", 10).size() == 4;
        });
        test("replicas never repeat a physical node (vnodes)", () -> {
            ConsistentHashRing r = new ConsistentHashRing(100);
            for (int i = 0; i < 5; i++) r.addNode("node-" + i);
            for (int i = 0; i < 2000; i++) {
                List<String> rep = r.getNodes("user:" + i, 3);
                if (rep.size() != 3 || new HashSet<>(rep).size() != 3) return false;
                if (!rep.get(0).equals(r.getNode("user:" + i))) return false;
            }
            return true;
        });
        test("balance: 10 nodes x 160 vnodes, max/avg < 1.3", () -> {
            ConsistentHashRing r = new ConsistentHashRing(160);
            for (int i = 0; i < 10; i++) r.addNode("node-" + i);
            Map<String, Integer> load = new HashMap<>();
            for (String n : owners(r, 100_000).values()) load.merge(n, 1, Integer::sum);
            int max = Collections.max(load.values());
            return load.size() == 10 && max / 10_000.0 < 1.3;
        });
        test("add node: only keys moving TO the new node change (~1/11)", () -> {
            ConsistentHashRing r = new ConsistentHashRing(160);
            for (int i = 0; i < 10; i++) r.addNode("node-" + i);
            Map<String, String> before = owners(r, 100_000);
            r.addNode("node-10");
            Map<String, String> after = owners(r, 100_000);
            int moved = 0;
            for (String k : before.keySet()) {
                if (!before.get(k).equals(after.get(k))) {
                    if (!"node-10".equals(after.get(k))) return false;
                    moved++;
                }
            }
            double f = moved / 100_000.0;
            return f > 0.05 && f < 0.14;
        });
        test("remove node: keys on other nodes stay put", () -> {
            ConsistentHashRing r = new ConsistentHashRing(160);
            for (int i = 0; i < 10; i++) r.addNode("node-" + i);
            Map<String, String> before = owners(r, 50_000);
            r.removeNode("node-3");
            Map<String, String> after = owners(r, 50_000);
            for (String k : before.keySet()) {
                String b = before.get(k);
                if (!b.equals("node-3") && !b.equals(after.get(k))) return false;
                if ("node-3".equals(after.get(k))) return false;
            }
            return r.nodeCount() == 9;
        });
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

class ConsistentHashRing {
    private final TreeMap<Long, String> ring = new TreeMap<>(); // position -> physical node
    private final Set<String> nodes = new HashSet<>();
    private final int vnodes;
    private final ToLongFunction<String> hasher;

    ConsistentHashRing(int vnodes, ToLongFunction<String> hasher) {
        this.vnodes = vnodes;
        this.hasher = hasher;
    }

    ConsistentHashRing(int vnodes) { this(vnodes, ConsistentHashRing::defaultHash); }

    // FNV-1a 64-bit, then the MurmurHash3 finalizer so nearby inputs spread out.
    static long defaultHash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) { h ^= (b & 0xff); h *= 0x100000001b3L; }
        h ^= h >>> 33; h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    int nodeCount() { return nodes.size(); }

    // Vnode i of node "n" is placed at hasher("n#i").

    void addNode(String node) {
        if (!nodes.add(node)) return;
        for (int i = 0; i < vnodes; i++) ring.put(hasher.applyAsLong(node + "#" + i), node);
    }

    void removeNode(String node) {
        if (!nodes.remove(node)) return;
        for (int i = 0; i < vnodes; i++) {
            long p = hasher.applyAsLong(node + "#" + i);
            if (node.equals(ring.get(p))) ring.remove(p); // a colliding point may belong to someone else
        }
    }

    String getNode(String key) {
        if (ring.isEmpty()) return null;
        Map.Entry<Long, String> e = ring.ceilingEntry(hasher.applyAsLong(key));
        return (e != null ? e : ring.firstEntry()).getValue();
    }

    List<String> getNodes(String key, int r) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (ring.isEmpty() || r <= 0) return new ArrayList<>(out);
        int want = Math.min(r, nodes.size());
        long h = hasher.applyAsLong(key);
        for (String n : ring.tailMap(h, true).values()) { out.add(n); if (out.size() == want) return new ArrayList<>(out); }
        for (String n : ring.headMap(h, false).values()) { out.add(n); if (out.size() == want) break; }
        return new ArrayList<>(out);
    }
}
