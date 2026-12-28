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
    // Suggested: a seen-set of normalized URLs; per host a FIFO queue, readyAt, delay and robots rules;
    // a min-heap of hosts that have queued URLs, ordered by (readyAt, host name).

    Frontier(long defaultDelayMs) {
        // TODO
    }

    // http/https only (else null). Lowercase scheme and host, drop #fragment, drop :80 for http and
    // :443 for https, empty path becomes "/". Keep path case and the query string.
    static String normalize(String url) {
        // TODO
        return url;
    }

    // Rules are path prefixes. Longest matching rule wins; on a tie allow wins. crawlDelayMs < 0 means default.
    void setRobots(String host, List<String> disallow, List<String> allow, long crawlDelayMs) {
        // TODO
    }

    // Normalize; reject invalid or already-seen URLs; mark as seen; reject if robots disallow; else enqueue.
    boolean add(String url) {
        // TODO
        return false;
    }

    // URL from the host with the smallest readyAt (<= now), ties by host name; FIFO within a host.
    // Afterwards that host's readyAt = now + its delay. null if nothing is ready.
    String next(long now) {
        // TODO
        return null;
    }

    // Smallest readyAt among hosts with queued URLs, or -1 if the frontier is empty.
    long nextReadyTime() {
        // TODO
        return -1;
    }
}
