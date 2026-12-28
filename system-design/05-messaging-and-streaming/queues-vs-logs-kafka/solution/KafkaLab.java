import java.util.*;

public class KafkaLab {
    public static void main(String[] args) {
        int failed = 0;

        failed += check("empty partition: HW 0, nothing readable", () -> {
            Partition p = new Partition("b1", List.of("b2", "b3"));
            return p.highWatermark() == 0 && p.read(0, 10).isEmpty() && p.logEndOffset() == 0;
        });

        failed += check("leader alone in ISR: HW follows its own LEO", () -> {
            Partition p = new Partition("b1", List.of());
            long o0 = p.append("k", "a"), o1 = p.append("k", "b"), o2 = p.append("j", "c");
            List<Rec> r = p.read(0, 10);
            return o0 == 0 && o1 == 1 && o2 == 2 && p.highWatermark() == 3 && r.size() == 3
                && r.get(2).offset() == 2 && r.get(2).value().equals("c");
        });

        failed += check("HW is the minimum LEO across the ISR", () -> {
            Partition p = new Partition("b1", List.of("b2", "b3"));
            for (int i = 0; i < 5; i++) p.append("k" + i, "v" + i);
            p.followerFetched("b2", 5);
            p.followerFetched("b3", 2);
            return p.logEndOffset() == 5 && p.highWatermark() == 2 && p.read(0, 10).size() == 2;
        });

        failed += check("consumers never see records above HW", () -> {
            Partition p = new Partition("b1", List.of("b2"));
            for (int i = 0; i < 4; i++) p.append("k", "v" + i);
            p.followerFetched("b2", 1);
            return p.read(1, 10).isEmpty() && p.read(0, 10).size() == 1 && p.read(3, 10).isEmpty();
        });

        failed += check("shrinking the ISR lets HW advance", () -> {
            Partition p = new Partition("b1", List.of("b2", "b3"));
            for (int i = 0; i < 5; i++) p.append("k", "v" + i);
            p.followerFetched("b2", 5);
            p.followerFetched("b3", 2);
            p.removeFromIsr("b3");
            return p.highWatermark() == 5 && !p.isr().contains("b3");
        });

        failed += check("a lagging replica can rejoin the ISR only once caught up to HW", () -> {
            Partition p = new Partition("b1", List.of("b2", "b3"));
            for (int i = 0; i < 5; i++) p.append("k", "v" + i);
            p.followerFetched("b2", 5);
            p.removeFromIsr("b3");
            p.followerFetched("b3", 2);
            boolean early = p.addToIsr("b3");
            p.followerFetched("b3", 5);
            boolean later = p.addToIsr("b3");
            return !early && later && p.isr().contains("b3") && p.highWatermark() == 5;
        });

        failed += check("follower LEO never moves backwards (duplicate/stale fetch)", () -> {
            Partition p = new Partition("b1", List.of("b2"));
            for (int i = 0; i < 5; i++) p.append("k", "v" + i);
            p.followerFetched("b2", 5);
            p.followerFetched("b2", 3);
            return p.highWatermark() == 5;
        });

        failed += check("read honours fromOffset and max", () -> {
            Partition p = new Partition("b1", List.of());
            for (int i = 0; i < 6; i++) p.append("k", "v" + i);
            List<Rec> r = p.read(1, 2);
            return r.size() == 2 && r.get(0).offset() == 1 && r.get(1).offset() == 2 && p.read(6, 5).isEmpty();
        });

        failed += check("unknown replica and negative offset are rejected", () -> {
            Partition p = new Partition("b1", List.of("b2"));
            boolean a = false, b = false;
            try { p.followerFetched("b9", 1); } catch (IllegalArgumentException e) { a = true; }
            try { p.read(-1, 1); } catch (IllegalArgumentException e) { b = true; }
            return a && b;
        });

        failed += check("acks=all is refused when ISR < min.insync.replicas", () -> {
            Partition p = new Partition("b1", List.of("b2", "b3"));
            boolean ok3 = p.canAcceptAcksAll(2);
            p.removeFromIsr("b2");
            boolean ok2 = p.canAcceptAcksAll(2);
            p.removeFromIsr("b3");
            boolean ok1 = p.canAcceptAcksAll(2);
            return ok3 && ok2 && !ok1;
        });

        failed += check("compaction keeps the latest value per key, offsets unchanged", () -> {
            List<Rec> log = List.of(new Rec(0, "k1", "a"), new Rec(1, "k2", "b"), new Rec(2, "k1", "c"),
                                    new Rec(3, "k3", null), new Rec(4, "k2", "d"));
            List<Rec> kept = compact(log, false);
            List<Long> offs = new ArrayList<>();
            for (Rec r : kept) offs.add(r.offset());
            return offs.equals(List.of(2L, 3L, 4L)) && kept.get(0).value().equals("c");
        });

        failed += check("compaction can drop tombstones after the delete-retention period", () -> {
            List<Rec> log = List.of(new Rec(0, "k1", "a"), new Rec(1, "k1", null), new Rec(2, "k2", "b"));
            List<Rec> kept = compact(log, true);
            return kept.size() == 1 && kept.get(0).offset() == 2;
        });

        failed += check("compaction of an empty log", () -> compact(List.of(), true).isEmpty());

        failed += check("range assignor: 7 partitions over 3 consumers", () ->
            rangeAssign(7, 3).equals(List.of(List.of(0, 1, 2), List.of(3, 4), List.of(5, 6))));

        failed += check("range assignor: more consumers than partitions leaves some idle", () ->
            rangeAssign(2, 4).equals(List.of(List.of(0), List.of(1), List.of(), List.of()))
            && rangeAssign(0, 2).equals(List.of(List.of(), List.of())));

        failed += check("partitionFor is stable and in range, even for Integer.MIN_VALUE hash", () -> {
            // "polygenelubricants".hashCode() == Integer.MIN_VALUE, so Math.abs would stay negative
            int a = partitionFor("polygenelubricants", 7);
            boolean stable = partitionFor("user-42", 12) == partitionFor("user-42", 12);
            boolean inRange = true;
            for (int i = 0; i < 1000; i++) { int x = partitionFor("key" + i, 12); inRange &= x >= 0 && x < 12; }
            return a >= 0 && a < 7 && stable && inRange;
        });

        failed += check("large: 100k appends, follower catches up in chunks", () -> {
            Partition p = new Partition("b1", List.of("b2"));
            for (int i = 0; i < 100_000; i++) p.append("k" + (i % 100), "v" + i);
            for (long f = 0; f <= 100_000; f += 7_000) p.followerFetched("b2", f);
            boolean mid = p.highWatermark() == 98_000;
            p.followerFetched("b2", 100_000);
            List<Rec> compacted = compact(p.read(0, 200_000), false);
            return mid && p.highWatermark() == 100_000 && compacted.size() == 100
                && compacted.get(99).offset() == 99_999;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Case { boolean run() throws Exception; }

    static int check(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }

    // One record in a partition. value == null is a tombstone (delete marker for compaction).
    record Rec(long offset, String key, String value) {}

    // The leader's view of one partition: its log, each follower's log end offset (LEO), and the ISR.
    static class Partition {
        final String leaderId;
        final List<Rec> log = new ArrayList<>();
        final Map<String, Long> followerLeo = new HashMap<>();
        final Set<String> isr = new TreeSet<>();

        Partition(String leaderId, List<String> followers) {
            this.leaderId = leaderId;
            isr.add(leaderId);
            for (String f : followers) { followerLeo.put(f, 0L); isr.add(f); }
        }

        Set<String> isr() { return Collections.unmodifiableSet(isr); }

        // Next offset the leader will assign.
        long logEndOffset() { return log.size(); }

        // Append to the leader log and return the record's offset.
        long append(String key, String value) {
            long off = log.size();
            log.add(new Rec(off, key, value));
            return off;
        }

        // A follower fetched from offset `leo`, which means it holds everything below `leo`.
        // Unknown replica -> IllegalArgumentException. A stale (smaller) value must not move LEO backwards.
        void followerFetched(String replica, long leo) {
            Long cur = followerLeo.get(replica);
            if (cur == null) throw new IllegalArgumentException("unknown replica " + replica);
            followerLeo.put(replica, Math.max(cur, Math.min(leo, log.size())));
        }

        // High watermark: the smallest LEO among ISR members (leader included).
        // Everything below it is on every in-sync replica, so it is "committed".
        long highWatermark() {
            long hw = log.size();
            for (String r : isr) if (!r.equals(leaderId)) hw = Math.min(hw, followerLeo.get(r));
            return hw;
        }

        void removeFromIsr(String replica) {
            if (!replica.equals(leaderId)) isr.remove(replica);
        }

        // A replica may rejoin only when its LEO has reached the current HW. Returns true if it is in the ISR afterwards.
        boolean addToIsr(String replica) {
            Long leo = followerLeo.get(replica);
            if (leo == null) return false;
            if (leo >= highWatermark()) isr.add(replica);
            return isr.contains(replica);
        }

        // Records with offset in [from, HW), at most `max`. from < 0 -> IllegalArgumentException.
        List<Rec> read(long from, int max) {
            if (from < 0) throw new IllegalArgumentException("negative offset");
            long hw = highWatermark();
            List<Rec> out = new ArrayList<>();
            for (long o = from; o < hw && out.size() < max; o++) out.add(log.get((int) o));
            return out;
        }

        // acks=all producer: the broker refuses the write when the ISR is smaller than min.insync.replicas.
        boolean canAcceptAcksAll(int minInsyncReplicas) {
            return isr.size() >= minInsyncReplicas;
        }
    }

    // Keyed partitioning: same key -> same partition. (Kafka's default uses murmur2; hashCode keeps the lab simple.)
    static int partitionFor(String key, int numPartitions) {
        return (key.hashCode() & 0x7fffffff) % numPartitions;
    }

    // Range assignor for one topic: consumer i gets a contiguous block; the first (n % c) consumers get one extra.
    static List<List<Integer>> rangeAssign(int numPartitions, int numConsumers) {
        List<List<Integer>> out = new ArrayList<>();
        int base = numPartitions / numConsumers, extra = numPartitions % numConsumers, next = 0;
        for (int c = 0; c < numConsumers; c++) {
            int take = base + (c < extra ? 1 : 0);
            List<Integer> mine = new ArrayList<>();
            for (int i = 0; i < take; i++) mine.add(next++);
            out.add(mine);
        }
        return out;
    }

    // Log compaction: keep only the latest record per key, in offset order, offsets unchanged.
    // If dropTombstones, also remove keys whose latest record is a tombstone (value == null).
    static List<Rec> compact(List<Rec> log, boolean dropTombstones) {
        Map<String, Long> latest = new HashMap<>();
        for (Rec r : log) latest.put(r.key(), r.offset());
        List<Rec> out = new ArrayList<>();
        for (Rec r : log) {
            if (latest.get(r.key()) != r.offset()) continue;
            if (dropTombstones && r.value() == null) continue;
            out.add(r);
        }
        return out;
    }
}
