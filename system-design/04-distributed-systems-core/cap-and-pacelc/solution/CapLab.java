import java.util.*;

public class CapLab {
    public static void main(String[] args) {
        int failed = 0;
        failed += t("no partition: CP write at one node is read at another", () -> {
            Cluster c = new Cluster(3, Mode.CP);
            return c.write(0, "a").ok() && c.read(2).equals(new Resp(true, "a"));
        });
        failed += t("read before any write returns ok with null", () ->
            new Cluster(3, Mode.CP).read(1).equals(new Resp(true, null))
            && new Cluster(3, Mode.AP).read(1).equals(new Resp(true, null)));
        failed += t("CP: minority side refuses reads and writes, majority side works", () -> {
            Cluster c = new Cluster(5, Mode.CP);
            c.write(0, "v1");
            c.partition(Set.of(0, 1));
            Resp w0 = c.write(0, "minority"), w3 = c.write(3, "v2");
            Resp r1 = c.read(1), r4 = c.read(4);
            return !w0.ok() && w3.ok() && !r1.ok() && r4.equals(new Resp(true, "v2"));
        });
        failed += t("CP: after heal every node reads the majority's value", () -> {
            Cluster c = new Cluster(5, Mode.CP);
            c.write(0, "v1");
            c.partition(Set.of(0, 1));
            c.write(2, "v2");
            c.heal();
            return c.read(0).equals(new Resp(true, "v2")) && c.read(1).equals(new Resp(true, "v2"));
        });
        failed += t("CP: an even split leaves no side with a majority", () -> {
            Cluster c = new Cluster(4, Mode.CP);
            c.partition(Set.of(0, 1));
            return !c.write(0, "x").ok() && !c.write(3, "y").ok() && !c.read(2).ok();
        });
        failed += t("AP: both sides accept writes and reads diverge", () -> {
            Cluster c = new Cluster(5, Mode.AP);
            c.write(0, "v1");
            c.partition(Set.of(0, 1));
            boolean a = c.write(0, "left").ok(), b = c.write(4, "right").ok();
            return a && b && c.read(1).value().equals("left") && c.read(3).value().equals("right");
        });
        failed += t("AP: heal converges by last-writer-wins and one write is lost", () -> {
            Cluster c = new Cluster(5, Mode.AP);
            c.write(0, "v1");                      // version 1
            c.partition(Set.of(0, 1));
            c.write(0, "left");                    // version 2 on the left
            c.write(3, "right-1");                 // version 2 on the right
            c.write(4, "right-2");                 // version 3 on the right
            c.heal();
            for (int i = 0; i < 5; i++) if (!c.read(i).value().equals("right-2")) return false;
            return true;
        });
        failed += t("AP: equal versions tie-break on the higher node id", () -> {
            Cluster c = new Cluster(4, Mode.AP);
            c.partition(Set.of(0, 1));
            c.write(1, "from-1");                  // version 1, node 1
            c.write(2, "from-2");                  // version 1, node 2
            c.heal();
            return c.read(0).value().equals("from-2") && c.read(3).value().equals("from-2");
        });
        failed += t("single node: always a majority of one", () -> {
            Cluster c = new Cluster(1, Mode.CP);
            c.partition(Set.of(0));
            return c.write(0, "solo").ok() && c.read(0).equals(new Resp(true, "solo"));
        });
        failed += t("quorum overlap rule R + W > N", () ->
            Quorum.overlaps(3, 2, 2) && !Quorum.overlaps(3, 1, 1) && Quorum.overlaps(5, 3, 3)
            && !Quorum.overlaps(5, 2, 3) && Quorum.overlaps(3, 1, 3) && Quorum.overlaps(1, 1, 1));
        failed += t("latency of waiting for k of n replicas is the k-th fastest", () -> {
            int[] lat = {5, 80, 12, 30, 7};
            return Quorum.latency(lat, 1) == 5 && Quorum.latency(lat, 3) == 12 && Quorum.latency(lat, 5) == 80
                && Quorum.latency(lat, 6) == -1 && Quorum.latency(new int[]{}, 1) == -1 && Quorum.latency(lat, 0) == -1
                && lat[0] == 5 && lat[1] == 80; // input not modified
        });
        failed += t("latency with duplicates and a large replica set", () -> {
            if (Quorum.latency(new int[]{9, 9, 9, 1}, 3) != 9) return false;
            int n = 100_001;
            int[] lat = new int[n];
            for (int i = 0; i < n; i++) lat[i] = (int) ((i * 7919L) % n);
            return Quorum.latency(lat, n / 2 + 1) == n / 2;
        });
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Case { boolean run(); }

    static int t(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

enum Mode { CP, AP }

record Resp(boolean ok, String value) {}

// A replicated register on n nodes (ids 0..n-1). A write is applied synchronously to every node
// the writer can reach (its side of the partition). Each node stores (value, version, writerId).
//  CP: a read or write succeeds only if the node's side holds a strict majority (> n/2).
//      A write's version = max version on the side + 1. A read returns the highest-version value on the side.
//  AP: reads and writes always succeed. A write's version = max version on the side + 1, writerId = node.
//      A read returns the local node's value.
//  heal(): the partition ends and every node adopts the winner: highest version, ties to the higher writerId.
class Cluster {
    private final int n;
    private final Mode mode;
    private final String[] value;
    private final long[] version;
    private final int[] writer;
    private Set<Integer> sideA = null; // null = no partition

    Cluster(int n, Mode mode) {
        this.n = n; this.mode = mode;
        value = new String[n]; version = new long[n]; writer = new int[n];
        Arrays.fill(writer, -1);
    }

    void partition(Set<Integer> sideA) { this.sideA = new HashSet<>(sideA); }

    void heal() {
        int best = 0;
        for (int i = 1; i < n; i++) if (wins(i, best)) best = i;
        for (int i = 0; i < n; i++) { value[i] = value[best]; version[i] = version[best]; writer[i] = writer[best]; }
        sideA = null;
    }

    Resp write(int node, String v) {
        List<Integer> side = side(node);
        if (mode == Mode.CP && side.size() * 2 <= n) return new Resp(false, null);
        long max = 0;
        for (int i : side) max = Math.max(max, version[i]);
        for (int i : side) { value[i] = v; version[i] = max + 1; writer[i] = node; }
        return new Resp(true, v);
    }

    Resp read(int node) {
        if (mode == Mode.AP) return new Resp(true, value[node]);
        List<Integer> side = side(node);
        if (side.size() * 2 <= n) return new Resp(false, null);
        int best = side.get(0);
        for (int i : side) if (wins(i, best)) best = i;
        return new Resp(true, value[best]);
    }

    private boolean wins(int a, int b) {
        return version[a] > version[b] || (version[a] == version[b] && writer[a] > writer[b]);
    }

    private List<Integer> side(int node) {
        List<Integer> s = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            boolean same = sideA == null || sideA.contains(i) == sideA.contains(node);
            if (same) s.add(i);
        }
        return s;
    }
}

class Quorum {
    // Do every read quorum of size r and write quorum of size w among n replicas intersect?
    static boolean overlaps(int n, int r, int w) { return r + w > n; }

    // A coordinator that waits for k of the replicas returns when the k-th fastest answers.
    // Return -1 if k < 1 or k > number of replicas. Do not modify the input.
    static int latency(int[] replicaLatencies, int k) {
        if (k < 1 || k > replicaLatencies.length) return -1;
        int[] copy = replicaLatencies.clone();
        Arrays.sort(copy);
        return copy[k - 1];
    }
}
