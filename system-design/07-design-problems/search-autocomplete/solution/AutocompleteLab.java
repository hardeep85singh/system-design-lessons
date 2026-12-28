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
    private static final class Node {
        final Map<Character, Node> kids = new HashMap<>();
        String word;                       // set if a term ends here
        List<String> top = new ArrayList<>(); // cached best K terms in this subtree
    }

    private final int K;
    private final Node root = new Node();
    private final Map<String, Long> counts = new HashMap<>();
    private final Comparator<String> BEST = (a, b) -> {
        int c = Long.compare(counts.getOrDefault(b, 0L), counts.getOrDefault(a, 0L));
        return c != 0 ? c : a.compareTo(b);
    };

    TopKTrie(int K) { this.K = K; }

    long count(String term) { return counts.getOrDefault(term.toLowerCase(), 0L); }

    void add(String term, long delta) {
        String w = term.toLowerCase();
        counts.merge(w, delta, Long::sum);
        List<Node> path = path(w, true);
        path.get(path.size() - 1).word = w;
        // Counts only grow, so a term can only enter or move up; other cached entries stay valid.
        for (Node n : path) {
            n.top.remove(w);
            n.top.add(w);
            n.top.sort(BEST);
            if (n.top.size() > K) n.top.remove(n.top.size() - 1);
        }
    }

    void remove(String term) {
        String w = term.toLowerCase();
        if (!counts.containsKey(w)) return;
        List<Node> path = path(w, false);
        if (path == null) return;
        counts.remove(w);
        path.get(path.size() - 1).word = null;
        // A term left the top lists, so the replacement may come from below the cut: rebuild bottom-up.
        for (int i = path.size() - 1; i >= 0; i--) {
            Node n = path.get(i);
            List<String> cand = new ArrayList<>();
            if (n.word != null) cand.add(n.word);
            for (Node k : n.kids.values()) cand.addAll(k.top);
            cand.sort(BEST);
            n.top = new ArrayList<>(cand.subList(0, Math.min(K, cand.size())));
        }
    }

    List<String> suggest(String prefix, int k) {
        Node n = root;
        for (char ch : prefix.toLowerCase().toCharArray()) {
            n = n.kids.get(ch);
            if (n == null) return List.of();
        }
        return new ArrayList<>(n.top.subList(0, Math.min(k, n.top.size())));
    }

    private List<Node> path(String w, boolean create) {
        List<Node> path = new ArrayList<>();
        Node n = root;
        path.add(n);
        for (char ch : w.toCharArray()) {
            Node next = n.kids.get(ch);
            if (next == null) {
                if (!create) return null;
                next = new Node();
                n.kids.put(ch, next);
            }
            n = next;
            path.add(n);
        }
        return path;
    }
}
