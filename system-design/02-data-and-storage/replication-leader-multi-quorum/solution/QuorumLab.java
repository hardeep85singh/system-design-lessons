import java.util.*;
import java.util.function.BooleanSupplier;

public class QuorumLab {
    public static void main(String[] args) {
        int failed = 0;
        failed += run("quorum write then quorum read returns the value", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            boolean w = s.write("k", "v1", 1);
            ReadResult r = s.read("k");
            return w && r.ok() && "v1".equals(r.value()) && r.version() == 1;
        });
        failed += run("missing key reads as ok with null value and version 0", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            ReadResult r = s.read("nope");
            return r.ok() && r.value() == null && r.version() == 0;
        });
        failed += run("last-writer-wins: an older version arriving late does not overwrite", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            s.write("k", "new", 5);
            s.write("k", "old", 3);          // delayed duplicate / reordered write
            s.write("k", "new", 5);          // exact duplicate is harmless
            ReadResult r = s.read("k");
            return "new".equals(r.value()) && r.version() == 5 && "new".equals(s.valueOn(2, "k"));
        });
        failed += run("write fails when fewer than W replicas ack, and is not rolled back", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            s.fail(1); s.fail(2);
            boolean w = s.write("k", "v", 1);
            return !w && "v".equals(s.valueOn(0, "k")) && s.valueOn(1, "k") == null;
        });
        failed += run("R + W <= N can read stale data", () -> {
            QuorumStore s = new QuorumStore(3, 3, 1, 1, false);
            s.write("k", "v1", 1);
            s.fail(0);
            s.write("k", "v2", 2);           // n0 misses it
            s.recover(0);                    // no hints: n0 is still stale
            ReadResult r = s.read("k");      // R=1 asks n0 first
            return r.ok() && "v1".equals(r.value());
        });
        failed += run("R + W > N reads the latest and read-repairs the stale replica", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            s.write("k", "v1", 1);
            s.fail(0);
            boolean w = s.write("k", "v2", 2); // n1, n2 ack
            s.recover(0);
            ReadResult r = s.read("k");        // asks n0 (stale) and n1 (fresh)
            return w && "v2".equals(r.value()) && r.version() == 2 && "v2".equals(s.valueOn(0, "k"));
        });
        failed += run("read repair only touches replicas that were asked", () -> {
            QuorumStore s = new QuorumStore(3, 3, 1, 2, false);
            s.fail(0); s.fail(1);
            s.write("k", "v", 1);               // only n2 has it
            s.recover(0); s.recover(1);
            s.read("k");                         // asks n0, n1: neither has it
            boolean before = s.valueOn(0, "k") == null && s.valueOn(1, "k") == null;
            s.fail(1);
            ReadResult r = s.read("k");          // asks n0, n2: finds v, repairs n0
            return before && "v".equals(r.value()) && "v".equals(s.valueOn(0, "k")) && s.valueOn(1, "k") == null;
        });
        failed += run("read fails when fewer than R home replicas are up", () -> {
            QuorumStore s = new QuorumStore(3, 3, 2, 2, false);
            s.write("k", "v", 1);
            s.fail(0); s.fail(1);
            return !s.read("k").ok();
        });
        failed += run("sloppy quorum: fallbacks hold hints and count toward W", () -> {
            QuorumStore s = new QuorumStore(5, 3, 2, 2, true);   // n3, n4 are fallbacks
            s.fail(1); s.fail(2);
            boolean w = s.write("k", "v", 1);                    // n0 + hints on n3, n4
            return w && s.hintCount(3) == 1 && s.hintCount(4) == 1 && s.valueOn(1, "k") == null;
        });
        failed += run("hinted handoff delivers on recovery and clears the hint", () -> {
            QuorumStore s = new QuorumStore(5, 3, 2, 2, true);
            s.fail(1); s.fail(2);
            s.write("k", "v", 1);
            s.recover(1);
            boolean mid = "v".equals(s.valueOn(1, "k")) && s.hintCount(3) == 0 && s.hintCount(4) == 1;
            s.recover(2);
            return mid && "v".equals(s.valueOn(2, "k")) && s.hintCount(4) == 0;
        });
        failed += run("several writes while down: the hint keeps only the newest version", () -> {
            QuorumStore s = new QuorumStore(4, 3, 2, 2, true);
            s.fail(2);
            s.write("k", "a", 1); s.write("k", "b", 2);
            boolean one = s.hintCount(3) == 1;
            s.recover(2);
            return one && "b".equals(s.valueOn(2, "k"));
        });
        failed += run("strict quorum (sloppy off) stores no hints", () -> {
            QuorumStore s = new QuorumStore(5, 3, 2, 2, false);
            s.fail(2);
            s.write("k", "v", 1);
            return s.hintCount(3) == 0 && s.hintCount(4) == 0;
        });
        failed += run("large: 10,000 keys under rolling failures, all reads see the latest", () -> {
            QuorumStore s = new QuorumStore(4, 3, 2, 2, true);
            int down = -1;
            for (int i = 0; i < 10_000; i++) {
                if (i % 1000 == 0) { if (down >= 0) s.recover(down); down = (i / 1000) % 3; s.fail(down); }
                if (!s.write("k" + (i % 2500), "v" + i, i + 1)) return false;
            }
            s.recover(down);
            for (int j = 0; j < 2500; j++) {
                int last = 7500 + j;                      // last write to key j
                ReadResult r = s.read("k" + j);
                if (!r.ok() || !("v" + last).equals(r.value()) || r.version() != last + 1) return false;
            }
            return s.hintCount(3) == 0;
        });
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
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

record Versioned(long version, String value) {}

record ReadResult(boolean ok, String value, long version) {}

// Leaderless (Dynamo-style) replication of every key on nodes 0..n-1 ("home" replicas).
// Nodes n..total-1 are fallbacks used only by sloppy quorums. Versions are writer-supplied
// timestamps; every replica applies last-writer-wins (keep the higher version).
class QuorumStore {
    private final int n, w, r;
    private final boolean sloppy;
    private final boolean[] up;
    private final List<Map<String, Versioned>> data = new ArrayList<>();
    // hints.get(fallback).get(homeNode).get(key) = newest version to hand off
    private final List<Map<Integer, Map<String, Versioned>>> hints = new ArrayList<>();

    QuorumStore(int totalNodes, int n, int w, int r, boolean sloppy) {
        this.n = n; this.w = w; this.r = r; this.sloppy = sloppy;
        up = new boolean[totalNodes];
        Arrays.fill(up, true);
        for (int i = 0; i < totalNodes; i++) { data.add(new HashMap<>()); hints.add(new HashMap<>()); }
    }

    void fail(int node) { up[node] = false; }

    String valueOn(int node, String key) { Versioned v = data.get(node).get(key); return v == null ? null : v.value(); }

    int hintCount(int node) {
        int c = 0;
        for (Map<String, Versioned> m : hints.get(node).values()) c += m.size();
        return c;
    }

    // Given helper: last-writer-wins apply on one node's map.
    static void lww(Map<String, Versioned> m, String key, Versioned v) {
        Versioned cur = m.get(key);
        if (cur == null || v.version() > cur.version()) m.put(key, v);
    }

    // Send to every up home replica (each is an ack). If sloppy, each down home replica's copy goes
    // to the next unused up fallback node as a hint (also an ack). Return acks >= W. No rollback.
    boolean write(String key, String value, long version) {
        Versioned v = new Versioned(version, value);
        int acks = 0;
        int nextFallback = n;
        for (int i = 0; i < n; i++) {
            if (up[i]) { lww(data.get(i), key, v); acks++; continue; }
            if (!sloppy) continue;
            while (nextFallback < up.length && !up[nextFallback]) nextFallback++;
            if (nextFallback >= up.length) continue;
            lww(hints.get(nextFallback).computeIfAbsent(i, k -> new HashMap<>()), key, v);
            acks++;
            nextFallback++;
        }
        return acks >= w;
    }

    // Ask the first R up home replicas in index order. Fewer than R up: ok=false.
    // Answer with the highest version seen (missing = version 0, value null), then
    // read-repair every asked replica that returned an older version.
    ReadResult read(String key) {
        List<Integer> asked = new ArrayList<>();
        for (int i = 0; i < n && asked.size() < r; i++) if (up[i]) asked.add(i);
        if (asked.size() < r) return new ReadResult(false, null, 0);
        Versioned best = null;
        for (int i : asked) {
            Versioned v = data.get(i).get(key);
            if (v != null && (best == null || v.version() > best.version())) best = v;
        }
        if (best == null) return new ReadResult(true, null, 0);
        for (int i : asked) lww(data.get(i), key, best);
        return new ReadResult(true, best.value(), best.version());
    }

    // Mark the node up, then every fallback hands off the hints it holds for this node
    // (last-writer-wins) and forgets them.
    void recover(int node) {
        up[node] = true;
        for (Map<Integer, Map<String, Versioned>> h : hints) {
            Map<String, Versioned> mine = h.remove(node);
            if (mine == null) continue;
            for (Map.Entry<String, Versioned> e : mine.entrySet()) lww(data.get(node), e.getKey(), e.getValue());
        }
    }
}
