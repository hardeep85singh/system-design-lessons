import java.util.*;

public class FeedService {
    // ---- Instagram-style 64-bit id: 41 bits ms since custom epoch | 13 bits shard | 10 bits seq ----
    static long makeId(long msSinceEpoch, int shard, int seq) {
        if (msSinceEpoch < 0 || msSinceEpoch >= (1L << 41)) throw new IllegalArgumentException("time");
        if (shard < 0 || shard >= (1 << 13)) throw new IllegalArgumentException("shard");
        if (seq < 0 || seq >= (1 << 10)) throw new IllegalArgumentException("seq");
        return (msSinceEpoch << 23) | ((long) shard << 10) | seq;
    }
    static long timeOf(long id) { return id >>> 23; }
    static int shardOf(long id) { return (int) ((id >>> 10) & 0x1FFF); }

    // ---- Hybrid fan-out feed ----
    record Post(long id, String author) {}

    final int celebrityThreshold, inboxCap;
    final Map<String, Set<String>> followers = new HashMap<>(), following = new HashMap<>();
    final Map<String, List<Post>> outbox = new HashMap<>();      // author -> own posts, newest last
    final Map<String, TreeMap<Long, Post>> inbox = new HashMap<>(); // reader -> pushed posts
    long inboxWrites = 0;

    FeedService(int celebrityThreshold, int inboxCap) {
        this.celebrityThreshold = celebrityThreshold;
        this.inboxCap = inboxCap;
    }

    void follow(String a, String b) {
        if (a.equals(b)) return;
        followers.computeIfAbsent(b, k -> new HashSet<>()).add(a);
        following.computeIfAbsent(a, k -> new HashSet<>()).add(b);
    }

    void unfollow(String a, String b) {
        Set<String> f = followers.get(b); if (f != null) f.remove(a);
        Set<String> g = following.get(a); if (g != null) g.remove(b);
        // inbox entries are not purged here; the read path filters them (lazy cleanup)
    }

    boolean isCelebrity(String u) { return followers.getOrDefault(u, Set.of()).size() >= celebrityThreshold; }

    void post(String author, long id) {
        Post p = new Post(id, author);
        outbox.computeIfAbsent(author, k -> new ArrayList<>()).add(p);
        if (isCelebrity(author)) return;                         // pull at read time instead
        for (String f : followers.getOrDefault(author, Set.of())) {
            TreeMap<Long, Post> box = inbox.computeIfAbsent(f, k -> new TreeMap<>());
            box.put(id, p);
            inboxWrites++;
            if (box.size() > inboxCap) box.pollFirstEntry();     // keep newest inboxCap
        }
    }

    // Newest first by id (ids are time-ordered). Inbox (pushed) merged with
    // celebrity outboxes (pulled); deduped; unfollowed authors filtered.
    List<Long> feed(String user, int limit) {
        Set<String> follows = following.getOrDefault(user, Set.of());
        TreeMap<Long, Post> merged = new TreeMap<>(Comparator.reverseOrder());
        for (Post p : inbox.getOrDefault(user, new TreeMap<>()).values())
            if (follows.contains(p.author())) merged.put(p.id(), p);
        for (String a : follows) {
            if (!isCelebrity(a)) continue;
            List<Post> ob = outbox.getOrDefault(a, List.of());
            for (int i = ob.size() - 1, taken = 0; i >= 0 && taken < limit; i--, taken++) merged.put(ob.get(i).id(), ob.get(i));
        }
        List<Long> out = new ArrayList<>();
        for (Long id : merged.keySet()) { if (out.size() >= limit) break; out.add(id); }
        return out;
    }

    public static void main(String[] args) {
        int failed = 0;
        long id = makeId(1_000_000L, 4321, 7);
        failed += check("id round trip", timeOf(id) == 1_000_000L && shardOf(id) == 4321 && (id & 1023) == 7);
        failed += check("ids sort by time first", makeId(5, 8191, 1023) < makeId(6, 0, 0));
        failed += check("positive for the first 2^40 ms", makeId((1L << 40) - 1, 8191, 1023) > 0);
        failed += check("sign bit used after 2^40 ms (~34.8 years)", makeId(1L << 40, 0, 0) < 0);
        boolean threw = false;
        try { makeId(0, 8192, 0); } catch (IllegalArgumentException e) { threw = true; }
        failed += check("shard overflow rejected", threw);

        FeedService s = new FeedService(3, 100);
        failed += check("empty feed", s.feed("nobody", 10).isEmpty());

        s.follow("ann", "bob");
        s.post("bob", 10);
        s.post("bob", 20);
        failed += check("push path newest first", s.feed("ann", 10).equals(List.of(20L, 10L)) && s.inboxWrites == 2);

        for (String f : List.of("ann", "u1", "u2")) s.follow(f, "star");  // star has 3 followers
        long before = s.inboxWrites;
        s.post("star", 15);
        failed += check("celebrity post: no fan-out writes", s.inboxWrites == before);
        failed += check("celebrity pulled and merged", s.feed("ann", 10).equals(List.of(20L, 15L, 10L)));
        failed += check("limit", s.feed("ann", 2).equals(List.of(20L, 15L)));

        // Crosses threshold later: older pushed copy + pulled copy must dedupe.
        FeedService t = new FeedService(2, 100);
        t.follow("r1", "riser");
        t.post("riser", 1);
        t.follow("r2", "riser");          // now a celebrity
        t.post("riser", 2);
        failed += check("dedupe across push and pull", t.feed("r1", 10).equals(List.of(2L, 1L)));
        failed += check("late follower sees pulled posts", t.feed("r2", 10).equals(List.of(2L, 1L)));

        s.unfollow("ann", "bob");
        failed += check("unfollow filters inbox lazily", s.feed("ann", 10).equals(List.of(15L)));
        s.follow("ann", "ann");
        failed += check("self-follow ignored", !s.following.get("ann").contains("ann"));

        FeedService cap = new FeedService(1000, 3);
        cap.follow("x", "y");
        for (long i = 1; i <= 5; i++) cap.post("y", i);
        failed += check("inbox capped to newest", cap.feed("x", 10).equals(List.of(5L, 4L, 3L)));

        // Large: random graph, compare with pull-everything brute force.
        FeedService big = new FeedService(40, 10_000);
        Random r = new Random(11);
        int users = 500;
        for (int i = 0; i < 6000; i++) {
            int a = r.nextInt(users), b = r.nextDouble() < 0.3 ? r.nextInt(5) : r.nextInt(users);
            big.follow("u" + a, "u" + b);
        }
        Map<String, List<Long>> posts = new HashMap<>();
        long nextId = 1;
        for (int i = 0; i < 5000; i++) {
            String au = "u" + (r.nextDouble() < 0.3 ? r.nextInt(5) : r.nextInt(users));
            big.post(au, nextId);
            posts.computeIfAbsent(au, k -> new ArrayList<>()).add(nextId++);
        }
        boolean ok = true;
        for (int u = 0; u < users && ok; u++) {
            TreeSet<Long> want = new TreeSet<>(Comparator.reverseOrder());
            for (String f : big.following.getOrDefault("u" + u, Set.of())) want.addAll(posts.getOrDefault(f, List.of()));
            List<Long> w = new ArrayList<>(want).subList(0, Math.min(30, want.size()));
            ok = big.feed("u" + u, 30).equals(w);
        }
        failed += check("large matches brute force", ok);
        failed += check("celebrities saved fan-out writes", big.inboxWrites < 5000L * 12);
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
