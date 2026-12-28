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
     * Rooms of one type are interchangeable, so count them; do not assign room numbers.
     * Nights are [checkIn, checkOut): the checkout day is free for the next guest.
     * Capacity per night = total + floor(total * overbookPercent / 100).
     */
    static final class Inventory {
        Inventory(Map<String, Integer> totalRooms, int overbookPercent) {
            // TODO
        }

        int capacity(String type) { return 0; /* TODO */ }

        int reserved(String type, int day) { return -1; /* TODO */ }

        /** Starts at 0 for a night never touched; +1 on every change to that night. */
        long version(String type, int day) { return -1; /* TODO */ }

        /** CONFIRMED, SOLD_OUT, INVALID, or CONFLICT (id reused for a different request or after cancel).
         *  All nights or none. Same id + same request = idempotent retry. */
        String reserve(String id, String type, int checkIn, int checkOut) {
            return "TODO";
        }

        /** Frees every night of the stay. False if unknown or already cancelled. */
        boolean cancel(String id) {
            return false; // TODO
        }

        /** Optimistic concurrency on one night: succeed only if the version still matches and a room is left. */
        boolean tryReserveNight(String type, int day, long expectedVersion) {
            return false; // TODO
        }
    }
}
