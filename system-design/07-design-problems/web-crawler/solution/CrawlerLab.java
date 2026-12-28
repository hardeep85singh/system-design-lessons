import java.util.*;

public class CrawlerLab {
    public static void main(String[] args) {
        int failed = 0;

        failed += check("normalize: case, default port, fragment", Frontier.normalize("HTTP://Example.COM:80/a#frag"), "http://example.com/a");
        failed += check("normalize: empty path becomes /", Frontier.normalize("https://x.com"), "https://x.com/");
        failed += check("normalize: keeps non-default port and query", Frontier.normalize("https://x.com:8443/p?q=1"), "https://x.com:8443/p?q=1");
        failed += check("normalize: path case is kept", Frontier.normalize("https://X.com/A/B"), "https://x.com/A/B");
        failed += check("normalize: https default port", Frontier.normalize("https://x.com:443/"), "https://x.com/");
        failed += check("normalize: other scheme rejected", Frontier.normalize("ftp://x.com/f"), null);
        failed += check("normalize: garbage rejected", Frontier.normalize("not a url"), null);

        Frontier f = new Frontier(1000);
        failed += check("empty frontier: next", f.next(0), null);
        failed += check("empty frontier: nextReadyTime", f.nextReadyTime(), -1L);

        failed += check("add new url", f.add("http://a.com/1"), true);
        failed += check("duplicate after normalization", f.add("HTTP://A.com:80/1#top"), false);
        f.add("http://a.com/2");
        f.add("http://b.com/1");
        failed += check("tie on ready time: host order", f.next(0), "http://a.com/1");
        failed += check("other host is not blocked", f.next(0), "http://b.com/1");
        failed += check("same host must wait", f.next(0), null);
        failed += check("next ready time", f.nextReadyTime(), 1000L);
        failed += check("still waiting at 999", f.next(999), null);
        failed += check("ready at 1000, FIFO within host", f.next(1000), "http://a.com/2");
        failed += check("drained", f.nextReadyTime(), -1L);

        f.setRobots("c.com", List.of("/private"), List.of("/private/public"), 5000);
        failed += check("robots: disallowed prefix", f.add("http://c.com/private/x"), false);
        failed += check("robots: longer allow wins", f.add("http://c.com/private/public/y"), true);
        failed += check("robots: prefix match is textual", f.add("http://c.com/privateer"), false);
        failed += check("robots: unlisted path allowed", f.add("http://c.com/ok"), true);
        failed += check("crawl it", f.next(2000), "http://c.com/private/public/y");
        failed += check("crawl-delay from robots", f.next(6999), null);
        failed += check("after crawl-delay", f.next(7000), "http://c.com/ok");

        f.add("http://a.com/3");
        failed += check("host remembers its last fetch", f.nextReadyTime(), 2000L);

        Frontier big = new Frontier(100);
        for (int h = 0; h < 1000; h++)
            for (int p = 0; p < 20; p++) big.add("http://h" + h + ".com/p" + p);
        Map<String, Long> last = new HashMap<>();
        int crawled = 0; boolean polite = true; long now = 0;
        while (big.nextReadyTime() >= 0) {
            now = Math.max(now, big.nextReadyTime());
            String u;
            while ((u = big.next(now)) != null) {
                String host = u.substring(7, u.indexOf('/', 7));
                Long prev = last.put(host, now);
                if (prev != null && now - prev < 100) polite = false;
                crawled++;
            }
        }
        failed += check("large: everything crawled", crawled, 20_000);
        failed += check("large: never too fast per host", polite, true);
        failed += check("large: finishes at 1900 ms", now, 1900L);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, Object got, Object want) {
        boolean ok = Objects.equals(String.valueOf(got), String.valueOf(want));
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : " got " + got + " want " + want));
        return ok ? 0 : 1;
    }
}

class Frontier {
    private static final class Host {
        final String name; final ArrayDeque<String> queue = new ArrayDeque<>();
        long readyAt = 0; long delay; boolean inHeap = false;
        List<String> disallow = List.of(), allow = List.of();
        Host(String name, long delay) { this.name = name; this.delay = delay; }
    }

    private final long defaultDelay;
    private final Map<String, Host> hosts = new HashMap<>();
    private final Set<String> seen = new HashSet<>();
    private final PriorityQueue<Host> ready = new PriorityQueue<>(
        Comparator.comparingLong((Host h) -> h.readyAt).thenComparing(h -> h.name));

    Frontier(long defaultDelayMs) { this.defaultDelay = defaultDelayMs; }

    static String normalize(String url) {
        int i = url.indexOf("://");
        if (i <= 0) return null;
        String scheme = url.substring(0, i).toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        String rest = url.substring(i + 3);
        int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);
        int slash = rest.indexOf('/'), q = rest.indexOf('?');
        int end = slash < 0 ? (q < 0 ? rest.length() : q) : (q < 0 ? slash : Math.min(slash, q));
        String authority = rest.substring(0, end).toLowerCase();
        String path = rest.substring(end);
        if (path.isEmpty() || path.startsWith("?")) path = "/" + path;
        if (authority.isEmpty() || authority.contains(" ")) return null;
        if (scheme.equals("http") && authority.endsWith(":80")) authority = authority.substring(0, authority.length() - 3);
        if (scheme.equals("https") && authority.endsWith(":443")) authority = authority.substring(0, authority.length() - 4);
        return scheme + "://" + authority + path;
    }

    private static String hostOf(String norm) {
        int s = norm.indexOf("://") + 3, e = norm.indexOf('/', s);
        String auth = norm.substring(s, e);
        int colon = auth.indexOf(':');
        return colon < 0 ? auth : auth.substring(0, colon);
    }

    private static String pathOf(String norm) { return norm.substring(norm.indexOf('/', norm.indexOf("://") + 3)); }

    private Host host(String name) { return hosts.computeIfAbsent(name, n -> new Host(n, defaultDelay)); }

    void setRobots(String hostName, List<String> disallow, List<String> allow, long crawlDelayMs) {
        Host h = host(hostName.toLowerCase());
        h.disallow = disallow; h.allow = allow;
        h.delay = crawlDelayMs >= 0 ? crawlDelayMs : defaultDelay;
    }

    // RFC 9309: the longest matching rule wins; on a tie, allow wins.
    private boolean allowed(Host h, String path) {
        int bestDis = -1, bestAllow = -1;
        for (String d : h.disallow) if (!d.isEmpty() && path.startsWith(d)) bestDis = Math.max(bestDis, d.length());
        for (String a : h.allow) if (path.startsWith(a)) bestAllow = Math.max(bestAllow, a.length());
        return bestDis < 0 || bestAllow >= bestDis;
    }

    boolean add(String url) {
        String n = normalize(url);
        if (n == null || !seen.add(n)) return false;
        Host h = host(hostOf(n));
        if (!allowed(h, pathOf(n))) return false;
        h.queue.add(n);
        if (!h.inHeap) { h.inHeap = true; ready.add(h); }
        return true;
    }

    String next(long now) {
        Host h = ready.peek();
        if (h == null || h.readyAt > now) return null;
        ready.poll();
        String url = h.queue.poll();
        h.readyAt = now + h.delay;
        if (h.queue.isEmpty()) h.inHeap = false; else ready.add(h);
        return url;
    }

    long nextReadyTime() { return ready.isEmpty() ? -1 : ready.peek().readyAt; }
}
