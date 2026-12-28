import java.util.*;

public class CacheLab {
    public static void main(String[] args) {
        int failed = 0;
        failed += t("lru: empty get returns null", () -> new LruCache<String, Integer>(2).get("x") == null);
        failed += t("lru: capacity 0 stores nothing", () -> {
            LruCache<String, Integer> c = new LruCache<>(0);
            c.put("a", 1);
            return c.get("a") == null && c.size() == 0;
        });
        failed += t("lru: evicts least recently used", () -> {
            LruCache<String, Integer> c = new LruCache<>(2);
            c.put("a", 1); c.put("b", 2); c.put("c", 3);
            return c.get("a") == null && c.get("b") == 2 && c.get("c") == 3 && c.evicted().equals(List.of("a"));
        });
        failed += t("lru: get refreshes recency", () -> {
            LruCache<String, Integer> c = new LruCache<>(2);
            c.put("a", 1); c.put("b", 2); c.get("a"); c.put("c", 3);
            return c.get("b") == null && c.get("a") == 1 && c.evicted().equals(List.of("b"));
        });
        failed += t("lru: duplicate put updates value, no eviction", () -> {
            LruCache<String, Integer> c = new LruCache<>(2);
            c.put("a", 1); c.put("b", 2); c.put("a", 10); c.put("c", 3);
            return c.get("a") == 10 && c.get("b") == null && c.size() == 2 && c.evicted().equals(List.of("b"));
        });
        failed += t("lru: a one-off scan flushes the hot key (known weakness)", () -> {
            LruCache<String, Integer> c = new LruCache<>(3);
            c.put("hot", 0);
            for (int i = 0; i < 5; i++) c.get("hot");
            for (int i = 0; i < 3; i++) c.put("scan" + i, i);
            return c.get("hot") == null;
        });
        failed += t("lru: large run keeps exactly the last capacity keys", () -> {
            LruCache<Integer, Integer> c = new LruCache<>(1000);
            for (int i = 0; i < 200_000; i++) c.put(i, i);
            for (int i = 199_000; i < 200_000; i++) if (c.get(i) == null || c.get(i) != i) return false;
            return c.get(198_999) == null && c.size() == 1000 && c.evicted().size() == 199_000;
        });
        failed += t("lfu: empty and capacity 0", () -> {
            LfuCache<String, Integer> c = new LfuCache<>(0);
            c.put("a", 1);
            return c.get("a") == null && new LfuCache<String, Integer>(3).get("z") == null;
        });
        failed += t("lfu: evicts lowest frequency", () -> {
            LfuCache<String, Integer> c = new LfuCache<>(2);
            c.put("a", 1); c.put("b", 2); c.get("a"); c.put("c", 3);
            return c.get("b") == null && c.get("a") == 1 && c.get("c") == 3 && c.evicted().equals(List.of("b"));
        });
        failed += t("lfu: tie on frequency evicts least recently used", () -> {
            LfuCache<String, Integer> c = new LfuCache<>(2);
            c.put("a", 1); c.put("b", 2); c.get("b"); c.get("a"); c.put("c", 3);
            return c.evicted().equals(List.of("b")) && c.get("a") == 1;
        });
        failed += t("lfu: duplicate put updates value and counts as a use", () -> {
            LfuCache<String, Integer> c = new LfuCache<>(2);
            c.put("a", 1); c.put("b", 2); c.put("a", 9); c.put("c", 3);
            return c.get("a") == 9 && c.get("b") == null && c.frequency("a") == 3;
        });
        failed += t("lfu: hot key survives a one-off scan", () -> {
            LfuCache<String, Integer> c = new LfuCache<>(3);
            c.put("hot", 0);
            for (int i = 0; i < 5; i++) c.get("hot");
            for (int i = 0; i < 100; i++) c.put("scan" + i, i);
            return c.get("hot") == 0 && c.size() == 3;
        });
        failed += t("lfu: large run with a hot set", () -> {
            LfuCache<Integer, Integer> c = new LfuCache<>(100);
            for (int h = 0; h < 50; h++) { c.put(-h - 1, h); c.get(-h - 1); c.get(-h - 1); }
            for (int i = 0; i < 100_000; i++) c.put(i, i);
            for (int h = 0; h < 50; h++) if (c.get(-h - 1) == null) return false;
            return c.size() == 100 && c.get(99_999) != null;
        });
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Case { boolean run(); }

    static int t(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

// LRU in O(1): hash map for lookup + doubly linked list for recency order.
// Build the list yourself; do not use LinkedHashMap's access-order mode.
class LruCache<K, V> {
    private final int capacity;
    private final List<K> evicted = new ArrayList<>();

    LruCache(int capacity) { this.capacity = capacity; }

    // Return the value or null; a hit makes the key most recently used.
    V get(K key) { throw new UnsupportedOperationException("TODO"); }

    // Insert or update. Updating an existing key never evicts. When full, evict the least
    // recently used key and append it to evicted(). Capacity 0 stores nothing.
    void put(K key, V val) { throw new UnsupportedOperationException("TODO"); }

    int size() { throw new UnsupportedOperationException("TODO"); }
    List<K> evicted() { return evicted; }
}

// LFU in O(1): key -> value, key -> frequency, frequency -> keys in recency order, plus minFreq.
// A get or a put on an existing key counts as one use. A new key starts at frequency 1.
// Evict the lowest frequency; break ties by evicting the least recently used key in that bucket.
class LfuCache<K, V> {
    private final int capacity;
    private final List<K> evicted = new ArrayList<>();

    LfuCache(int capacity) { this.capacity = capacity; }

    V get(K key) { throw new UnsupportedOperationException("TODO"); }
    void put(K key, V val) { throw new UnsupportedOperationException("TODO"); }
    int frequency(K key) { throw new UnsupportedOperationException("TODO"); }
    int size() { throw new UnsupportedOperationException("TODO"); }
    List<K> evicted() { return evicted; }
}
