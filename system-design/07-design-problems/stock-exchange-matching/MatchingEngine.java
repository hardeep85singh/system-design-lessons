import java.util.*;

public class MatchingEngine {
    // ---------- tests ----------
    public static void main(String[] args) {
        int failed = 0;

        // empty book
        failed += check("empty book has no best bid/ask", () -> {
            MatchingEngine e = new MatchingEngine();
            return e.bestBid() == NONE && e.bestAsk() == NONE;
        });
        // resting orders that do not cross
        failed += check("non-crossing orders rest", () -> {
            MatchingEngine e = new MatchingEngine();
            List<Trade> t1 = e.submit(1, Side.BUY, Type.LIMIT, 100, 10);
            List<Trade> t2 = e.submit(2, Side.SELL, Type.LIMIT, 101, 5);
            return t1.isEmpty() && t2.isEmpty()
                    && e.bestBid() == 100 && e.bestAsk() == 101
                    && e.depth(Side.BUY, 100) == 10 && e.depth(Side.SELL, 101) == 5;
        });
        // full fill at the maker's price
        failed += check("fills at resting (maker) price", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.SELL, Type.LIMIT, 100, 10);
            List<Trade> t = e.submit(2, Side.BUY, Type.LIMIT, 105, 10);
            return t.equals(List.of(new Trade(1, 2, 100, 10)))
                    && e.bestAsk() == NONE && e.bestBid() == NONE;
        });
        // partial fill: remainder of taker rests
        failed += check("taker remainder rests", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.SELL, Type.LIMIT, 100, 4);
            List<Trade> t = e.submit(2, Side.BUY, Type.LIMIT, 100, 10);
            return t.equals(List.of(new Trade(1, 2, 100, 4)))
                    && e.bestBid() == 100 && e.depth(Side.BUY, 100) == 6 && e.bestAsk() == NONE;
        });
        // partial fill: remainder of maker stays at the front
        failed += check("partially filled maker keeps time priority", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.BUY, Type.LIMIT, 50, 10);
            e.submit(2, Side.BUY, Type.LIMIT, 50, 10);
            e.submit(3, Side.SELL, Type.LIMIT, 50, 3);
            List<Trade> t = e.submit(4, Side.SELL, Type.LIMIT, 50, 8);
            return t.equals(List.of(new Trade(1, 4, 50, 7), new Trade(2, 4, 50, 1)))
                    && e.depth(Side.BUY, 50) == 9;
        });
        // price-time priority
        failed += check("better price first, then earlier time", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.SELL, Type.LIMIT, 101, 5);
            e.submit(2, Side.SELL, Type.LIMIT, 100, 5);
            e.submit(3, Side.SELL, Type.LIMIT, 100, 5);
            List<Trade> t = e.submit(4, Side.BUY, Type.LIMIT, 101, 12);
            return t.equals(List.of(
                    new Trade(2, 4, 100, 5), new Trade(3, 4, 100, 5), new Trade(1, 4, 101, 2)))
                    && e.depth(Side.SELL, 101) == 3;
        });
        // limit price is respected while sweeping
        failed += check("limit stops the sweep", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.SELL, Type.LIMIT, 100, 5);
            e.submit(2, Side.SELL, Type.LIMIT, 102, 5);
            List<Trade> t = e.submit(3, Side.BUY, Type.LIMIT, 101, 8);
            return t.equals(List.of(new Trade(1, 3, 100, 5)))
                    && e.bestBid() == 101 && e.depth(Side.BUY, 101) == 3 && e.bestAsk() == 102;
        });
        // market order: sweeps, never rests
        failed += check("market order sweeps then drops remainder", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.BUY, Type.LIMIT, 99, 5);
            e.submit(2, Side.BUY, Type.LIMIT, 98, 5);
            List<Trade> t = e.submit(3, Side.SELL, Type.MARKET, 0, 20);
            return t.equals(List.of(
                    new Trade(1, 3, 99, 5), new Trade(2, 3, 98, 5)))
                    && e.bestBid() == NONE && e.bestAsk() == NONE;
        });
        failed += check("market order on empty book does nothing", () -> {
            MatchingEngine e = new MatchingEngine();
            List<Trade> t = e.submit(1, Side.BUY, Type.MARKET, 0, 10);
            return t.isEmpty()
                    && e.bestBid() == NONE && !e.cancel(1);
        });
        // cancel
        failed += check("cancel removes order, second cancel and unknown id fail", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.SELL, Type.LIMIT, 100, 5);
            e.submit(2, Side.SELL, Type.LIMIT, 100, 5);
            boolean c1 = e.cancel(1);
            boolean c2 = e.cancel(1);
            boolean c3 = e.cancel(999);
            List<Trade> t = e.submit(3, Side.BUY, Type.LIMIT, 100, 5);
            return c1 && !c2 && !c3 && t.equals(List.of(new Trade(2, 3, 100, 5))) && e.bestAsk() == NONE;
        });
        failed += check("cannot cancel a fully filled order", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.BUY, Type.LIMIT, 100, 5);
            e.submit(2, Side.SELL, Type.LIMIT, 100, 5);
            return !e.cancel(1) && !e.cancel(2);
        });
        failed += check("empty level is removed from the book", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.BUY, Type.LIMIT, 100, 5);
            e.submit(2, Side.BUY, Type.LIMIT, 99, 5);
            e.cancel(1);
            return e.bestBid() == 99 && e.depth(Side.BUY, 100) == 0;
        });
        // rejects
        failed += check("rejects duplicate id, zero qty, non-positive limit price", () -> {
            MatchingEngine e = new MatchingEngine();
            e.submit(1, Side.BUY, Type.LIMIT, 100, 5);
            boolean dup = throwsIAE(() -> e.submit(1, Side.BUY, Type.LIMIT, 100, 5));
            boolean zero = throwsIAE(() -> e.submit(2, Side.BUY, Type.LIMIT, 100, 0));
            boolean badPx = throwsIAE(() -> e.submit(3, Side.SELL, Type.LIMIT, 0, 5));
            return dup && zero && badPx && e.depth(Side.BUY, 100) == 5;
        });
        // determinism: same input log, same output log (event sourcing / replay)
        failed += check("replaying the same log gives identical trades", () -> {
            long[][] log = new long[2000][];
            long seed = 42;
            for (int i = 0; i < log.length; i++) {
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                long r = seed >>> 33;
                long side = r & 1, px = 95 + (r >> 1) % 11, qty = 1 + (r >> 5) % 20;
                log[i] = new long[]{i + 1, side, px, qty};
            }
            List<Trade> a = replay(log), b = replay(log);
            return !a.isEmpty() && a.equals(b);
        });
        // large: 10,000 asks then one big buy sweeps them all
        failed += check("large sweep fills everything in price order", () -> {
            MatchingEngine e = new MatchingEngine();
            int n = 10_000;
            for (int i = 0; i < n; i++) e.submit(i + 1, Side.SELL, Type.LIMIT, 1000 + (i % 100), 3);
            List<Trade> t = e.submit(n + 1, Side.BUY, Type.LIMIT, 1099, 3L * n);
            long qty = 0;
            boolean nonDecreasing = true;
            for (int i = 0; i < t.size(); i++) {
                qty += t.get(i).qty();
                if (i > 0 && t.get(i).price() < t.get(i - 1).price()) nonDecreasing = false;
            }
            return t.size() == n && qty == 3L * n && nonDecreasing
                    && t.get(0).makerId() == 1 && t.get(1).makerId() == 101
                    && e.bestAsk() == NONE && e.bestBid() == NONE;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static List<Trade> replay(long[][] log) {
        MatchingEngine e = new MatchingEngine();
        List<Trade> out = new ArrayList<>();
        for (long[] m : log) out.addAll(e.submit(m[0], m[1] == 0 ? Side.BUY : Side.SELL, Type.LIMIT, m[2], m[3]));
        return out;
    }

    static boolean throwsIAE(Runnable r) {
        try { r.run(); return false; } catch (IllegalArgumentException ex) { return true; }
    }

    static int check(String name, java.util.function.BooleanSupplier test) {
        boolean ok;
        try { ok = test.getAsBoolean(); }
        catch (RuntimeException ex) { System.out.println("FAIL " + name + ": " + ex); return 1; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    // ---------- types ----------
    enum Side { BUY, SELL }
    enum Type { LIMIT, MARKET }
    record Trade(long makerId, long takerId, long price, long qty) {}
    static final long NONE = -1;

    static final class Order {
        final long id; final Side side; final long price; long remaining;
        Order(long id, Side side, long price, long qty) { this.id = id; this.side = side; this.price = price; this.remaining = qty; }
    }

    // ---------- the engine ----------
    // TODO: choose the book structures. You need, per side, price levels sorted best-first,
    // a FIFO queue inside each level, and a way to find a resting order by id for cancel.

    // Submit an order; returns trades in execution order. Trade price is the resting (maker) order's price.
    // LIMIT: match while the book crosses the limit, then rest the remainder.
    // MARKET: match at any price, then drop the remainder (never rests). price is ignored.
    // Throws IllegalArgumentException for a reused id, qty <= 0, or a LIMIT price <= 0.
    List<Trade> submit(long id, Side side, Type type, long price, long qty) {
        throw new UnsupportedOperationException("submit not written yet");
    }

    // Remove a resting order. Returns false if it is unknown, already filled or already cancelled.
    boolean cancel(long id) {
        throw new UnsupportedOperationException("cancel not written yet");
    }

    long bestBid() { throw new UnsupportedOperationException("bestBid not written yet"); }
    long bestAsk() { throw new UnsupportedOperationException("bestAsk not written yet"); }

    // Total resting quantity at one price on one side (0 if the level does not exist).
    long depth(Side side, long price) {
        throw new UnsupportedOperationException("depth not written yet");
    }
}
