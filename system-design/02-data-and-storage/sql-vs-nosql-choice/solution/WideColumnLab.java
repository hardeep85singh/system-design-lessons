import java.util.*;
import java.util.function.BooleanSupplier;

public class WideColumnLab {
    public static void main(String[] args) {
        int failed = 0;
        failed += run("empty table: get is null, range is empty, 0 partitions", () -> {
            WideColumnTable t = new WideColumnTable();
            return t.get("p", "c") == null && t.range("p", "", "~", 10).isEmpty() && t.partitionCount() == 0;
        });
        failed += run("put then get", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("user1", "2024-01-01", "a");
            return "a".equals(t.get("user1", "2024-01-01")) && t.get("user2", "2024-01-01") == null;
        });
        failed += run("put on the same key is an upsert, not a duplicate", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("p", "c", "v1"); t.put("p", "c", "v2");
            return "v2".equals(t.get("p", "c")) && t.range("p", "", "~", 10).size() == 1;
        });
        failed += run("range is sorted by clustering key whatever the insert order", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("p", "03", "c"); t.put("p", "01", "a"); t.put("p", "02", "b");
            return t.range("p", "", "~", 10).equals(List.of("a", "b", "c"));
        });
        failed += run("range bounds are [from, to) and limit caps the result", () -> {
            WideColumnTable t = new WideColumnTable();
            for (int i = 0; i < 10; i++) t.put("p", String.format("%02d", i), "v" + i);
            return t.range("p", "03", "06", 10).equals(List.of("v3", "v4", "v5"))
                && t.range("p", "03", "99", 2).equals(List.of("v3", "v4"))
                && t.range("p", "05", "05", 10).isEmpty();
        });
        failed += run("range never crosses into another partition", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("a", "1", "a1"); t.put("b", "1", "b1"); t.put("b", "2", "b2");
            return t.range("a", "", "~", 10).equals(List.of("a1"));
        });
        failed += run("delete removes the row; empty partition disappears", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("p", "1", "x"); t.put("q", "1", "y");
            boolean first = t.delete("p", "1");
            boolean again = t.delete("p", "1");
            return first && !again && t.get("p", "1") == null && t.partitionCount() == 1;
        });
        failed += run("query by value without the key scans every partition", () -> {
            WideColumnTable t = new WideColumnTable();
            t.put("u1", "a", "red"); t.put("u2", "b", "blue"); t.put("u3", "c", "red"); t.put("u3", "d", "green");
            List<String> hits = t.scanWhereValueEquals("red");
            return hits.equals(List.of("u1/a", "u3/c")) && t.lastScanPartitionsTouched() == 3;
        });
        failed += run("OrderStore: by customer, sorted by order id", () -> {
            OrderStore s = new OrderStore();
            s.placeOrder("alice", "o3", "NEW"); s.placeOrder("alice", "o1", "NEW"); s.placeOrder("bob", "o2", "NEW");
            return s.byCustomer("alice").equals(List.of("o1", "o3")) && s.byCustomer("carol").isEmpty();
        });
        failed += run("OrderStore: status change moves the row between status partitions", () -> {
            OrderStore s = new OrderStore();
            s.placeOrder("alice", "o1", "NEW"); s.placeOrder("bob", "o2", "NEW");
            boolean ok = s.updateStatus("o1", "SHIPPED");
            return ok && s.byStatus("NEW").equals(List.of("o2")) && s.byStatus("SHIPPED").equals(List.of("o1"))
                && s.byCustomer("alice").equals(List.of("o1"));
        });
        failed += run("OrderStore: updating an unknown order returns false and changes nothing", () -> {
            OrderStore s = new OrderStore();
            s.placeOrder("alice", "o1", "NEW");
            return !s.updateStatus("nope", "SHIPPED") && s.byStatus("SHIPPED").isEmpty();
        });
        failed += run("OrderStore: placing the same order twice does not duplicate it", () -> {
            OrderStore s = new OrderStore();
            s.placeOrder("alice", "o1", "NEW"); s.placeOrder("alice", "o1", "NEW");
            return s.byCustomer("alice").equals(List.of("o1")) && s.byStatus("NEW").equals(List.of("o1"));
        });
        failed += run("OrderStore: same status twice is a no-op", () -> {
            OrderStore s = new OrderStore();
            s.placeOrder("alice", "o1", "NEW");
            return s.updateStatus("o1", "NEW") && s.byStatus("NEW").equals(List.of("o1"));
        });
        failed += run("large: 100,000 rows in 1,000 partitions", () -> {
            WideColumnTable t = new WideColumnTable();
            for (int i = 0; i < 100_000; i++) t.put("p" + (i % 1000), String.format("%06d", i), (i == 77_777) ? "needle" : "v");
            List<String> r = t.range("p7", "", "~", 1000);
            List<String> hits = t.scanWhereValueEquals("needle");
            return r.size() == 100 && t.partitionCount() == 1000 && hits.equals(List.of("p777/077777"))
                && t.lastScanPartitionsTouched() == 1000;
        });
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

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

// A toy wide-column table (Cassandra / Bigtable shape): partition key picks the partition,
// rows inside a partition are kept sorted by clustering key.
class WideColumnTable {
    private final Map<String, TreeMap<String, String>> partitions = new HashMap<>();
    private int lastScan = 0;

    void put(String pk, String ck, String value) {
        partitions.computeIfAbsent(pk, k -> new TreeMap<>()).put(ck, value);
    }

    String get(String pk, String ck) {
        TreeMap<String, String> p = partitions.get(pk);
        return p == null ? null : p.get(ck);
    }

    // Values with fromCk <= ck < toCk in ascending ck order, at most limit of them.
    List<String> range(String pk, String fromCk, String toCk, int limit) {
        List<String> out = new ArrayList<>();
        TreeMap<String, String> p = partitions.get(pk);
        if (p == null || fromCk.compareTo(toCk) >= 0) return out;
        for (String v : p.subMap(fromCk, true, toCk, false).values()) {
            if (out.size() >= limit) break;
            out.add(v);
        }
        return out;
    }

    // Return true if a row was removed. Drop the partition when it becomes empty.
    boolean delete(String pk, String ck) {
        TreeMap<String, String> p = partitions.get(pk);
        if (p == null || p.remove(ck) == null) return false;
        if (p.isEmpty()) partitions.remove(pk);
        return true;
    }

    int partitionCount() {
        return partitions.size();
    }

    // No key given: visit every partition. Return "pk/ck" of matching rows, sorted.
    // Record how many partitions were visited for lastScanPartitionsTouched().
    List<String> scanWhereValueEquals(String value) {
        List<String> out = new ArrayList<>();
        lastScan = 0;
        for (Map.Entry<String, TreeMap<String, String>> p : partitions.entrySet()) {
            lastScan++;
            for (Map.Entry<String, String> row : p.getValue().entrySet())
                if (row.getValue().equals(value)) out.add(p.getKey() + "/" + row.getKey());
        }
        Collections.sort(out);
        return out;
    }

    int lastScanPartitionsTouched() { return lastScan; }

    // Given: the clustering keys of one partition, ascending.
    List<String> clusteringKeys(String pk) {
        TreeMap<String, String> p = partitions.get(pk);
        return p == null ? new ArrayList<>() : new ArrayList<>(p.keySet());
    }
}

// Query-first design: one table per query, kept in sync on every write.
//   orders_by_customer: pk = customer, ck = orderId, value = status
//   orders_by_status:   pk = status,   ck = orderId, value = customer
// plus a lookup orderId -> customer so updates know where the row lives.
class OrderStore {
    private final WideColumnTable byCustomer = new WideColumnTable();
    private final WideColumnTable byStatus = new WideColumnTable();
    private final Map<String, String> customerOf = new HashMap<>();

    // Write both copies. Placing an existing orderId again replaces it (no duplicates).
    void placeOrder(String customer, String orderId, String status) {
        String prevCustomer = customerOf.get(orderId);
        if (prevCustomer != null) {            // re-placing: remove the old copies first
            byStatus.delete(byCustomer.get(prevCustomer, orderId), orderId);
            byCustomer.delete(prevCustomer, orderId);
        }
        customerOf.put(orderId, customer);
        byCustomer.put(customer, orderId, status);
        byStatus.put(status, orderId, customer);
    }

    // Move the order to newStatus in both tables. False if the order is unknown.
    boolean updateStatus(String orderId, String newStatus) {
        String customer = customerOf.get(orderId);
        if (customer == null) return false;
        String old = byCustomer.get(customer, orderId);
        byStatus.delete(old, orderId);
        byStatus.put(newStatus, orderId, customer);
        byCustomer.put(customer, orderId, newStatus);
        return true;
    }

    List<String> byCustomer(String customer) {
        return keys(byCustomer, customer);
    }

    List<String> byStatus(String status) {
        return keys(byStatus, status);
    }

    // Helper: the clustering keys (order ids) of one partition, in order.
    private static List<String> keys(WideColumnTable t, String pk) {
        return t.clusteringKeys(pk);
    }
}
