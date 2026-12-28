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
        // TODO: writer-local (or least loaded) first, then a node on another rack, then a node on the 2nd node's rack, then any; fall back to any unused node; use pick(...)
        throw new UnsupportedOperationException("not written yet");
    }

    // Grant if free, already ours, or the holder has not renewed within the soft limit.
    boolean acquireLease(String path, String client, long now) {
        // TODO: grant if no lease, same client, or holder silent for >= softLimitMs
        throw new UnsupportedOperationException("not written yet");
    }

    void renewLease(String client, long now) {
        // TODO: refresh lastRenewed on every lease this client holds
        throw new UnsupportedOperationException("not written yet");
    }

    // Leases not renewed within the hard limit are revoked (the NameNode would recover and close the file).
    List<String> expireHardLeases(long now) {
        // TODO: remove and return (sorted) paths whose lease is >= hardLimitMs old
        throw new UnsupportedOperationException("not written yet");
    }

    // Allocate the next block of `path` for `client` (who must hold the lease) and place its replicas.
    long addBlock(String path, String client, long now) {
        // TODO: check the lease, choose targets with the client as writer, record replicas, bump loads, append block to the file
        throw new UnsupportedOperationException("not written yet");
    }

    // Remove a dead datanode; return the sorted ids of blocks that lost a replica and are now below `replication`.
    List<Long> markDead(String node) {
        // TODO: drop the node from topology and load; remove it from every block; return sorted under-replicated block ids
        throw new UnsupportedOperationException("not written yet");
    }

    // Add one replica of `block` on a live node that lacks it. If all current replicas share one rack,
    // prefer a different rack. Return the chosen node, or null if none is available.
    String reReplicate(long block) {
        // TODO: pick a live node without the block; if all replicas share a rack, prefer another rack; update load
        throw new UnsupportedOperationException("not written yet");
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
