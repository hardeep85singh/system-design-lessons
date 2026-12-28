import java.util.*;

public class ConsistencyLab {
    static Op w(int p, int v, long s, long e) { return new Op(p, true, v, s, e); }
    static Op r(int p, int v, long s, long e) { return new Op(p, false, v, s, e); }

    public static void main(String[] args) {
        int failed = 0;
        failed += t("empty history is both linearizable and sequential", () ->
            Checker.isLinearizable(List.of()) && Checker.isSequential(List.of()));
        failed += t("read after completed write sees it", () -> {
            List<Op> h = List.of(w(1, 1, 0, 10), r(2, 1, 20, 30));
            return Checker.isLinearizable(h) && Checker.isSequential(h);
        });
        failed += t("stale read after completed write: sequential but NOT linearizable", () -> {
            List<Op> h = List.of(w(1, 1, 0, 10), r(2, 0, 20, 30));
            return !Checker.isLinearizable(h) && Checker.isSequential(h);
        });
        failed += t("read overlapping a write may return old or new", () ->
            Checker.isLinearizable(List.of(w(1, 1, 0, 10), r(2, 1, 5, 6)))
            && Checker.isLinearizable(List.of(w(1, 1, 0, 10), r(2, 0, 5, 6))));
        failed += t("new then old during one long write: not linearizable, still sequential", () -> {
            List<Op> h = List.of(w(1, 1, 0, 100), r(2, 1, 10, 20), r(3, 0, 30, 40));
            return !Checker.isLinearizable(h) && Checker.isSequential(h);
        });
        failed += t("value never written is neither", () -> {
            List<Op> h = List.of(w(1, 1, 0, 10), r(2, 7, 20, 30));
            return !Checker.isLinearizable(h) && !Checker.isSequential(h);
        });
        failed += t("program order violated: reads 2 then 1 after writes 1 then 2", () -> {
            List<Op> h = List.of(w(1, 1, 0, 1), w(1, 2, 2, 3), r(2, 2, 4, 5), r(2, 1, 6, 7));
            return !Checker.isLinearizable(h) && !Checker.isSequential(h);
        });
        failed += t("duplicate values: two writes of 1 and concurrent readers", () -> {
            List<Op> h = List.of(w(1, 1, 0, 10), w(2, 1, 0, 10), w(3, 2, 0, 10), r(4, 1, 20, 30), r(4, 1, 31, 40));
            return Checker.isLinearizable(h) && Checker.isSequential(h);
        });
        failed += t("input order does not matter", () -> {
            List<Op> h = List.of(r(2, 1, 20, 30), w(1, 1, 0, 10));
            return Checker.isLinearizable(h) && Checker.isSequential(h);
        });
        failed += t("large: 60 alternating ops from 6 processes", () -> {
            List<Op> h = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                h.add(w(i % 3, i + 1, i * 10L, i * 10L + 4));
                h.add(r(3 + i % 3, i + 1, i * 10L + 5, i * 10L + 9));
            }
            boolean ok = Checker.isLinearizable(h) && Checker.isSequential(h);
            List<Op> bad = new ArrayList<>(h);
            bad.set(59, r(5, 1, 295, 299)); // last read returns a long-overwritten value
            return ok && !Checker.isLinearizable(bad);
        });
        failed += t("large: 14 fully concurrent writes then a read of any of them", () -> {
            List<Op> h = new ArrayList<>();
            for (int i = 0; i < 14; i++) h.add(w(i, i + 1, 0, 100));
            h.add(r(99, 13, 200, 210));
            List<Op> bad = new ArrayList<>(h);
            bad.set(14, r(99, 0, 200, 210));
            return Checker.isLinearizable(h) && !Checker.isLinearizable(bad);
        });
        // ---- session guarantees ----
        failed += t("read-your-writes holds and is violated", () -> {
            List<SOp> ok = List.of(new SOp(1, true, 5), new SOp(1, false, 5), new SOp(2, false, 3), new SOp(1, false, 6));
            List<SOp> bad = List.of(new SOp(1, true, 5), new SOp(2, false, 2), new SOp(1, false, 4));
            return Session.firstRywViolation(ok) == -1 && Session.firstRywViolation(bad) == 2
                && Session.firstRywViolation(List.of()) == -1;
        });
        failed += t("monotonic reads holds and is violated, per client", () -> {
            List<SOp> ok = List.of(new SOp(1, false, 3), new SOp(2, false, 9), new SOp(1, false, 3), new SOp(2, false, 10));
            List<SOp> bad = List.of(new SOp(1, false, 7), new SOp(2, false, 1), new SOp(1, false, 8), new SOp(1, false, 6));
            return Session.firstMonotonicViolation(ok) == -1 && Session.firstMonotonicViolation(bad) == 3
                && Session.firstMonotonicViolation(List.of(new SOp(1, true, 5))) == -1;
        });
        failed += t("writes do not count as reads for monotonic reads", () -> {
            List<SOp> h = List.of(new SOp(1, false, 4), new SOp(1, true, 2), new SOp(1, false, 4));
            return Session.firstMonotonicViolation(h) == -1 && Session.firstRywViolation(h) == -1;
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

// One completed operation on a single register whose initial value is 0.
// start and end are real-time invocation and response times (start <= end).
record Op(int process, boolean isWrite, int value, long start, long end) {}

// One session operation with a version number (higher = newer), in the order the client issued them.
record SOp(int client, boolean isWrite, long version) {}

// Search for a legal total order (Wing and Gong style backtracking, memoized on (remaining set, value)).
// Linearizable: an op may be placed next only if no remaining op finished before it started (real-time order).
// Sequential:   an op may be placed next only if it is the earliest remaining op of its own process
//               (program order); real time across processes is ignored.
// In both, a read placed next must return the register's current value; a write sets it.
// Histories have at most 63 ops. Within one process, ops never overlap in time.
class Checker {
    static boolean isLinearizable(List<Op> h) { return search(h, true); }
    static boolean isSequential(List<Op> h) { return search(h, false); }

    private static boolean search(List<Op> h, boolean realTime) {
        List<Op> ops = new ArrayList<>(h);
        ops.sort(Comparator.comparingLong(Op::start));
        long full = ops.size() == 64 ? -1L : (1L << ops.size()) - 1;
        return dfs(ops, realTime, full, 0, new HashSet<>());
    }

    private static boolean dfs(List<Op> ops, boolean realTime, long remaining, int value, Set<String> dead) {
        if (remaining == 0) return true;
        String memo = remaining + ":" + value;
        if (dead.contains(memo)) return false;
        for (int i = 0; i < ops.size(); i++) {
            if ((remaining & (1L << i)) == 0) continue;
            Op o = ops.get(i);
            if (!mayGoNext(ops, remaining, i, realTime)) continue;
            if (!o.isWrite() && o.value() != value) continue;
            int next = o.isWrite() ? o.value() : value;
            if (dfs(ops, realTime, remaining & ~(1L << i), next, dead)) return true;
        }
        dead.add(memo);
        return false;
    }

    private static boolean mayGoNext(List<Op> ops, long remaining, int i, boolean realTime) {
        Op o = ops.get(i);
        for (int j = 0; j < ops.size(); j++) {
            if (j == i || (remaining & (1L << j)) == 0) continue;
            Op p = ops.get(j);
            if (realTime) { if (p.end() < o.start()) return false; }
            else if (p.process() == o.process() && p.start() < o.start()) return false;
        }
        return true;
    }
}

class Session {
    // Index of the first read that returns a version older than one its own client wrote earlier; -1 if none.
    static int firstRywViolation(List<SOp> h) {
        Map<Integer, Long> wrote = new HashMap<>();
        for (int i = 0; i < h.size(); i++) {
            SOp o = h.get(i);
            if (o.isWrite()) wrote.merge(o.client(), o.version(), Math::max);
            else if (o.version() < wrote.getOrDefault(o.client(), Long.MIN_VALUE)) return i;
        }
        return -1;
    }

    // Index of the first read that returns an older version than an earlier read by the same client; -1 if none.
    static int firstMonotonicViolation(List<SOp> h) {
        Map<Integer, Long> seen = new HashMap<>();
        for (int i = 0; i < h.size(); i++) {
            SOp o = h.get(i);
            if (o.isWrite()) continue;
            long prev = seen.getOrDefault(o.client(), Long.MIN_VALUE);
            if (o.version() < prev) return i;
            seen.put(o.client(), Math.max(prev, o.version()));
        }
        return -1;
    }
}
