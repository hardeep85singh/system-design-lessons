import java.util.*;
import java.util.function.BooleanSupplier;

public class ShardingLab {
    public static void main(String[] args) {
        int failed = 0;
        // ---- Range partitioning with automatic splits (Bigtable tablets, HBase regions) ----
        failed += run("range: empty router has one partition covering everything", () -> {
            RangeRouter r = new RangeRouter(4);
            return r.boundaries().equals(List.of("")) && r.partitionOf("anything").equals("");
        });
        failed += run("range: splits at the median when a partition exceeds the threshold", () -> {
            RangeRouter r = new RangeRouter(4);
            for (String k : List.of("e", "a", "d", "b", "c")) r.put(k);
            return r.boundaries().equals(List.of("", "c")) && r.partitionOf("b").equals("")
                && r.partitionOf("c").equals("c") && r.partitionOf("zzz").equals("c") && r.sizeOf("") == 2 && r.sizeOf("c") == 3;
        });
        failed += run("range: duplicate keys are stored once and do not trigger splits", () -> {
            RangeRouter r = new RangeRouter(2);
            for (int i = 0; i < 10; i++) r.put("same");
            return r.boundaries().size() == 1 && r.sizeOf("") == 1;
        });
        failed += run("range: scan [from, to) counts the partitions it touches", () -> {
            RangeRouter r = new RangeRouter(2);
            for (String k : List.of("a", "b", "c", "d", "e", "f", "g", "h")) r.put(k);
            List<String> b = r.boundaries();
            int all = r.partitionsForRange("", "~");
            int one = r.partitionsForRange("a", "a0");
            int none = r.partitionsForRange("x", "x");
            return all == b.size() && one == 1 && none == 0 && b.size() > 2;
        });
        failed += run("range: monotonically increasing keys all land in the last partition (hot spot)", () -> {
            RangeRouter r = new RangeRouter(10);
            for (int i = 0; i < 100; i++) {
                String k = String.format("t%05d", i);
                r.put(k);
                List<String> b = r.boundaries();
                if (!r.partitionOf(k).equals(b.get(b.size() - 1))) return false;
            }
            return r.boundaries().size() > 5;
        });
        failed += run("range: large, 100,000 keys stay within split bounds", () -> {
            RangeRouter r = new RangeRouter(1000);
            int n = 100_000;
            for (int i = 0; i < n; i++) r.put(String.format("%06d", (int) ((i * 7919L) % n)));
            int total = 0, min = Integer.MAX_VALUE, max = 0;
            for (String lb : r.boundaries()) { int s = r.sizeOf(lb); total += s; min = Math.min(min, s); max = Math.max(max, s); }
            return total == n && max <= 1000 && min >= 400 && r.boundaries().size() >= 100 && r.boundaries().size() <= 250;
        });
        // ---- Hash partitioning with a fixed number of partitions (Riak, Elasticsearch, Couchbase vBuckets) ----
        failed += run("fixed: initial assignment is balanced (max - min <= 1)", () -> {
            FixedPartitions f = new FixedPartitions(10, List.of("n1", "n2", "n3"));
            return spread(f.load()) <= 1 && f.load().values().stream().mapToInt(Integer::intValue).sum() == 10;
        });
        failed += run("fixed: a key's partition never depends on the node count", () -> {
            FixedPartitions f = new FixedPartitions(64, List.of("n1", "n2"));
            int before = f.partitionOf("user:42");
            f.addNode("n3");
            return f.partitionOf("user:42") == before && before >= 0 && before < 64;
        });
        failed += run("fixed: adding a node moves only the partitions it takes, and stays balanced", () -> {
            FixedPartitions f = new FixedPartitions(256, List.of("n1", "n2", "n3", "n4"));
            int moved = f.addNode("n5");
            Map<String, Integer> load = f.load();
            return moved == 51 && load.get("n5") == 51 && spread(load) <= 1;
        });
        failed += run("fixed: adding a node that already exists moves nothing", () -> {
            FixedPartitions f = new FixedPartitions(16, List.of("n1", "n2"));
            return f.addNode("n2") == 0 && f.load().size() == 2;
        });
        failed += run("fixed: removing a node hands its partitions to the others, balanced", () -> {
            FixedPartitions f = new FixedPartitions(12, List.of("n1", "n2", "n3"));
            int moved = f.removeNode("n2");
            Map<String, Integer> load = f.load();
            return moved == 4 && !load.containsKey("n2") && load.get("n1") == 6 && load.get("n3") == 6;
        });
        failed += run("fixed vs naive mod-N: 100,000 keys, 4 -> 5 nodes", () -> {
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < 100_000; i++) keys.add("key-" + i);
            FixedPartitions f = new FixedPartitions(256, List.of("n1", "n2", "n3", "n4"));
            Map<String, String> before = new HashMap<>();
            for (String k : keys) before.put(k, f.nodeOf(k));
            f.addNode("n5");
            int moved = 0;
            for (String k : keys) if (!before.get(k).equals(f.nodeOf(k))) moved++;
            int naive = FixedPartitions.naiveModMoves(keys, 4, 5);
            double fixedFrac = moved / 100_000.0, naiveFrac = naive / 100_000.0;
            return fixedFrac > 0.15 && fixedFrac < 0.25 && naiveFrac > 0.75 && naiveFrac < 0.85;
        });
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int spread(Map<String, Integer> load) {
        int min = Integer.MAX_VALUE, max = 0;
        for (int v : load.values()) { min = Math.min(min, v); max = Math.max(max, v); }
        return max - min;
    }

    static int run(String name, BooleanSupplier t) {
        try {
            boolean ok = t.getAsBoolean();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

// Range partitioning: each partition owns [lowerBound, next lowerBound). The first lower bound is "".
class RangeRouter {
    private final int splitThreshold;
    private final TreeMap<String, TreeSet<String>> parts = new TreeMap<>();

    RangeRouter(int splitThreshold) {
        this.splitThreshold = splitThreshold;
        parts.put("", new TreeSet<>());
    }

    List<String> boundaries() { return new ArrayList<>(parts.keySet()); }

    int sizeOf(String lowerBound) { return parts.get(lowerBound).size(); }

    // The lower bound of the partition that owns key.
    String partitionOf(String key) {
        return parts.floorKey(key);
    }

    // Add key to its partition (a set: duplicates are ignored). If the partition now holds more than
    // splitThreshold keys, split it: the key at index size/2 (sorted order) becomes the lower bound of a
    // new partition that takes that key and everything above it.
    void put(String key) {
        String lb = parts.floorKey(key);
        TreeSet<String> p = parts.get(lb);
        if (!p.add(key) || p.size() <= splitThreshold) return;
        Iterator<String> it = p.iterator();
        for (int i = 0; i < p.size() / 2; i++) it.next();
        String median = it.next();
        TreeSet<String> right = new TreeSet<>(p.tailSet(median, true));
        p.removeAll(right);
        parts.put(median, right);
    }

    // How many partitions a scan of [from, to) must visit. 0 if from >= to.
    int partitionsForRange(String from, String to) {
        if (from.compareTo(to) >= 0) return 0;
        return 1 + parts.subMap(from, false, to, false).size();
    }
}

// Hash partitioning with a fixed partition count P: key -> partition never changes;
// rebalancing moves whole partitions between nodes.
class FixedPartitions {
    private final int p;
    private final String[] owner;              // owner[partition] = node
    private final TreeSet<String> nodes = new TreeSet<>();

    // Assign partition i to nodes.get(i % nodes.size()).
    FixedPartitions(int partitions, List<String> initialNodes) {
        p = partitions;
        owner = new String[partitions];
        nodes.addAll(initialNodes);
        for (int i = 0; i < partitions; i++) owner[i] = initialNodes.get(i % initialNodes.size());
    }

    static int hash(String key) { return key.hashCode() * 0x9E3779B9; }   // spread Java's hashCode bits

    int partitionOf(String key) {
        return Math.floorMod(hash(key), p);
    }

    String nodeOf(String key) {
        return owner[partitionOf(key)];
    }

    // Partitions per node (every node present, even with 0).
    Map<String, Integer> load() {
        Map<String, Integer> m = new TreeMap<>();
        for (String n : nodes) m.put(n, 0);
        for (String o : owner) m.merge(o, 1, Integer::sum);
        return m;
    }

    // New node takes floor(P / newNodeCount) partitions. Each one is taken from the currently most
    // loaded node (ties: smallest name), choosing that node's highest-numbered partition.
    // Return the number of partitions moved. Adding an existing node moves nothing.
    int addNode(String node) {
        if (!nodes.add(node)) return 0;
        int target = p / nodes.size();
        for (int moved = 0; moved < target; moved++) {
            Map<String, Integer> load = load();
            String donor = null;
            for (Map.Entry<String, Integer> e : load.entrySet())
                if (!e.getKey().equals(node) && (donor == null || e.getValue() > load.get(donor))) donor = e.getKey();
            for (int i = p - 1; i >= 0; i--) if (owner[i].equals(donor)) { owner[i] = node; break; }
        }
        return target;
    }

    // Give each of the node's partitions (ascending partition number) to the currently least
    // loaded remaining node (ties: smallest name). Return the number moved.
    int removeNode(String node) {
        if (!nodes.remove(node)) return 0;
        int moved = 0;
        for (int i = 0; i < p; i++) {
            if (!owner[i].equals(node)) continue;
            owner[i] = null;
            Map<String, Integer> load = new TreeMap<>();
            for (String n : nodes) load.put(n, 0);
            for (String o : owner) if (o != null && !o.equals(node)) load.merge(o, 1, Integer::sum);
            String best = null;
            for (Map.Entry<String, Integer> e : load.entrySet())
                if (best == null || e.getValue() < load.get(best)) best = e.getKey();
            owner[i] = best;
            moved++;
        }
        return moved;
    }

    // Naive scheme for comparison: node = hash(key) mod N. Count keys whose node changes from oldN to newN.
    static int naiveModMoves(List<String> keys, int oldN, int newN) {
        int c = 0;
        for (String k : keys) if (Math.floorMod(hash(k), oldN) != Math.floorMod(hash(k), newN)) c++;
        return c;
    }
}
