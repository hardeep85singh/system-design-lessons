import java.util.*;

public class AutocompleteLab {
    public static void main(String[] args) {
        int failed = 0;

        TopKTrie t = new TopKTrie(3);
        failed += check("empty trie", t.suggest("a", 3), List.of());

        t.add("car", 40); t.add("cat", 50); t.add("cap", 30); t.add("dog", 45);
        failed += check("top by count", t.suggest("ca", 3), List.of("cat", "car", "cap"));
        failed += check("k below K", t.suggest("ca", 2), List.of("cat", "car"));
        failed += check("empty prefix is global top", t.suggest("", 3), List.of("cat", "dog", "car"));
        failed += check("unknown prefix", t.suggest("x", 3), List.of());
        failed += check("full word as prefix", t.suggest("dog", 3), List.of("dog"));

        t.add("cart", 10);
        failed += check("word that prefixes another", t.suggest("car", 3), List.of("car", "cart"));
        t.add("cart", 35);
        failed += check("repeated adds accumulate", t.count("cart"), 45L);
        failed += check("increment moves term up", t.suggest("car", 3), List.of("cart", "car"));
        failed += check("increment enters cached top", t.suggest("ca", 3), List.of("cat", "cart", "car"));

        t.add("cab", 45);
        failed += check("tie broken alphabetically", t.suggest("ca", 3), List.of("cat", "cab", "cart"));

        t.remove("cat");
        failed += check("remove refills from below the cut", t.suggest("ca", 3), List.of("cab", "cart", "car"));
        failed += check("removed term count is 0", t.count("cat"), 0L);
        t.remove("zebra");
        failed += check("remove unknown is a no-op", t.suggest("", 3), List.of("cab", "cart", "dog"));

        t.add("Cup", 100);
        failed += check("case-insensitive", t.suggest("CU", 3), List.of("cup"));

        TopKTrie big = new TopKTrie(10);
        Map<String, Long> truth = new HashMap<>();
        Random r = new Random(7);
        for (int i = 0; i < 20_000; i++) {
            StringBuilder sb = new StringBuilder();
            int len = 1 + r.nextInt(6);
            for (int j = 0; j < len; j++) sb.append((char) ('a' + r.nextInt(4)));
            long c = 1 + r.nextInt(1000);
            big.add(sb.toString(), c);
            truth.merge(sb.toString(), c, Long::sum);
        }
        big.remove("ab"); truth.remove("ab");
        big.remove("cd"); truth.remove("cd");
        boolean allOk = true;
        for (String p : List.of("", "a", "ab", "abc", "dd", "cdc", "bbbb")) {
            List<String> want = truth.entrySet().stream().filter(e -> e.getKey().startsWith(p))
                .sorted((x, y) -> x.getValue().equals(y.getValue()) ? x.getKey().compareTo(y.getKey()) : Long.compare(y.getValue(), x.getValue()))
                .limit(10).map(Map.Entry::getKey).toList();
            if (!want.equals(big.suggest(p, 10))) { allOk = false; System.out.println("  mismatch for prefix '" + p + "'"); }
        }
        failed += check("large: matches brute force", allOk, true);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, Object got, Object want) {
        boolean ok = Objects.equals(String.valueOf(got), String.valueOf(want));
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : " got " + got + " want " + want));
        return ok ? 0 : 1;
    }
}

class TopKTrie {
    // Suggested: a trie node with children, the term ending here (if any), and a cached list of the
    // best K terms in its subtree; plus a global term -> count map. Order: count desc, then term asc.
    // Lowercase every term and prefix.

    TopKTrie(int K) {
        // TODO
    }

    long count(String term) {
        // TODO
        return -1;
    }

    // Add delta to the term's count, then refresh the cached top-K of every node on its path.
    void add(String term, long delta) {
        // TODO
    }

    // Delete the term (blocklist). The cached lists on its path must be rebuilt, because a term that
    // was below the cut may now belong in a top-K.
    void remove(String term) {
        // TODO
    }

    // First k (k <= K) entries of the cached list at the prefix node; empty if the prefix is absent.
    List<String> suggest(String prefix, int k) {
        // TODO
        return new ArrayList<>();
    }
}
