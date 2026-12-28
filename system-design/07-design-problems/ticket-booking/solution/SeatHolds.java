import java.util.*;

public class SeatHolds {
    public static void main(String[] args) {
        int failed = 0;

        // 1. basic hold, then the seat shows HELD
        SeatMap m = new SeatMap(seats("A", 4), 600_000, 4);
        failed += check("hold returns its id", "h1".equals(m.hold("h1", "alice", List.of("A1", "A2"), 0)));
        failed += check("held seat state", m.state("A1", 1).equals("HELD") && m.state("A3", 1).equals("AVAILABLE"));

        // 2. no double booking: an overlapping hold fails as a whole
        failed += check("overlap rejected", m.hold("h2", "bob", List.of("A2", "A3"), 10) == null);
        failed += check("all-or-nothing: A3 still free", m.state("A3", 10).equals("AVAILABLE"));

        // 3. idempotent retry of the same hold request
        failed += check("retry same holdId returns it", "h1".equals(m.hold("h1", "alice", List.of("A1", "A2"), 20)));
        failed += check("holdId reused for other seats rejected", m.hold("h1", "alice", List.of("A3"), 20) == null);

        // 4. confirm inside the window sells; confirm is idempotent
        failed += check("confirm in time", m.confirm("h1", 599_999));
        failed += check("confirm twice is fine", m.confirm("h1", 700_000));
        failed += check("sold seats never expire", m.state("A1", 10_000_000).equals("SOLD"));

        // 5. expiry: a hold at exactly expiresAt is gone, seats return, late confirm fails
        SeatMap e = new SeatMap(seats("B", 3), 1_000, 6);
        e.hold("x", "carol", List.of("B1", "B2"), 5_000);
        failed += check("still held just before expiry", e.state("B1", 5_999).equals("HELD"));
        failed += check("free at expiresAt", e.state("B1", 6_000).equals("AVAILABLE") && e.available(6_000) == 3);
        failed += check("someone else takes expired seat", "y".equals(e.hold("y", "dave", List.of("B1"), 6_000)));
        failed += check("late confirm of expired hold fails", !e.confirm("x", 6_001));
        failed += check("late confirm did not steal B1", e.state("B1", 6_001).equals("HELD"));
        failed += check("B2 free after failed confirm", e.state("B2", 6_001).equals("AVAILABLE"));

        // 6. input edge cases
        SeatMap v = new SeatMap(seats("C", 3), 1_000, 6);
        failed += check("empty seat list rejected", v.hold("a", "u", List.of(), 0) == null);
        failed += check("duplicate seat in request rejected", v.hold("b", "u", List.of("C1", "C1"), 0) == null);
        failed += check("unknown seat rejected", v.hold("c", "u", List.of("Z9"), 0) == null);
        failed += check("unknown hold cannot confirm", !v.confirm("nope", 0));
        failed += check("nothing was held by bad requests", v.available(0) == 3);

        // 7. per-user limit counts only live holds
        SeatMap p = new SeatMap(seats("D", 10), 1_000, 4);
        failed += check("first 3 within limit", p.hold("p1", "eve", List.of("D1", "D2", "D3"), 0) != null);
        failed += check("2 more would exceed 4", p.hold("p2", "eve", List.of("D4", "D5"), 10) == null);
        failed += check("1 more is fine", p.hold("p3", "eve", List.of("D4"), 10) != null);
        failed += check("after expiry the limit resets", p.hold("p4", "eve", List.of("D5", "D6", "D7", "D8"), 2_000) != null);

        // 8. release frees seats; release of a sold hold is refused
        failed += check("release live hold", p.release("p4", 2_001) && p.state("D5", 2_001).equals("AVAILABLE"));
        p.hold("p5", "frank", List.of("D9"), 2_002);
        p.confirm("p5", 2_003);
        failed += check("cannot release sold", !p.release("p5", 2_004) && p.state("D9", 2_004).equals("SOLD"));

        // 9. large: 10,000 seats, 2,500 users x 4 seats, then a wave after expiry
        SeatMap big = new SeatMap(seats("E", 10_000), 60_000, 4);
        int ok = 0;
        for (int u = 0; u < 2_500; u++) {
            List<String> want = new ArrayList<>();
            for (int k = 1; k <= 4; k++) want.add("E" + (u * 4 + k));
            if (big.hold("H" + u, "user" + u, want, u) != null) ok++;
        }
        failed += check("large: all 2,500 holds succeed", ok == 2_500 && big.available(3_000) == 0);
        int losers = 0;
        for (int u = 0; u < 1_000; u++) if (big.hold("L" + u, "late" + u, List.of("E" + (u + 1)), 3_000) == null) losers++;
        failed += check("large: contenders all lose while held", losers == 1_000);
        for (int u = 0; u < 2_500; u += 2) big.confirm("H" + u, 30_000);
        failed += check("large: unconfirmed half returns after TTL", big.available(70_000) == 5_000);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static List<String> seats(String row, int n) {
        List<String> s = new ArrayList<>();
        for (int i = 1; i <= n; i++) s.add(row + i);
        return s;
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    /**
     * Seat holds as leases. One instance owns one event's seats (single writer per event).
     * A hold covers several seats, all or nothing, and lives until now >= expiresAt unless confirmed.
     * Expiry is lazy: nothing sweeps; every read compares the hold's expiry with the injected time.
     */
    static final class SeatMap {
        private static final class Hold {
            final String id, user;
            final List<String> seats;
            final long expiresAt;
            boolean confirmed;
            Hold(String id, String user, List<String> seats, long expiresAt) {
                this.id = id; this.user = user; this.seats = seats; this.expiresAt = expiresAt;
            }
            boolean live(long now) { return confirmed || now < expiresAt; }
        }

        private final long ttlMs;
        private final int maxSeatsPerUser;
        private final Map<String, String> owner = new HashMap<>(); // seat -> holdId (null = never held)
        private final Map<String, Hold> holds = new HashMap<>();

        SeatMap(Collection<String> seats, long ttlMs, int maxSeatsPerUser) {
            for (String s : seats) owner.put(s, null);
            this.ttlMs = ttlMs;
            this.maxSeatsPerUser = maxSeatsPerUser;
        }

        /** Returns holdId on success, null if any seat is unavailable or the request is invalid. */
        String hold(String holdId, String user, List<String> seats, long now) {
            Hold prev = holds.get(holdId);
            if (prev != null) { // retry of the same request is idempotent; reuse for anything else is not
                boolean same = prev.user.equals(user) && prev.seats.equals(seats) && prev.live(now);
                return same ? holdId : null;
            }
            if (seats.isEmpty() || new HashSet<>(seats).size() != seats.size()) return null;
            for (String s : seats) {
                if (!owner.containsKey(s)) return null;
                if (!state(s, now).equals("AVAILABLE")) return null; // check every seat before taking any
            }
            if (liveSeatsOf(user, now) + seats.size() > maxSeatsPerUser) return null;
            Hold h = new Hold(holdId, user, List.copyOf(seats), now + ttlMs);
            holds.put(holdId, h);
            for (String s : seats) owner.put(s, holdId); // overwrites any expired owner
            return holdId;
        }

        /** Sell the held seats. True if sold now or already sold; false if unknown or expired. */
        boolean confirm(String holdId, long now) {
            Hold h = holds.get(holdId);
            if (h == null) return false;
            if (h.confirmed) return true;
            if (now >= h.expiresAt) { releaseSeats(h); return false; }
            h.confirmed = true;
            return true;
        }

        /** Give the seats back early. Sold seats cannot be released here (that is a refund flow). */
        boolean release(String holdId, long now) {
            Hold h = holds.get(holdId);
            if (h == null || h.confirmed || !h.live(now)) return false;
            releaseSeats(h);
            holds.remove(holdId);
            return true;
        }

        String state(String seat, long now) {
            String id = owner.get(seat);
            if (id == null) return "AVAILABLE";
            Hold h = holds.get(id);
            if (h == null) return "AVAILABLE";
            if (h.confirmed) return "SOLD";
            return now < h.expiresAt ? "HELD" : "AVAILABLE";
        }

        int available(long now) {
            int n = 0;
            for (String s : owner.keySet()) if (state(s, now).equals("AVAILABLE")) n++;
            return n;
        }

        private int liveSeatsOf(String user, long now) {
            int n = 0;
            for (Hold h : holds.values()) if (h.user.equals(user) && !h.confirmed && h.live(now)) n += h.seats.size();
            return n;
        }

        // Only clear seats that still point at this hold: a newer hold may own them now.
        private void releaseSeats(Hold h) {
            for (String s : h.seats) if (h.id.equals(owner.get(s))) owner.put(s, null);
        }
    }
}
