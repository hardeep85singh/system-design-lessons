import java.util.*;
import java.util.function.BooleanSupplier;

public class InvertedIndexLab {
    static int failures = 0;

    static void test(String name, BooleanSupplier t) {
        boolean ok;
        try { ok = t.getAsBoolean(); }
        catch (RuntimeException e) { ok = false; name += " (threw " + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    static InvertedIndex sample() {
        InvertedIndex ix = new InvertedIndex();
        ix.add(1, "Apache Lucene: a search library");
        ix.add(2, "Elasticsearch is built on Lucene");
        ix.add(4, "Solr is built on Apache Lucene");
        ix.add(7, "Redis search module");
        return ix;
    }

    static List<Integer> ids(List<InvertedIndex.Hit> hits) {
        List<Integer> out = new ArrayList<>();
        for (InvertedIndex.Hit h : hits) out.add(h.docId());
        return out;
    }

    public static void main(String[] args) {
        test("tokenize: lowercase, split on non-alphanumerics, drop stopwords", () ->
            InvertedIndex.tokenize("Hello, World! The quick-brown fox of 2026")
                .equals(List.of("hello", "world", "quick", "brown", "fox", "2026"))
            && InvertedIndex.tokenize("  ...  ").isEmpty());
        test("empty index: AND and ranked search return nothing", () -> {
            InvertedIndex ix = new InvertedIndex();
            return ix.and("lucene").isEmpty() && ix.search("lucene", 5).isEmpty();
        });
        test("AND query intersects postings (docIds with gaps)", () -> {
            InvertedIndex ix = sample();
            return ix.and("apache lucene").equals(List.of(1, 4))
                && ix.and("Lucene BUILT").equals(List.of(2, 4))
                && ix.and("search").equals(List.of(1, 7));
        });
        test("AND with an unknown term, an empty query, or only stopwords is empty", () -> {
            InvertedIndex ix = sample();
            return ix.and("lucene kafka").isEmpty() && ix.and("").isEmpty() && ix.and("the of").isEmpty();
        });
        test("repeated query terms do not change the AND result", () ->
            sample().and("lucene lucene apache").equals(List.of(1, 4)));
        test("docIds must strictly increase (like Lucene's internal ids)", () -> {
            InvertedIndex ix = sample();
            try { ix.add(7, "dup"); return false; } catch (IllegalArgumentException e) { /* expected */ }
            try { ix.add(3, "late"); return false; } catch (IllegalArgumentException e) { return true; }
        });
        test("term frequency is counted per document", () -> {
            InvertedIndex ix = new InvertedIndex();
            ix.add(1, "fox fox fox dog");
            return ix.termFreq("fox", 1) == 3 && ix.termFreq("dog", 1) == 1 && ix.termFreq("cat", 1) == 0
                && ix.docFreq("fox") == 1 && ix.docFreq("cat") == 0;
        });
        test("deleted docs vanish from AND and search (tombstone, postings untouched)", () -> {
            InvertedIndex ix = sample();
            ix.delete(4);
            return ix.and("apache lucene").equals(List.of(1)) && !ids(ix.search("solr lucene", 10)).contains(4)
                && ix.docFreq("solr") == 1; // like Lucene, stats keep counting it until a merge
        });
        test("BM25 score matches the formula (k1 = 1.2, b = 0.75)", () -> {
            InvertedIndex ix = new InvertedIndex();
            ix.add(1, "fox fox fox dog");
            ix.add(2, "fox dog cat bird mouse horse cow");
            ix.add(3, "cat dog");
            List<InvertedIndex.Hit> h = ix.search("fox", 10);
            // N = 3, df = 2, avgdl = 13/3; doc 1: tf = 3, dl = 4
            double idf = Math.log(1 + (3 - 2 + 0.5) / (2 + 0.5));
            double want = idf * 3 * 2.2 / (3 + 1.2 * (1 - 0.75 + 0.75 * 4 / (13.0 / 3)));
            return ids(h).equals(List.of(1, 2)) && Math.abs(h.get(0).score() - want) < 1e-9;
        });
        test("rare terms outweigh common ones; shorter docs win on equal tf", () -> {
            InvertedIndex ix = new InvertedIndex();
            ix.add(1, "fox fox fox dog");
            ix.add(2, "fox dog cat bird mouse horse cow");
            ix.add(3, "cat dog");
            return ids(ix.search("dog bird", 10)).equals(List.of(2, 3, 1));
        });
        test("ties break by smaller docId; topK caps the result", () -> {
            InvertedIndex ix = new InvertedIndex();
            ix.add(5, "kafka log");
            ix.add(6, "kafka log");
            ix.add(9, "raft log");
            return ids(ix.search("kafka", 10)).equals(List.of(5, 6))
                && ids(ix.search("log", 2)).equals(List.of(5, 6))
                && ix.search("log", 0).isEmpty();
        });
        test("large: 200,000 docs, AND of three terms equals brute force", () -> {
            InvertedIndex ix = new InvertedIndex();
            for (int i = 0; i < 200_000; i++) {
                StringBuilder sb = new StringBuilder("doc");
                if (i % 3 == 0) sb.append(" t3");
                if (i % 5 == 0) sb.append(" t5");
                if (i % 7 == 0) sb.append(" t7");
                ix.add(i, sb.toString());
            }
            List<Integer> want = new ArrayList<>();
            for (int i = 0; i < 200_000; i += 105) want.add(i);
            // docs with both t5 and t7 score highest; those without t3 are shorter, so they beat doc 0
            List<InvertedIndex.Hit> top = ix.search("t7 t5", 3);
            return ix.and("t7 t3 t5").equals(want) && ix.and("doc t7").size() == 28_572
                && ids(top).equals(List.of(35, 70, 140));
        });

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

class InvertedIndex {
    record Posting(int docId, int tf) {}
    record Hit(int docId, double score) {}

    static final Set<String> STOPWORDS = Set.of("a", "an", "the", "and", "or", "of", "to", "in", "is", "on");
    static final double K1 = 1.2, B = 0.75;

    private final Map<String, List<Posting>> postings = new HashMap<>(); // term -> postings sorted by docId
    private final Map<Integer, Integer> docLen = new HashMap<>();
    private final Set<Integer> deleted = new HashSet<>();
    private long totalLen = 0;
    private int lastId = Integer.MIN_VALUE;

    /** Lowercase, split on anything that is not a-z or 0-9, drop empty tokens and STOPWORDS. */
    static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"))
            if (!t.isEmpty() && !STOPWORDS.contains(t)) out.add(t);
        return out;
    }

    /** Index a document. docId must be greater than every earlier docId, else IllegalArgumentException. */
    void add(int docId, String text) {
        if (docId <= lastId) throw new IllegalArgumentException("docIds must increase");
        lastId = docId;
        List<String> toks = tokenize(text);
        Map<String, Integer> tf = new LinkedHashMap<>();
        for (String t : toks) tf.merge(t, 1, Integer::sum);
        for (Map.Entry<String, Integer> e : tf.entrySet())
            postings.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(new Posting(docId, e.getValue()));
        docLen.put(docId, toks.size());
        totalLen += toks.size();
    }

    /** Tombstone: hide the doc from results. Postings and statistics are left as they are (Lucene does the same until a merge). */
    void delete(int docId) {
        deleted.add(docId);
    }

    int docFreq(String term) {
        List<Posting> p = postings.get(term);
        return p == null ? 0 : p.size();
    }

    int termFreq(String term, int docId) {
        List<Posting> p = postings.get(term);
        if (p == null) return 0;
        int lo = 0, hi = p.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int d = p.get(mid).docId();
            if (d == docId) return p.get(mid).tf();
            if (d < docId) lo = mid + 1; else hi = mid - 1;
        }
        return 0;
    }

    /** Docs (ascending ids, not deleted) containing every query term. Empty query -> empty list. */
    List<Integer> and(String query) {
        Set<String> terms = new LinkedHashSet<>(tokenize(query));
        if (terms.isEmpty()) return new ArrayList<>();
        List<List<Posting>> lists = new ArrayList<>();
        for (String t : terms) {
            List<Posting> p = postings.get(t);
            if (p == null) return new ArrayList<>();
            lists.add(p);
        }
        lists.sort(Comparator.comparingInt(List::size));
        List<Integer> acc = new ArrayList<>();
        for (Posting p : lists.get(0)) acc.add(p.docId());
        for (int l = 1; l < lists.size() && !acc.isEmpty(); l++) {
            List<Posting> other = lists.get(l);
            List<Integer> next = new ArrayList<>();
            int i = 0, j = 0;
            while (i < acc.size() && j < other.size()) {
                int a = acc.get(i), b = other.get(j).docId();
                if (a == b) { next.add(a); i++; j++; }
                else if (a < b) i++;
                else j++;
            }
            acc = next;
        }
        acc.removeIf(deleted::contains);
        return acc;
    }

    /**
     * OR query ranked by BM25, top k, score descending then docId ascending. Deleted docs are skipped.
     * N = number of docs ever added, avgdl = totalLen / N, idf = ln(1 + (N - df + 0.5) / (df + 0.5)),
     * term score = idf * tf * (K1 + 1) / (tf + K1 * (1 - B + B * dl / avgdl)). Repeated query terms count once.
     */
    List<Hit> search(String query, int k) {
        Map<Integer, Double> scores = new HashMap<>();
        int n = docLen.size();
        if (n == 0 || k <= 0) return new ArrayList<>();
        double avgdl = (double) totalLen / n;
        for (String t : new LinkedHashSet<>(tokenize(query))) {
            List<Posting> p = postings.get(t);
            if (p == null) continue;
            double idf = Math.log(1 + (n - p.size() + 0.5) / (p.size() + 0.5));
            for (Posting post : p) {
                if (deleted.contains(post.docId())) continue;
                double dl = docLen.get(post.docId());
                double s = idf * post.tf() * (K1 + 1) / (post.tf() + K1 * (1 - B + B * dl / avgdl));
                scores.merge(post.docId(), s, Double::sum);
            }
        }
        List<Hit> hits = new ArrayList<>();
        for (Map.Entry<Integer, Double> e : scores.entrySet()) hits.add(new Hit(e.getKey(), e.getValue()));
        hits.sort((x, y) -> x.score() != y.score() ? Double.compare(y.score(), x.score()) : Integer.compare(x.docId(), y.docId()));
        return hits.size() > k ? new ArrayList<>(hits.subList(0, k)) : hits;
    }
}
