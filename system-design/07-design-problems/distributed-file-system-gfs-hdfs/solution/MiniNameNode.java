import java.util.*;
import java.util.function.BooleanSupplier;

public class MiniNameNode {
    public static void main(String[] args) {
        int failed = 0;
        failed += test("empty cluster: no targets", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            return nn.chooseTargets("client-1", 3, Set.of()).isEmpty();
        });
        failed += test("one datanode: returns just that node even for replication 3", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            nn.addDataNode("dn1", "/r1");
            return nn.chooseTargets("client-1", 3, Set.of()).equals(List.of("dn1"));
        });
        failed += test("duplicate registration is ignored", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            nn.addDataNode("dn1", "/r1");
            nn.addDataNode("dn1", "/r1");
            return nn.chooseTargets(null, 3, Set.of()).equals(List.of("dn1"));
        });
        failed += test("writer on a datanode: 1st local, 2nd off-rack, 3rd same rack as 2nd", () -> {
            MiniNameNode nn = twoRacks();
            List<String> t = nn.chooseTargets("a2", 3, Set.of());
            return t.size() == 3 && t.get(0).equals("a2")
                && nn.rackOf(t.get(1)).equals("/rB") && nn.rackOf(t.get(2)).equals("/rB")
                && !t.get(1).equals(t.get(2));
        });
        failed += test("off-cluster writer: least loaded first, ties broken by id", () -> {
            MiniNameNode nn = twoRacks();
            return nn.chooseTargets("laptop", 3, Set.of()).equals(List.of("a1", "b1", "b2"));
        });
        failed += test("single rack: falls back to any distinct nodes", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            for (String d : List.of("d1", "d2", "d3", "d4")) nn.addDataNode(d, "/only");
            List<String> t = nn.chooseTargets("d3", 3, Set.of());
            return t.size() == 3 && t.get(0).equals("d3") && new HashSet<>(t).size() == 3;
        });
        failed += test("excluded nodes are never chosen (pipeline retry after a bad node)", () -> {
            MiniNameNode nn = twoRacks();
            List<String> t = nn.chooseTargets("a1", 3, Set.of("a1", "b1"));
            return t.size() == 3 && !t.contains("a1") && !t.contains("b1");
        });
        failed += test("lease: second writer blocked until the soft limit, then may take over", () -> {
            MiniNameNode nn = twoRacks();
            boolean a = nn.acquireLease("/logs/x", "c1", 0);
            boolean again = nn.acquireLease("/logs/x", "c1", 10);
            boolean early = nn.acquireLease("/logs/x", "c2", 59_999);
            boolean late = nn.acquireLease("/logs/x", "c2", 60_010);
            return a && again && !early && late && nn.leaseHolder("/logs/x").equals("c2");
        });
        failed += test("lease: renew resets the clock; hard limit reclaims and closes", () -> {
            MiniNameNode nn = twoRacks();
            nn.acquireLease("/a", "c1", 0);
            nn.acquireLease("/b", "c2", 0);
            nn.renewLease("c1", 50_000);
            boolean blocked = !nn.acquireLease("/a", "c3", 100_000);   // 50s since renew
            List<String> reclaimed = nn.expireHardLeases(3_600_000);  // c2 never renewed
            return blocked && reclaimed.equals(List.of("/b")) && nn.leaseHolder("/b") == null && nn.leaseHolder("/a").equals("c1");
        });
        failed += test("addBlock without the lease throws IllegalStateException", () -> {
            MiniNameNode nn = twoRacks();
            nn.acquireLease("/f", "c1", 0);
            try { nn.addBlock("/f", "c2", 1); return false; } catch (IllegalStateException e) { return true; }
        });
        failed += test("addBlock: ids increase, replicas recorded, loads updated", () -> {
            MiniNameNode nn = twoRacks();
            nn.acquireLease("/f", "a1", 0);
            long b1 = nn.addBlock("/f", "a1", 1);
            long b2 = nn.addBlock("/f", "a1", 2);
            return b1 == 1 && b2 == 2 && nn.replicasOf(b1).size() == 3 && nn.replicasOf(b1).get(0).equals("a1")
                && nn.blocksOf("/f").equals(List.of(1L, 2L)) && nn.load("a1") == 2;
        });
        failed += test("datanode death: under-replicated blocks found; re-replica goes off the surviving rack", () -> {
            MiniNameNode nn = twoRacks();
            nn.addDataNode("c1", "/rC");
            nn.acquireLease("/f", "a1", 0);
            long b = nn.addBlock("/f", "a1", 1);                       // a1, b?, b?
            List<Long> under = nn.markDead("a1");
            String target = nn.reReplicate(b);
            return under.equals(List.of(b)) && target != null && !nn.rackOf(target).equals("/rB")
                && nn.replicasOf(b).size() == 3 && !nn.replicasOf(b).contains("a1");
        });
        failed += test("re-replication with nowhere to go returns null", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            for (String d : List.of("d1", "d2", "d3")) nn.addDataNode(d, "/r");
            nn.acquireLease("/f", "d1", 0);
            long b = nn.addBlock("/f", "d1", 1);
            nn.markDead("d2");
            return nn.reReplicate(b) == null && nn.replicasOf(b).size() == 2;
        });
        failed += test("large: 30 nodes / 5 racks, 3000 blocks, rack spread, balance, recovery", () -> {
            MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
            for (int i = 0; i < 30; i++) nn.addDataNode(String.format("dn%02d", i), "/rack" + (i % 5));
            nn.acquireLease("/big", "etl", 0);
            for (int i = 0; i < 3000; i++) nn.addBlock("/big", "etl", i);
            int min = Integer.MAX_VALUE, max = 0;
            for (int i = 0; i < 30; i++) { int l = nn.load(String.format("dn%02d", i)); min = Math.min(min, l); max = Math.max(max, l); }
            if (max - min > 2) return false;
            for (long b : nn.blocksOf("/big")) {
                List<String> r = nn.replicasOf(b);
                Set<String> racks = new HashSet<>();
                for (String n : r) racks.add(nn.rackOf(n));
                if (r.size() != 3 || new HashSet<>(r).size() != 3 || racks.size() != 2) return false;
            }
            int before = nn.load("dn07");
            List<Long> under = nn.markDead("dn07");
            if (before == 0 || under.size() != before) return false;
            for (long b : under) if (nn.reReplicate(b) == null) return false;
            for (long b : nn.blocksOf("/big")) {
                List<String> r = nn.replicasOf(b);
                Set<String> racks = new HashSet<>();
                for (String n : r) racks.add(nn.rackOf(n));
                if (r.size() != 3 || r.contains("dn07") || racks.size() < 2) return false;
            }
            return true;
        });
        System.exit(failed == 0 ? 0 : 1);
    }

    static MiniNameNode twoRacks() {
        MiniNameNode nn = new MiniNameNode(3, 60_000, 3_600_000);
        nn.addDataNode("a1", "/rA"); nn.addDataNode("a2", "/rA"); nn.addDataNode("a3", "/rA");
        nn.addDataNode("b1", "/rB"); nn.addDataNode("b2", "/rB"); nn.addDataNode("b3", "/rB");
        return nn;
    }

    // ---------------------------------------------------------------------
    record Lease(String client, long lastRenewed) {}

    final int replication;
    final long softLimitMs, hardLimitMs;
    final Map<String, String> rackOf = new TreeMap<>();            // live datanode -> rack
    final Map<String, Integer> load = new HashMap<>();             // datanode -> replicas stored
    final Map<Long, List<String>> replicas = new HashMap<>();      // block -> datanodes
    final Map<String, List<Long>> fileBlocks = new HashMap<>();    // path -> blocks
    final Map<String, Lease> leases = new HashMap<>();             // path -> lease
    long nextBlockId = 1;

    MiniNameNode(int replication, long softLimitMs, long hardLimitMs) {
        this.replication = replication;
        this.softLimitMs = softLimitMs;
        this.hardLimitMs = hardLimitMs;
    }

    void addDataNode(String id, String rack) {
        rackOf.putIfAbsent(id, rack);
        load.putIfAbsent(id, 0);
    }

    String rackOf(String node) { return rackOf.get(node); }
    int load(String node) { return load.getOrDefault(node, 0); }
    List<String> replicasOf(long block) { return replicas.getOrDefault(block, List.of()); }
    List<Long> blocksOf(String path) { return fileBlocks.getOrDefault(path, List.of()); }
    String leaseHolder(String path) { Lease l = leases.get(path); return l == null ? null : l.client(); }

    // Least loaded live node, ties by id, that passes the filter.
    String pick(java.util.function.Predicate<String> ok) {
        String best = null;
        for (String n : rackOf.keySet()) {                         // TreeMap: ids in order
            if (!ok.test(n)) continue;
            if (best == null || load.get(n) < load.get(best)) best = n;
        }
        return best;
    }

    // HDFS default placement for up to `count` distinct live nodes, never from `exclude`:
    // 1st: the writer if it is a usable datanode, else least loaded; 2nd: a different rack from the 1st;
    // 3rd: same rack as the 2nd; more: any. Fall back to any unused node when a rack rule cannot be met.
    List<String> chooseTargets(String writer, int count, Set<String> exclude) {
        List<String> out = new ArrayList<>();
        java.util.function.Predicate<String> free = n -> !exclude.contains(n) && !out.contains(n);
        String first = (writer != null && rackOf.containsKey(writer) && !exclude.contains(writer)) ? writer : pick(free);
        if (first == null || count <= 0) return out;
        out.add(first);
        while (out.size() < count) {
            String next;
            if (out.size() == 1) {
                String r0 = rackOf.get(out.get(0));
                next = pick(n -> free.test(n) && !rackOf.get(n).equals(r0));
            } else if (out.size() == 2) {
                String r1 = rackOf.get(out.get(1));
                next = pick(n -> free.test(n) && rackOf.get(n).equals(r1));
            } else next = null;
            if (next == null) next = pick(free);
            if (next == null) break;
            out.add(next);
        }
        return out;
    }

    // Grant if free, already ours, or the holder has not renewed within the soft limit.
    boolean acquireLease(String path, String client, long now) {
        Lease l = leases.get(path);
        if (l == null || l.client().equals(client) || now - l.lastRenewed() >= softLimitMs) {
            leases.put(path, new Lease(client, now));
            return true;
        }
        return false;
    }

    void renewLease(String client, long now) {
        for (Map.Entry<String, Lease> e : leases.entrySet())
            if (e.getValue().client().equals(client)) e.setValue(new Lease(client, now));
    }

    // Leases not renewed within the hard limit are revoked (the NameNode would recover and close the file).
    List<String> expireHardLeases(long now) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Lease> e : leases.entrySet())
            if (now - e.getValue().lastRenewed() >= hardLimitMs) out.add(e.getKey());
        Collections.sort(out);
        for (String p : out) leases.remove(p);
        return out;
    }

    // Allocate the next block of `path` for `client` (who must hold the lease) and place its replicas.
    long addBlock(String path, String client, long now) {
        Lease l = leases.get(path);
        if (l == null || !l.client().equals(client)) throw new IllegalStateException("no lease on " + path + " for " + client);
        List<String> targets = chooseTargets(client, replication, Set.of());
        long id = nextBlockId++;
        replicas.put(id, new ArrayList<>(targets));
        for (String t : targets) load.merge(t, 1, Integer::sum);
        fileBlocks.computeIfAbsent(path, k -> new ArrayList<>()).add(id);
        return id;
    }

    // Remove a dead datanode; return the sorted ids of blocks that lost a replica and are now below `replication`.
    List<Long> markDead(String node) {
        rackOf.remove(node);
        load.remove(node);
        List<Long> under = new ArrayList<>();
        for (Map.Entry<Long, List<String>> e : replicas.entrySet()) {
            if (e.getValue().remove(node) && e.getValue().size() < replication) under.add(e.getKey());
        }
        Collections.sort(under);
        return under;
    }

    // Add one replica of `block` on a live node that lacks it. If all current replicas share one rack,
    // prefer a different rack. Return the chosen node, or null if none is available.
    String reReplicate(long block) {
        List<String> cur = replicas.get(block);
        if (cur == null) return null;
        Set<String> racks = new HashSet<>();
        for (String n : cur) racks.add(rackOf.get(n));
        String t = null;
        if (racks.size() == 1) t = pick(n -> !cur.contains(n) && !racks.contains(rackOf.get(n)));
        if (t == null) t = pick(n -> !cur.contains(n));
        if (t == null) return null;
        cur.add(t);
        load.merge(t, 1, Integer::sum);
        return t;
    }

    // ---------------------------------------------------------------------
    static int test(String name, BooleanSupplier t) {
        boolean ok;
        String extra = "";
        try { ok = t.getAsBoolean(); } catch (RuntimeException e) { ok = false; extra = " (" + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name + extra);
        return ok ? 0 : 1;
    }
}
