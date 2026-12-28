import java.util.*;
import java.util.function.Predicate;

public class NotificationLab {
    public static void main(String[] args) {
        int failed = 0;

        Dispatcher d = new Dispatcher(3, 1000, 5000, 3, 100);
        failed += check("empty deliverDue", d.deliverDue(0, k -> true), List.of());

        d = new Dispatcher(3, 1000, 5000, 3, 100);
        failed += check("submit queued", d.submit("k1", "alice", "push", 0), "QUEUED");
        failed += check("deliver once", d.deliverDue(0, k -> true), List.of("k1"));
        failed += check("nothing left", d.deliverDue(10, k -> true), List.of());

        failed += check("duplicate inside TTL", d.submit("k1", "alice", "push", 4999), "DUPLICATE");
        failed += check("same key after TTL", d.submit("k1", "alice", "push", 5000), "QUEUED");

        d = new Dispatcher(3, 1000, 5000, 3, 100);
        d.setOptOut("bob", "sms");
        failed += check("opted out channel", d.submit("b1", "bob", "sms", 0), "OPTED_OUT");
        failed += check("other channel still allowed", d.submit("b2", "bob", "push", 0), "QUEUED");

        d = new Dispatcher(3, 1000, 5000, 3, 100);
        d.submit("a1", "alice", "push", 0);
        d.submit("a2", "alice", "push", 1);
        d.submit("a3", "alice", "push", 2);
        failed += check("4th in window is limited", d.submit("a4", "alice", "push", 3), "RATE_LIMITED");
        failed += check("limit is per channel", d.submit("a5", "alice", "email", 4), "QUEUED");
        failed += check("limit is per user", d.submit("c1", "carol", "push", 5), "QUEUED");
        failed += check("new window resets, limited key not remembered", d.submit("a4", "alice", "push", 1000), "QUEUED");

        d = new Dispatcher(3, 1000, 5000, 3, 100);
        d.submit("r1", "alice", "push", 0);
        int[] calls = {0};
        Predicate<String> failTwice = k -> ++calls[0] > 2;
        failed += check("attempt 1 fails", d.deliverDue(0, failTwice), List.of());
        failed += check("not due before backoff", d.deliverDue(99, failTwice), List.of());
        failed += check("attempt 2 at t=100 fails", d.deliverDue(100, failTwice), List.of());
        failed += check("backoff doubles (due at 300)", d.deliverDue(299, failTwice), List.of());
        failed += check("attempt 3 succeeds", d.deliverDue(300, failTwice), List.of("r1"));
        failed += check("no dead letters", d.deadLetters(), List.of());
        failed += check("provider called 3 times", String.valueOf(calls[0]), "3");

        d = new Dispatcher(3, 1000, 5000, 3, 100);
        d.submit("x1", "alice", "push", 0);
        d.deliverDue(0, k -> false);
        d.deliverDue(100, k -> false);
        d.deliverDue(300, k -> false);
        failed += check("dead letter after max attempts", d.deadLetters(), List.of("x1"));
        failed += check("dead letter is not retried", d.deliverDue(100000, k -> true), List.of());

        d = new Dispatcher(10, 1000, 5000, 3, 100);
        d.submit("a", "u1", "push", 0);
        d.submit("b", "u2", "push", 0);
        failed += check("only b succeeds first", d.deliverDue(0, k -> !k.equals("a")), List.of("b"));
        d.submit("c", "u3", "push", 50);
        d.submit("e", "u4", "push", 500);
        failed += check("due order is by time then arrival", d.deliverDue(100, k -> true), List.of("c", "a"));
        failed += check("future item waits", d.deliverDue(499, k -> true), List.of());

        d = new Dispatcher(1, 1000, 1_000_000, 3, 100);
        int n = 10_000;
        for (int i = 0; i < n; i++) d.submit("big" + i, "user" + i, "push", i % 1000);
        failed += check("large: all delivered", String.valueOf(d.deliverDue(1000, k -> true).size()), String.valueOf(n));
        int dups = 0;
        for (int i = 0; i < n; i++) if (d.submit("big" + i, "user" + i, "push", 2000).equals("DUPLICATE")) dups++;
        failed += check("large: all resubmits are duplicates", String.valueOf(dups), String.valueOf(n));

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, Object got, Object want) {
        boolean ok = Objects.equals(String.valueOf(got), String.valueOf(want));
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : " got " + got + " want " + want));
        return ok ? 0 : 1;
    }
}

class Dispatcher {
    private static final class Job {
        final String key; final long seq; int attempts; long nextAt;
        Job(String key, long seq, long nextAt) { this.key = key; this.seq = seq; this.nextAt = nextAt; }
    }

    private final int maxPerWindow; private final long windowMs, dedupTtlMs, baseBackoffMs; private final int maxAttempts;
    private final Map<String, Long> seenAt = new HashMap<>();           // idempotency key -> first accepted time
    private final Set<String> optOut = new HashSet<>();                 // "user|channel"
    private final Map<String, long[]> windows = new HashMap<>();        // "user|channel" -> {windowIndex, count}
    private final PriorityQueue<Job> queue = new PriorityQueue<>(
        Comparator.comparingLong((Job j) -> j.nextAt).thenComparingLong(j -> j.seq));
    private final List<String> dead = new ArrayList<>();
    private long seq = 0;

    Dispatcher(int maxPerWindow, long windowMs, long dedupTtlMs, int maxAttempts, long baseBackoffMs) {
        this.maxPerWindow = maxPerWindow; this.windowMs = windowMs; this.dedupTtlMs = dedupTtlMs;
        this.maxAttempts = maxAttempts; this.baseBackoffMs = baseBackoffMs;
    }

    void setOptOut(String user, String channel) { optOut.add(user + "|" + channel); }

    String submit(String key, String user, String channel, long now) {
        Long first = seenAt.get(key);
        if (first != null && now - first < dedupTtlMs) return "DUPLICATE";
        String uc = user + "|" + channel;
        if (optOut.contains(uc)) return "OPTED_OUT";
        long w = now / windowMs;
        long[] win = windows.computeIfAbsent(uc, x -> new long[]{w, 0});
        if (win[0] != w) { win[0] = w; win[1] = 0; }
        if (win[1] >= maxPerWindow) return "RATE_LIMITED";
        win[1]++;
        seenAt.put(key, now);
        queue.add(new Job(key, seq++, now));
        return "QUEUED";
    }

    List<String> deliverDue(long now, Predicate<String> provider) {
        List<Job> due = new ArrayList<>();
        while (!queue.isEmpty() && queue.peek().nextAt <= now) due.add(queue.poll());
        List<String> delivered = new ArrayList<>();
        for (Job j : due) {
            j.attempts++;
            if (provider.test(j.key)) { delivered.add(j.key); continue; }
            if (j.attempts >= maxAttempts) { dead.add(j.key); continue; }
            j.nextAt = now + baseBackoffMs * (1L << (j.attempts - 1));
            queue.add(j);
        }
        return delivered;
    }

    List<String> deadLetters() { return new ArrayList<>(dead); }
}
