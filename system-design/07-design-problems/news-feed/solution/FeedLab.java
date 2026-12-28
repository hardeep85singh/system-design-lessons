import java.util.*;

public class FeedLab {
    public static void main(String[] args) {
        int failed = 0;

        FeedService f = new FeedService(3, 100);
        failed += check("empty feed", f.feed("nobody", 10), List.of());

        f.follow("bob", "alice");
        f.post("alice", 1, 10);
        f.post("alice", 2, 20);
        failed += check("push: newest first", f.feed("bob", 10), List.of(2L, 1L));
        failed += check("k limits the page", f.feed("bob", 1), List.of(2L));
        failed += check("non-follower sees nothing", f.feed("carol", 10), List.of());
        failed += check("own posts not in own feed", f.feed("alice", 10), List.of());
        failed += check("two inbox writes so far", f.pushWrites(), 2L);

        f.follow("u1", "star"); f.follow("u2", "star"); f.follow("u3", "star");
        long before = f.pushWrites();
        f.post("star", 100, 15);
        failed += check("celebrity post is not fanned out", f.pushWrites() - before, 0L);
        failed += check("celebrity post is pulled at read", f.feed("u1", 10), List.of(100L));
        f.follow("u1", "alice");
        f.post("alice", 3, 30);
        failed += check("merge pushed and pulled by time", f.feed("u1", 10), List.of(3L, 100L));
        f.post("star", 101, 30);
        failed += check("same timestamp: higher id first", f.feed("u1", 10), List.of(101L, 3L, 100L));

        f.unfollow("bob", "alice");
        failed += check("unfollow hides inbox entries", f.feed("bob", 10), List.of());
        f.follow("dave", "alice");
        failed += check("no backfill on follow of normal user", f.feed("dave", 10), List.of());
        f.follow("dave", "star");
        failed += check("follow celebrity shows history", f.feed("dave", 10), List.of(101L, 100L));

        FeedService g = new FeedService(1000, 3);
        g.follow("bob", "alice");
        for (int i = 1; i <= 5; i++) g.post("alice", i, i * 10);
        failed += check("inbox capped at newest 3", g.feed("bob", 10), List.of(5L, 4L, 3L));
        g.post("alice", 6, 5);
        failed += check("late old post is trimmed by cap", g.feed("bob", 10), List.of(5L, 4L, 3L));
        g.post("alice", 7, 45);
        failed += check("late post sorts into place", g.feed("bob", 10), List.of(5L, 7L, 4L));

        FeedService h = new FeedService(5000, 800);
        for (int i = 0; i < 2000; i++) h.follow("f" + i, "mid");
        for (int i = 0; i < 10000; i++) h.follow("f" + i, "mega");
        for (int p = 0; p < 1000; p++) { h.post("mid", p, 2L * p); h.post("mega", 100000 + p, 2L * p + 1); }
        failed += check("large: fan-out cost only for normal author", h.pushWrites(), 2000L * 1000);
        List<Long> want = new ArrayList<>();
        for (int p = 999; want.size() < 6; p--) { want.add(100000L + p); want.add((long) p); }
        failed += check("large: merged page", h.feed("f7", 6), want);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, Object got, Object want) {
        boolean ok = Objects.equals(String.valueOf(got), String.valueOf(want));
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : " got " + got + " want " + want));
        return ok ? 0 : 1;
    }
}

class FeedService {
    record Entry(long ts, long id, String author) {}
    static final Comparator<Entry> NEWEST_FIRST =
        Comparator.comparingLong(Entry::ts).reversed().thenComparing(Comparator.comparingLong(Entry::id).reversed());

    private final int celebThreshold, inboxCap;
    private final Map<String, Set<String>> followers = new HashMap<>();   // author -> followers
    private final Map<String, Set<String>> following = new HashMap<>();   // user -> authors
    private final Map<String, TreeSet<Entry>> timelines = new HashMap<>(); // author -> own posts
    private final Map<String, TreeSet<Entry>> inboxes = new HashMap<>();   // user -> pushed posts
    private long pushWrites = 0;

    FeedService(int celebThreshold, int inboxCap) { this.celebThreshold = celebThreshold; this.inboxCap = inboxCap; }

    void follow(String follower, String author) {
        followers.computeIfAbsent(author, x -> new HashSet<>()).add(follower);
        following.computeIfAbsent(follower, x -> new HashSet<>()).add(author);
    }

    void unfollow(String follower, String author) {
        followers.getOrDefault(author, Set.of()).remove(follower);
        following.getOrDefault(follower, Set.of()).remove(author);
    }

    private boolean isCelebrity(String author) { return followers.getOrDefault(author, Set.of()).size() >= celebThreshold; }

    void post(String author, long id, long ts) {
        Entry e = new Entry(ts, id, author);
        timelines.computeIfAbsent(author, x -> new TreeSet<>(NEWEST_FIRST)).add(e);
        if (isCelebrity(author)) return;                       // fan-out on read
        for (String f : followers.getOrDefault(author, Set.of())) { // fan-out on write
            TreeSet<Entry> inbox = inboxes.computeIfAbsent(f, x -> new TreeSet<>(NEWEST_FIRST));
            inbox.add(e);
            pushWrites++;
            while (inbox.size() > inboxCap) inbox.pollLast();
        }
    }

    List<Long> feed(String user, int k) {
        Set<String> follows = following.getOrDefault(user, Set.of());
        List<Iterator<Entry>> sources = new ArrayList<>();
        sources.add(inboxes.getOrDefault(user, new TreeSet<>(NEWEST_FIRST)).stream()
            .filter(e -> follows.contains(e.author())).iterator());
        for (String a : follows)
            if (isCelebrity(a) && timelines.containsKey(a)) sources.add(timelines.get(a).iterator());

        record Head(Entry e, Iterator<Entry> it) {}
        PriorityQueue<Head> pq = new PriorityQueue<>((x, y) -> NEWEST_FIRST.compare(x.e(), y.e()));
        for (Iterator<Entry> it : sources) if (it.hasNext()) pq.add(new Head(it.next(), it));
        List<Long> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        while (!pq.isEmpty() && out.size() < k) {
            Head h = pq.poll();
            if (seen.add(h.e().id())) out.add(h.e().id());
            if (h.it().hasNext()) pq.add(new Head(h.it().next(), h.it()));
        }
        return out;
    }

    long pushWrites() { return pushWrites; }
}
