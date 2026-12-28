import java.util.*;

public class HotelInventory {
    public static void main(String[] args) {
        int failed = 0;

        // 10 KING rooms, 2 SUITE rooms, 10% overbooking -> KING capacity 11, SUITE capacity 2 (floor(0.2) = 0 extra)
        Inventory inv = new Inventory(Map.of("KING", 10, "SUITE", 2), 10);
        failed += check("capacity with overbooking", inv.capacity("KING") == 11 && inv.capacity("SUITE") == 2);

        // basic multi-night stay: nights 100, 101, 102 (checkout day 103 not counted)
        failed += check("reserve 3 nights", inv.reserve("r1", "KING", 100, 103).equals("CONFIRMED"));
        failed += check("nights counted", inv.reserved("KING", 100) == 1 && inv.reserved("KING", 102) == 1);
        failed += check("checkout day not counted", inv.reserved("KING", 103) == 0);

        // idempotency: same id + same request is a retry; same id + different request is a conflict
        failed += check("retry returns CONFIRMED", inv.reserve("r1", "KING", 100, 103).equals("CONFIRMED"));
        failed += check("retry does not double count", inv.reserved("KING", 101) == 1);
        failed += check("reused id with other dates", inv.reserve("r1", "KING", 200, 201).equals("CONFLICT"));

        // invalid input
        failed += check("checkout before checkin", inv.reserve("bad1", "KING", 105, 105).equals("INVALID"));
        failed += check("unknown room type", inv.reserve("bad2", "PENTHOUSE", 1, 2).equals("INVALID"));
        failed += check("invalid requests reserve nothing", inv.reserved("KING", 105) == 0);

        // overbooking limit: SUITE has exactly 2, and a 3rd fails
        failed += check("suite 1", inv.reserve("s1", "SUITE", 50, 52).equals("CONFIRMED"));
        failed += check("suite 2", inv.reserve("s2", "SUITE", 51, 53).equals("CONFIRMED"));
        failed += check("suite full on night 51", inv.reserve("s3", "SUITE", 51, 52).equals("SOLD_OUT"));
        failed += check("back-to-back stay uses the freed night", inv.reserve("s4", "SUITE", 52, 54).equals("CONFIRMED"));

        // all-or-nothing across nights: night 53 is full, so a 50..54 stay changes nothing
        inv.reserve("s5", "SUITE", 53, 54);
        failed += check("one full night blocks the stay", inv.reserve("s6", "SUITE", 49, 54).equals("SOLD_OUT"));
        failed += check("no partial increments", inv.reserved("SUITE", 49) == 0 && inv.reserved("SUITE", 50) == 1);

        // cancel frees every night; second cancel is a no-op
        failed += check("cancel", inv.cancel("s2"));
        failed += check("nights freed", inv.reserved("SUITE", 51) == 1 && inv.reserved("SUITE", 52) == 1);
        failed += check("cancel twice", !inv.cancel("s2"));
        failed += check("cancel unknown", !inv.cancel("nope"));
        failed += check("after cancel the id is still taken", inv.reserve("s2", "SUITE", 51, 53).equals("CONFLICT"));

        // KING fills to 11 (10% overbooking), the 12th fails
        int ok = 0;
        for (int i = 0; i < 12; i++) if (inv.reserve("k" + i, "KING", 300, 301).equals("CONFIRMED")) ok++;
        failed += check("overbook to 11, not 12", ok == 11 && inv.reserved("KING", 300) == 11);

        // optimistic concurrency on one night: two clients read the same version
        Inventory o = new Inventory(Map.of("TWIN", 1), 0);
        long v1 = o.version("TWIN", 7);
        long v2 = o.version("TWIN", 7);
        failed += check("first CAS wins", o.tryReserveNight("TWIN", 7, v1));
        failed += check("second CAS with stale version loses", !o.tryReserveNight("TWIN", 7, v2));
        failed += check("version advanced", o.version("TWIN", 7) == v1 + 1);
        long v3 = o.version("TWIN", 7);
        failed += check("fresh version but no room left", !o.tryReserveNight("TWIN", 7, v3) && o.reserved("TWIN", 7) == 1);

        // large: 100 rooms, 0% overbooking, 2,000 one-week stays over a year
        Inventory big = new Inventory(Map.of("STD", 100), 0);
        int confirmed = 0;
        for (int i = 0; i < 2_000; i++) {
            int in = (i * 37) % 358;
            if (big.reserve("b" + i, "STD", in, in + 7).equals("CONFIRMED")) confirmed++;
        }
        int maxNight = 0;
        for (int d = 0; d < 366; d++) maxNight = Math.max(maxNight, big.reserved("STD", d));
        failed += check("large: never above capacity", maxNight <= 100);
        failed += check("large: all fit (about 38 per night on average)", confirmed == 2_000);
        for (int i = 0; i < 2_000; i += 2) big.cancel("b" + i);
        int total = 0;
        for (int d = 0; d < 366; d++) total += big.reserved("STD", d);
        failed += check("large: half cancelled leaves 7,000 room-nights", total == 7_000);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    /**
     * Room-type inventory per night, like room_type_inventory(hotel, type, date, total, reserved, version).
     * Rooms of one type are interchangeable, so we count; we do not assign room numbers.
     * Nights are [checkIn, checkOut): the checkout day is free for the next guest.
     */
    static final class Inventory {
        private record Key(String type, int day) {}
        private record Res(String type, int in, int out) {}

        private final Map<String, Integer> capacity = new HashMap<>();
        private final Map<Key, Integer> reserved = new HashMap<>();
        private final Map<Key, Long> version = new HashMap<>();
        private final Map<String, Res> reservations = new HashMap<>();
        private final Set<String> cancelled = new HashSet<>();

        Inventory(Map<String, Integer> totalRooms, int overbookPercent) {
            for (var e : totalRooms.entrySet())
                capacity.put(e.getKey(), e.getValue() + e.getValue() * overbookPercent / 100); // floor
        }

        int capacity(String type) { return capacity.getOrDefault(type, 0); }

        int reserved(String type, int day) { return reserved.getOrDefault(new Key(type, day), 0); }

        long version(String type, int day) { return version.getOrDefault(new Key(type, day), 0L); }

        /** CONFIRMED, SOLD_OUT, INVALID, or CONFLICT (id reused for a different request). */
        String reserve(String id, String type, int checkIn, int checkOut) {
            Res want = new Res(type, checkIn, checkOut);
            Res prev = reservations.get(id);
            if (prev != null) return prev.equals(want) && !cancelled.contains(id) ? "CONFIRMED" : "CONFLICT";
            if (!capacity.containsKey(type) || checkOut <= checkIn) return "INVALID";
            // Check every night first: like one transaction doing a conditional update per row,
            // rolling back if any row reports 0 rows affected.
            for (int d = checkIn; d < checkOut; d++)
                if (reserved(type, d) + 1 > capacity(type)) return "SOLD_OUT";
            for (int d = checkIn; d < checkOut; d++) bump(new Key(type, d), +1);
            reservations.put(id, want);
            return "CONFIRMED";
        }

        boolean cancel(String id) {
            Res r = reservations.get(id);
            if (r == null || !cancelled.add(id)) return false;
            for (int d = r.in(); d < r.out(); d++) bump(new Key(r.type(), d), -1);
            return true; // the id stays recorded, so a late retry cannot resurrect the booking
        }

        /** Optimistic concurrency: UPDATE ... SET reserved=reserved+1, version=version+1
         *  WHERE key=? AND version=? AND reserved+1 <= capacity */
        boolean tryReserveNight(String type, int day, long expectedVersion) {
            Key k = new Key(type, day);
            if (version(type, day) != expectedVersion) return false;
            if (reserved(type, day) + 1 > capacity(type)) return false;
            bump(k, +1);
            return true;
        }

        private void bump(Key k, int delta) {
            reserved.merge(k, delta, Integer::sum);
            version.merge(k, 1L, Long::sum);
        }
    }
}
