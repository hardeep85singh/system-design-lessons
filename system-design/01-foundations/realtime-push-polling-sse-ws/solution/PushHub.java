import java.util.*;
import java.util.function.BooleanSupplier;

public class PushHub {
    public static void main(String[] args) {
        int failed = 0;
        // ---- ReplayLog: resume after reconnect (what SSE Last-Event-ID needs on the server) ----
        failed += run("replay: fresh log, since(0) is empty, not null", () -> {
            ReplayLog log = new ReplayLog(3);
            List<Event> r = log.since(0);
            return r != null && r.isEmpty();
        });
        failed += run("replay: ids start at 1 and increase by 1", () -> {
            ReplayLog log = new ReplayLog(3);
            return log.append("a") == 1 && log.append("b") == 2 && log.latestId() == 2;
        });
        failed += run("replay: resume returns only missed events, in order", () -> {
            ReplayLog log = new ReplayLog(5);
            for (String s : List.of("a", "b", "c", "d")) log.append(s);
            List<Event> r = log.since(2);
            return ids(r).equals(List.of(3L, 4L)) && data(r).equals(List.of("c", "d"));
        });
        failed += run("replay: up-to-date client gets an empty list", () -> {
            ReplayLog log = new ReplayLog(5);
            log.append("a"); log.append("b");
            return log.since(2).isEmpty();
        });
        failed += run("replay: evicted gap returns null (client must resync)", () -> {
            ReplayLog log = new ReplayLog(3);
            for (int i = 0; i < 5; i++) log.append("e" + (i + 1)); // keeps 3,4,5
            return log.since(1) == null && ids(log.since(2)).equals(List.of(3L, 4L, 5L));
        });
        failed += run("replay: id from the future or negative returns null", () -> {
            ReplayLog log = new ReplayLog(3);
            log.append("a");
            return log.since(99) == null && log.since(-1) == null;
        });
        failed += run("replay: duplicate payloads keep distinct ids", () -> {
            ReplayLog log = new ReplayLog(4);
            log.append("same"); log.append("same"); log.append("same");
            return ids(log.since(0)).equals(List.of(1L, 2L, 3L));
        });
        failed += run("replay: large stream keeps exactly the last capacity events", () -> {
            ReplayLog log = new ReplayLog(1000);
            for (int i = 0; i < 100_000; i++) log.append("x");
            List<Event> r = log.since(99_000);
            return r != null && r.size() == 1000 && r.get(0).id() == 99_001 && r.get(999).id() == 100_000
                && log.since(98_999) == null;
        });
        // ---- Gateway: fan-out with bounded per-connection outboxes ----
        failed += run("fanout: only connected subscribers of the topic receive", () -> {
            Gateway g = new Gateway(10);
            g.connect("a"); g.connect("b"); g.connect("c");
            g.subscribe("a", "t"); g.subscribe("b", "t"); g.subscribe("c", "other");
            int n = g.publish("t", "hello");
            return n == 2 && g.drain("a").equals(List.of("hello")) && g.drain("b").equals(List.of("hello"))
                && g.drain("c").isEmpty();
        });
        failed += run("fanout: duplicate subscribe does not double-deliver", () -> {
            Gateway g = new Gateway(10);
            g.connect("a"); g.subscribe("a", "t"); g.subscribe("a", "t");
            return g.publish("t", "m") == 1 && g.drain("a").equals(List.of("m"));
        });
        failed += run("fanout: topic with no subscribers delivers to 0", () -> {
            Gateway g = new Gateway(10);
            g.connect("a");
            return g.publish("nobody", "m") == 0;
        });
        failed += run("fanout: drain returns messages in publish order and empties the outbox", () -> {
            Gateway g = new Gateway(10);
            g.connect("a"); g.subscribe("a", "t");
            g.publish("t", "1"); g.publish("t", "2"); g.publish("t", "3");
            return g.drain("a").equals(List.of("1", "2", "3")) && g.drain("a").isEmpty();
        });
        failed += run("fanout: slow consumer is cut off, fast one unaffected", () -> {
            Gateway g = new Gateway(2);
            g.connect("fast"); g.connect("slow");
            g.subscribe("fast", "t"); g.subscribe("slow", "t");
            int n1 = g.publish("t", "m1"); g.drain("fast");
            int n2 = g.publish("t", "m2"); g.drain("fast");
            int n3 = g.publish("t", "m3"); // slow already holds 2 -> disconnected
            int n4 = g.publish("t", "m4");
            return n1 == 2 && n2 == 2 && n3 == 1 && n4 == 1 && !g.isConnected("slow")
                && g.isConnected("fast") && g.drain("slow").isEmpty()
                && g.drain("fast").equals(List.of("m3", "m4"));
        });
        failed += run("fanout: subscribe before connect is rejected", () -> {
            Gateway g = new Gateway(2);
            try { g.subscribe("ghost", "t"); return false; } catch (IllegalStateException e) { return true; }
        });
        failed += run("fanout: disconnect removes all subscriptions", () -> {
            Gateway g = new Gateway(5);
            g.connect("a"); g.subscribe("a", "t1"); g.subscribe("a", "t2");
            g.disconnect("a");
            return g.publish("t1", "x") == 0 && g.publish("t2", "x") == 0 && !g.isConnected("a");
        });
        failed += run("fanout: 20,000 subscribers on one topic", () -> {
            Gateway g = new Gateway(4);
            for (int i = 0; i < 20_000; i++) { g.connect("c" + i); g.subscribe("c" + i, "big"); }
            return g.publish("big", "m") == 20_000 && g.drain("c19999").equals(List.of("m"));
        });
        // ---- Reconnect backoff: avoid the thundering herd ----
        failed += run("backoff: ceiling doubles then caps", () ->
            Backoff.ceiling(0, 100, 10_000) == 100 && Backoff.ceiling(1, 100, 10_000) == 200
            && Backoff.ceiling(3, 100, 10_000) == 800 && Backoff.ceiling(10, 100, 10_000) == 10_000);
        failed += run("backoff: huge attempt does not overflow", () ->
            Backoff.ceiling(70, 100, 10_000) == 10_000 && Backoff.ceiling(62, 100, 10_000) == 10_000);
        failed += run("backoff: full jitter is u * ceiling, in [0, ceiling)", () ->
            Backoff.fullJitter(3, 100, 10_000, 0.0) == 0 && Backoff.fullJitter(3, 100, 10_000, 0.5) == 400
            && Backoff.fullJitter(3, 100, 10_000, 0.999) < 800);
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static List<Long> ids(List<Event> es) { List<Long> r = new ArrayList<>(); for (Event e : es) r.add(e.id()); return r; }
    static List<String> data(List<Event> es) { List<String> r = new ArrayList<>(); for (Event e : es) r.add(e.data()); return r; }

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

record Event(long id, String data) {}

// Keeps the last `capacity` events of one stream so a reconnecting client can resume.
class ReplayLog {
    private final int capacity;
    private final ArrayDeque<Event> buf = new ArrayDeque<>();
    private long latest = 0;

    ReplayLog(int capacity) { this.capacity = capacity; }

    long latestId() { return latest; }

    // Assign the next id (1, 2, 3...), store the event, evict the oldest beyond capacity.
    long append(String data) {
        latest++;
        buf.addLast(new Event(latest, data));
        if (buf.size() > capacity) buf.removeFirst();
        return latest;
    }

    // Events with id > lastEventId, oldest first.
    // Empty list if the client is up to date. null if the client cannot be served
    // from the buffer: the next id it needs was evicted, or lastEventId is negative or in the future.
    List<Event> since(long lastEventId) {
        if (lastEventId < 0 || lastEventId > latest) return null;
        if (lastEventId == latest) return new ArrayList<>();
        long oldest = buf.isEmpty() ? latest + 1 : buf.peekFirst().id();
        if (lastEventId + 1 < oldest) return null;
        List<Event> out = new ArrayList<>();
        for (Event e : buf) if (e.id() > lastEventId) out.add(e);
        return out;
    }
}

// One gateway process: connections, topic subscriptions, bounded outbox per connection.
class Gateway {
    private final int outboxLimit;
    private final Map<String, ArrayDeque<String>> outbox = new HashMap<>();
    private final Map<String, Set<String>> subscribers = new HashMap<>();

    Gateway(int outboxLimit) { this.outboxLimit = outboxLimit; }

    void connect(String client) {
        outbox.putIfAbsent(client, new ArrayDeque<>());
    }

    boolean isConnected(String client) {
        return outbox.containsKey(client);
    }

    // Throw IllegalStateException if the client is not connected. Subscribing twice is a no-op.
    void subscribe(String client, String topic) {
        if (!outbox.containsKey(client)) throw new IllegalStateException("not connected: " + client);
        subscribers.computeIfAbsent(topic, k -> new LinkedHashSet<>()).add(client);
    }

    // Queue msg on every subscriber's outbox. A subscriber whose outbox already holds
    // outboxLimit messages is a slow consumer: disconnect it instead of queueing.
    // Return how many outboxes received the message.
    int publish(String topic, String msg) {
        Set<String> subs = subscribers.get(topic);
        if (subs == null) return 0;
        int delivered = 0;
        for (String c : new ArrayList<>(subs)) {
            ArrayDeque<String> q = outbox.get(c);
            if (q == null) { subs.remove(c); continue; }
            if (q.size() >= outboxLimit) { disconnect(c); continue; }
            q.addLast(msg);
            delivered++;
        }
        return delivered;
    }

    // Simulates the socket writer: hand back everything queued, oldest first, and clear it.
    List<String> drain(String client) {
        ArrayDeque<String> q = outbox.get(client);
        if (q == null) return new ArrayList<>();
        List<String> out = new ArrayList<>(q);
        q.clear();
        return out;
    }

    // Drop the connection, its queued messages and all its subscriptions.
    void disconnect(String client) {
        outbox.remove(client);
        for (Set<String> s : subscribers.values()) s.remove(client);
    }
}

class Backoff {
    // min(cap, base * 2^attempt) without overflow.
    static long ceiling(int attempt, long base, long cap) {
        if (attempt >= 62) return cap;
        long v = base << attempt;
        if (v <= 0 || (v >> attempt) != base || v > cap) return cap;
        return v;
    }

    // "Full jitter": a uniform pick in [0, ceiling). u is an injected random in [0, 1).
    static long fullJitter(int attempt, long base, long cap, double u) {
        return (long) Math.floor(u * ceiling(attempt, base, cap));
    }
}
