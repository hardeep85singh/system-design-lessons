import java.util.*;

public class WindowLab {
    public static void main(String[] args) {
        int failed = 0;

        failed += check("windowStart floors, including negative timestamps", () ->
            windowStart(25, 10) == 20 && windowStart(20, 10) == 20 && windowStart(0, 10) == 0
            && windowStart(-1, 10) == -10 && windowStart(-10, 10) == -10);

        failed += check("slidingStarts lists every window containing ts", () ->
            slidingStarts(7, 10, 5).equals(List.of(0L, 5L)) && slidingStarts(10, 10, 5).equals(List.of(5L, 10L))
            && slidingStarts(-3, 10, 5).equals(List.of(-10L, -5L)) && slidingStarts(4, 10, 10).equals(List.of(0L)));

        failed += check("empty engine emits nothing, even at end of stream", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            return t.advanceWatermark(Long.MAX_VALUE).isEmpty() && t.late().isEmpty() && t.stateSize() == 0;
        });

        failed += check("in-order events: window fires once the watermark passes its end", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            List<String> out = new ArrayList<>();
            out.addAll(str(t.onEvent("a", 1, 1)));
            out.addAll(str(t.onEvent("a", 5, 2)));
            boolean nothingYet = out.isEmpty();
            out.addAll(str(t.onEvent("a", 12, 3)));   // watermark 11 >= 9
            out.addAll(str(t.advanceWatermark(Long.MAX_VALUE)));
            return nothingYet && out.equals(List.of("a[0,10)=3", "a[10,20)=3")) && t.watermark() == Long.MAX_VALUE;
        });

        failed += check("out-of-order within the bound is still counted", () -> {
            Tumbling t = new Tumbling(10, 5, 0);
            List<String> out = new ArrayList<>();
            out.addAll(str(t.onEvent("a", 1, 1)));
            out.addAll(str(t.onEvent("a", 12, 1)));   // watermark 6: [0,10) still open
            out.addAll(str(t.onEvent("a", 8, 10)));   // arrives late in wall time but on time for the watermark
            boolean wm6 = t.watermark() == 6;
            out.addAll(str(t.onEvent("a", 16, 1)));   // watermark 10 >= 9: fire
            return wm6 && out.equals(List.of("a[0,10)=11")) && t.late().isEmpty();
        });

        failed += check("event later than allowed lateness goes to the late side output", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            t.onEvent("a", 1, 1);
            List<String> fired = str(t.onEvent("a", 15, 1));
            List<String> after = str(t.onEvent("a", 3, 5));
            return fired.equals(List.of("a[0,10)=1")) && after.isEmpty() && t.late().equals(List.of("a@3"));
        });

        failed += check("within allowed lateness: window re-fires with an updated result, then is cleaned up", () -> {
            Tumbling t = new Tumbling(10, 0, 10);
            t.onEvent("a", 1, 1);
            List<String> first = str(t.onEvent("a", 15, 4));   // wm 14: fire [0,10)=1, keep state until wm >= 19
            List<String> upd = str(t.onEvent("a", 3, 2));      // 9 + 10 = 19 > 14: accepted, update
            List<String> next = str(t.onEvent("a", 30, 1));    // wm 29: fire [10,20)=4; [0,10) cleaned
            List<String> tooLate = str(t.onEvent("a", 4, 7));
            return first.equals(List.of("a[0,10)=1")) && upd.equals(List.of("a[0,10)=3 (update)"))
                && next.equals(List.of("a[10,20)=4")) && tooLate.isEmpty() && t.late().equals(List.of("a@4"));
        });

        failed += check("several keys fire in (end, key) order", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            List<String> out = new ArrayList<>();
            out.addAll(str(t.onEvent("b", 2, 1))); out.addAll(str(t.onEvent("a", 3, 1)));
            out.addAll(str(t.onEvent("c", 11, 1)));   // watermark 10: [0,10) fires for a then b
            out.addAll(str(t.onEvent("a", 14, 1)));
            out.addAll(str(t.advanceWatermark(Long.MAX_VALUE)));
            return out.equals(List.of("a[0,10)=1", "b[0,10)=1", "a[10,20)=1", "c[10,20)=1"));
        });

        failed += check("duplicate events at the same timestamp are both summed", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            t.onEvent("a", 4, 2); t.onEvent("a", 4, 2);
            return str(t.advanceWatermark(Long.MAX_VALUE)).equals(List.of("a[0,10)=4"));
        });

        failed += check("watermark never moves backwards", () -> {
            Tumbling t = new Tumbling(10, 0, 0);
            t.advanceWatermark(100);
            t.advanceWatermark(50);
            t.onEvent("a", 60, 1);            // max ts 60 gives 59 < 100: watermark stays 100
            return t.watermark() == 100 && t.late().equals(List.of("a@60"));
        });

        failed += check("state is freed after windows expire", () -> {
            Tumbling t = new Tumbling(10, 0, 5);
            for (int i = 0; i < 50; i++) t.onEvent("k" + (i % 3), i, 1);
            boolean some = t.stateSize() > 0;
            t.advanceWatermark(Long.MAX_VALUE);
            return some && t.stateSize() == 0;
        });

        failed += check("sessions: gaps split, unsorted input, empty input", () -> {
            List<String> s = sess(sessions(List.of(25L, 1L, 3L, 20L, 2L, 40L), 5));
            return s.equals(List.of("[1,8)", "[20,30)", "[40,45)")) && sessions(List.of(), 5).isEmpty();
        });

        failed += check("sessions: one late event bridges two sessions into one", () -> {
            boolean apart = sess(sessions(List.of(0L, 8L), 5)).equals(List.of("[0,5)", "[8,13)"));
            boolean bridged = sess(sessions(List.of(0L, 8L, 4L), 5)).equals(List.of("[0,13)"));
            boolean touching = sess(sessions(List.of(0L, 5L), 5)).equals(List.of("[0,10)"));
            boolean dup = sess(sessions(List.of(7L, 7L), 5)).equals(List.of("[7,12)"));
            return apart && bridged && touching && dup;
        });

        failed += check("large: 100k events over 10 keys", () -> {
            Tumbling t = new Tumbling(1000, 0, 0);
            int fired = 0;
            for (int i = 0; i < 100_000; i++) fired += t.onEvent("k" + (i % 10), i, 1).size();
            List<Result> rest = t.advanceWatermark(Long.MAX_VALUE);
            boolean allSums = true;
            for (Result r : rest) allSums &= r.sum() == 100;
            return fired + rest.size() == 1000 && allSums && t.stateSize() == 0;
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

    static List<String> str(List<Result> rs) { List<String> o = new ArrayList<>(); for (Result r : rs) o.add(r.toString()); return o; }
    static List<String> sess(List<long[]> ss) { List<String> o = new ArrayList<>(); for (long[] s : ss) o.add("[" + s[0] + "," + s[1] + ")"); return o; }

    // One emitted window result. update == true means a re-fire caused by a late (but allowed) event.
    record Result(String key, long start, long end, long sum, boolean update) {
        public String toString() { return key + "[" + start + "," + end + ")=" + sum + (update ? " (update)" : ""); }
    }

    // Start of the tumbling window of length `size` that contains ts. Must floor for negative ts.
    static long windowStart(long ts, long size) {
        return ts - Math.floorMod(ts, size);
    }

    // Starts, ascending, of every sliding window [s, s+size) with step `slide` that contains ts.
    static List<Long> slidingStarts(long ts, long size, long slide) {
        List<Long> out = new ArrayList<>();
        long last = windowStart(ts, slide);
        for (long s = last - size + slide; s <= last; s += slide) if (s + size > ts) out.add(s);
        return out;
    }

    // Session windows: each event opens [ts, ts + gap); overlapping or touching windows merge.
    // Returns {start, end} pairs sorted by start. Input may be unsorted and contain duplicates.
    static List<long[]> sessions(List<Long> timestamps, long gap) {
        List<Long> ts = new ArrayList<>(timestamps);
        Collections.sort(ts);
        List<long[]> out = new ArrayList<>();
        for (long t : ts) {
            long[] cur = out.isEmpty() ? null : out.get(out.size() - 1);
            if (cur != null && t <= cur[1]) cur[1] = Math.max(cur[1], t + gap);
            else out.add(new long[]{t, t + gap});
        }
        return out;
    }

    // Event-time tumbling-window sum per key, with a bounded-out-of-orderness watermark and allowed lateness.
    //  - watermark = (max event time seen) - maxOutOfOrder - 1, starting at Long.MIN_VALUE; it never decreases.
    //  - a window [start, end) fires (emits its sum) once end - 1 <= watermark.
    //  - an event whose window has end - 1 + allowedLateness <= watermark (checked BEFORE this event moves the
    //    watermark) is late: record "key@ts" in late() and drop it.
    //  - otherwise add it; if its window has already fired, emit an updated result at once (update = true).
    //  - after moving the watermark: fire newly complete windows sorted by (end, key), then drop the state of
    //    windows with end - 1 + allowedLateness <= watermark.
    static class Tumbling {
        final long size, maxOutOfOrder, allowedLateness;
        long watermark = Long.MIN_VALUE;
        long maxTs = Long.MIN_VALUE;
        final List<String> late = new ArrayList<>();
        final Map<String, Win> state = new HashMap<>();

        static final class Win { String key; long start, end, sum; boolean fired; }

        Tumbling(long size, long maxOutOfOrder, long allowedLateness) {
            this.size = size; this.maxOutOfOrder = maxOutOfOrder; this.allowedLateness = allowedLateness;
        }

        long watermark() { return watermark; }
        List<String> late() { return late; }
        int stateSize() { return state.size(); }

        List<Result> onEvent(String key, long ts, long value) {
            List<Result> out = new ArrayList<>();
            long start = windowStart(ts, size), end = start + size;
            if (end - 1 + allowedLateness <= watermark) { late.add(key + "@" + ts); return out; }
            Win w = state.computeIfAbsent(key + "|" + start, k -> { Win n = new Win(); n.key = key; n.start = start; n.end = end; return n; });
            w.sum += value;
            if (w.fired) out.add(new Result(w.key, w.start, w.end, w.sum, true));
            maxTs = Math.max(maxTs, ts);
            out.addAll(advanceWatermark(maxTs - maxOutOfOrder - 1));
            return out;
        }

        // Move the watermark forward (e.g. an idle source, or Long.MAX_VALUE at end of input). Never backwards.
        List<Result> advanceWatermark(long wm) {
            List<Result> out = new ArrayList<>();
            if (wm <= watermark) return out;
            watermark = wm;
            List<Win> ready = new ArrayList<>();
            for (Win w : state.values()) if (!w.fired && w.end - 1 <= watermark) ready.add(w);
            ready.sort(Comparator.comparingLong((Win w) -> w.end).thenComparing(w -> w.key));
            for (Win w : ready) { w.fired = true; out.add(new Result(w.key, w.start, w.end, w.sum, false)); }
            state.values().removeIf(w -> w.end - 1 + allowedLateness <= watermark);
            return out;
        }
    }
}
