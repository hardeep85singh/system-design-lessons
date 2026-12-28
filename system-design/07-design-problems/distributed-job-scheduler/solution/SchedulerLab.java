import java.util.*;

public class SchedulerLab {
    static int failures = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        // ---------- Part 1: hashed timing wheel ----------
        {
            TimingWheel w = new TimingWheel(8, 100, 0);
            check("empty wheel fires nothing", w.advanceTo(10_000).isEmpty());
        }
        {
            TimingWheel w = new TimingWheel(8, 100, 0);
            w.schedule("a", 250);  // first tick at or after 250 ms is tick 3 (300 ms)
            check("not fired before its tick", w.advanceTo(299).isEmpty());
            check("fired at tick 3", w.advanceTo(300).equals(List.of("a")));
            check("fires only once", w.advanceTo(5_000).isEmpty());
        }
        {
            // due beyond one revolution (8 slots x 100 ms = 800 ms): must wait for its round
            TimingWheel w = new TimingWheel(8, 100, 0);
            w.schedule("far", 1_000);   // tick 10, same slot as tick 2
            w.schedule("near", 200);    // tick 2
            check("same slot, earlier round fires alone", w.advanceTo(200).equals(List.of("near")));
            check("later round does not fire early", w.advanceTo(999).isEmpty());
            check("later round fires at its tick", w.advanceTo(1_000).equals(List.of("far")));
        }
        {
            TimingWheel w = new TimingWheel(4, 10, 1_000);
            w.schedule("x", 1_030);
            w.schedule("y", 1_015);
            w.schedule("z", 1_030);
            w.schedule("past", 500);   // already due: fires on the next tick
            check("cancel existing returns true", w.cancel("z"));
            check("cancel unknown returns false", !w.cancel("nope"));
            check("size after cancel", w.size() == 3);
            List<String> got = w.advanceTo(1_100);
            check("fires in tick order, overdue first, cancelled skipped: " + got,
                  got.equals(List.of("past", "y", "x")));
            check("size zero after firing", w.size() == 0);
        }
        {
            // large: 100k timers spread over 50 revolutions, all fire exactly once, in due-tick order
            TimingWheel w = new TimingWheel(64, 1, 0);
            Random r = new Random(1);
            int n = 100_000;
            long[] due = new long[n];
            for (int i = 0; i < n; i++) { due[i] = 1 + r.nextInt(64 * 50); w.schedule("t" + i, due[i]); }
            int fired = 0;
            boolean ordered = true;
            for (long now = 0; now < 64 * 50 + 37; now += 37) {
                for (String id : w.advanceTo(now)) {
                    long d = due[Integer.parseInt(id.substring(1))];
                    if (d > now || d <= now - 37) ordered = false;
                    fired++;
                }
            }
            check("large: every timer fired exactly once (" + fired + ")", fired == n && w.size() == 0);
            check("large: each timer fired in the advance that crossed its due time", ordered);
        }

        // ---------- Part 2: leases with fencing tokens ----------
        {
            LeaseTable t = new LeaseTable();
            long a = t.tryAcquire("job1@1000", "w1", 0, 30);
            check("first acquire gets a positive token", a > 0);
            check("second worker blocked while lease is live", t.tryAcquire("job1@1000", "w2", 10, 30) == -1);
            check("holder can renew", t.renew("job1@1000", "w1", a, 25, 30));
            check("renewal extended the lease", t.tryAcquire("job1@1000", "w2", 40, 30) == -1);
            long b = t.tryAcquire("job1@1000", "w2", 56, 30);   // lease ran to 55
            check("expired lease can be taken with a higher token", b > a);
            check("old holder cannot renew after takeover", !t.renew("job1@1000", "w1", a, 57, 30));
            check("stale token cannot complete (fencing)", !t.complete("job1@1000", a));
            check("current token completes", t.complete("job1@1000", b));
            check("completed run cannot be acquired again", t.tryAcquire("job1@1000", "w3", 500, 30) == -1);
            check("duplicate complete is rejected", !t.complete("job1@1000", b));
        }
        {
            LeaseTable t = new LeaseTable();
            long a = t.tryAcquire("r", "w1", 0, 10);
            // lease expired but nobody took over: the slow worker's work is still the latest attempt
            check("expired but not taken over: holder may still complete", t.complete("r", a));
            check("unknown key cannot complete", !t.complete("missing", 1));
            long x = t.tryAcquire("k1", "w1", 0, 10);
            long y = t.tryAcquire("k2", "w1", 0, 10);
            check("tokens are unique across keys", x != y && x > 0 && y > 0);
            check("same worker re-acquiring its own live lease is refused", t.tryAcquire("k1", "w1", 5, 10) == -1);
        }

        // ---------- Part 3: misfire policy ----------
        {
            check("on time: nothing missed", Misfire.runsNow(1_000, 1_500, 1_000, Misfire.Policy.FIRE_ALL).isEmpty());
            check("exactly due: one run", Misfire.runsNow(1_000, 2_000, 1_000, Misfire.Policy.FIRE_ALL).equals(List.of(2_000L)));
            check("FIRE_ALL replays every missed slot",
                  Misfire.runsNow(1_000, 4_500, 1_000, Misfire.Policy.FIRE_ALL).equals(List.of(2_000L, 3_000L, 4_000L)));
            check("FIRE_ONCE coalesces to the latest missed slot",
                  Misfire.runsNow(1_000, 4_500, 1_000, Misfire.Policy.FIRE_ONCE).equals(List.of(4_000L)));
            check("SKIP drops missed slots",
                  Misfire.runsNow(1_000, 4_500, 1_000, Misfire.Policy.SKIP).isEmpty());
            check("next slot after a skip is in the future", Misfire.nextAfter(1_000, 4_500, 1_000) == 5_000L);
            check("next slot when exactly on a boundary", Misfire.nextAfter(1_000, 4_000, 1_000) == 5_000L);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures > 0) System.exit(1);
    }
}

/**
 * Single-level hashed timing wheel (Varghese and Lauck; Netty HashedWheelTimer, Kafka's purgatory uses a hierarchical one).
 * Tick k is at time startMs + k * tickMs. A timer due at dueMs fires at the first tick whose time is >= dueMs;
 * if that tick has already passed, it fires at the next tick. advanceTo(now) processes every tick up to now
 * and returns fired ids in tick order, and in insertion order within a tick.
 */
final class TimingWheel {
    private static final class Entry {
        final String id; final long dueTick;
        Entry(String id, long dueTick) { this.id = id; this.dueTick = dueTick; }
    }

    private final List<Entry>[] slots;
    private final long tickMs, startMs;
    private long currentTick = 0;            // last tick processed
    private final Map<String, Entry> live = new HashMap<>();

    @SuppressWarnings("unchecked")
    TimingWheel(int slots, long tickMs, long startMs) {
        this.slots = new List[slots];
        for (int i = 0; i < slots; i++) this.slots[i] = new ArrayList<>();
        this.tickMs = tickMs;
        this.startMs = startMs;
    }

    void schedule(String id, long dueMs) {
        long dueTick = Math.floorDiv(dueMs - startMs + tickMs - 1, tickMs);   // ceil
        if (dueTick <= currentTick) dueTick = currentTick + 1;
        Entry e = new Entry(id, dueTick);
        slots[(int) (dueTick % slots.length)].add(e);
        live.put(id, e);
    }

    boolean cancel(String id) {
        Entry e = live.remove(id);
        if (e == null) return false;
        slots[(int) (e.dueTick % slots.length)].remove(e);
        return true;
    }

    int size() { return live.size(); }

    List<String> advanceTo(long nowMs) {
        List<String> out = new ArrayList<>();
        long target = Math.floorDiv(nowMs - startMs, tickMs);
        while (currentTick < target) {
            currentTick++;
            List<Entry> slot = slots[(int) (currentTick % slots.length)];
            Iterator<Entry> it = slot.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (e.dueTick <= currentTick) {      // otherwise it belongs to a later round
                    it.remove();
                    live.remove(e.id);
                    out.add(e.id);
                }
            }
        }
        return out;
    }
}

/**
 * Lease table for job runs, keyed by run key (e.g. "jobId@scheduledTime").
 * Every successful acquire issues a new, globally increasing fencing token.
 */
final class LeaseTable {
    private static final class Lease {
        String worker; long token; long expiresAt; boolean done;
    }

    private final Map<String, Lease> leases = new HashMap<>();
    private long nextToken = 1;

    /** Returns a new token, or -1 if the run is done or another live lease exists (expiresAt > now). */
    long tryAcquire(String key, String worker, long now, long ttl) {
        Lease l = leases.get(key);
        if (l != null && (l.done || l.expiresAt > now)) return -1;
        if (l == null) { l = new Lease(); leases.put(key, l); }
        l.worker = worker;
        l.token = nextToken++;
        l.expiresAt = now + ttl;
        return l.token;
    }

    /** Extend only if the caller holds the current token, the run is not done, and the lease has not expired. */
    boolean renew(String key, String worker, long token, long now, long ttl) {
        Lease l = leases.get(key);
        if (l == null || l.done || l.token != token || !l.worker.equals(worker) || l.expiresAt <= now) return false;
        l.expiresAt = now + ttl;
        return true;
    }

    /** Accept completion only from the latest token, once. */
    boolean complete(String key, long token) {
        Lease l = leases.get(key);
        if (l == null || l.done || l.token != token) return false;
        l.done = true;
        return true;
    }
}

/** What to run when the scheduler wakes up late (Quartz and Kubernetes CronJob face the same choice). */
final class Misfire {
    enum Policy { FIRE_ALL, FIRE_ONCE, SKIP }

    /** Scheduled slots s = last + k*interval with last < s <= now, filtered by policy. */
    static List<Long> runsNow(long lastScheduled, long now, long interval, Policy p) {
        List<Long> missed = new ArrayList<>();
        for (long s = lastScheduled + interval; s <= now; s += interval) missed.add(s);
        if (missed.isEmpty() || p == Policy.SKIP) return new ArrayList<>();
        if (p == Policy.FIRE_ONCE) return new ArrayList<>(List.of(missed.get(missed.size() - 1)));
        return missed;
    }

    /** First slot strictly after now. */
    static long nextAfter(long lastScheduled, long now, long interval) {
        if (now < lastScheduled) return lastScheduled + interval;
        long k = (now - lastScheduled) / interval + 1;
        return lastScheduled + k * interval;
    }
}
