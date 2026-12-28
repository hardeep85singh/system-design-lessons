import java.util.*;

public class Sketches {

    public static void main(String[] args) {
        int failed = 0;

        // ---------- Bloom filter ----------
        failed += check("bloom sizing: bits for n=1000, p=1%", () -> BloomFilter.optimalBits(1000, 0.01) == 9586);
        failed += check("bloom sizing: hashes for m=9586, n=1000", () -> BloomFilter.optimalHashes(9586, 1000) == 7);
        failed += check("bloom empty filter contains nothing", () -> {
            BloomFilter b = new BloomFilter(1024, 3);
            return !b.mightContain("a") && !b.mightContain("") && b.bitCount() == 0;
        });
        failed += check("bloom duplicate add sets no new bits", () -> {
            BloomFilter b = new BloomFilter(1024, 5);
            b.add("row-42");
            int before = b.bitCount();
            b.add("row-42");
            return before > 0 && before <= 5 && b.bitCount() == before;
        });
        failed += check("bloom no false negatives (10k keys)", () -> {
            BloomFilter b = BloomFilter.create(10_000, 0.01);
            for (int i = 0; i < 10_000; i++) b.add("key-" + i);
            for (int i = 0; i < 10_000; i++) if (!b.mightContain("key-" + i)) return false;
            return true;
        });
        failed += check("bloom false-positive rate near 1% (100k probes)", () -> {
            BloomFilter b = BloomFilter.create(10_000, 0.01);
            for (int i = 0; i < 10_000; i++) b.add("key-" + i);
            int fp = 0;
            for (int i = 0; i < 100_000; i++) if (b.mightContain("absent-" + i)) fp++;
            double rate = fp / 100_000.0;
            return rate > 0.002 && rate < 0.02;
        });

        // ---------- Count-Min sketch ----------
        failed += check("cms empty estimate is 0", () -> new CountMinSketch(4, 256).estimate("x") == 0);
        failed += check("cms single key counted exactly", () -> {
            CountMinSketch c = new CountMinSketch(4, 256);
            for (int i = 0; i < 5; i++) c.add("hot", 1);
            c.add("hot", 10);
            return c.estimate("hot") == 15;
        });
        failed += check("cms rejects negative counts", () -> {
            try { new CountMinSketch(4, 256).add("x", -1); return false; }
            catch (IllegalArgumentException e) { return true; }
        });
        failed += check("cms never underestimates; error within eps*N", () -> {
            int depth = 5, width = 272; // eps = e/272 ~ 1%
            CountMinSketch c = new CountMinSketch(depth, width);
            Map<String, Long> truth = new HashMap<>();
            long total = 0;
            for (int i = 1; i <= 2000; i++) {          // skewed stream: key i appears ~2000/i times
                long n = Math.max(1, 2000 / i);
                String k = "url-" + i;
                c.add(k, n);
                truth.merge(k, n, Long::sum);
                total += n;
            }
            double eps = Math.E / width;
            int over = 0;
            for (var e : truth.entrySet()) {
                long est = c.estimate(e.getKey());
                if (est < e.getValue()) return false;              // must never underestimate
                if (est - e.getValue() > eps * total) over++;
            }
            return over <= truth.size() * 0.01 + 1;                // bound may fail with prob ~ e^-depth
        });

        // ---------- HyperLogLog ----------
        failed += check("hll empty estimate is 0", () -> new HyperLogLog(14).estimate() == 0);
        failed += check("hll one element ~1", () -> {
            HyperLogLog h = new HyperLogLog(14);
            h.add("only");
            return h.estimate() == 1;
        });
        failed += check("hll duplicates do not inflate", () -> {
            HyperLogLog h = new HyperLogLog(14);
            for (int i = 0; i < 1000; i++) h.add("same-user");
            return h.estimate() == 1;
        });
        failed += check("hll 100k distinct within 3%", () -> {
            HyperLogLog h = new HyperLogLog(14);
            for (int i = 0; i < 100_000; i++) h.add("user-" + i);
            long est = h.estimate();
            return Math.abs(est - 100_000) < 3_000;
        });
        failed += check("hll merge = union (50k + 50k with 25k overlap)", () -> {
            HyperLogLog a = new HyperLogLog(14), b = new HyperLogLog(14);
            for (int i = 0; i < 50_000; i++) a.add("u" + i);
            for (int i = 25_000; i < 75_000; i++) b.add("u" + i);
            a.merge(b);
            long est = a.estimate();
            return Math.abs(est - 75_000) < 2_250;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    interface Case { boolean run(); }

    static int check(String name, Case c) {
        try {
            boolean ok = c.run();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }

    // Deterministic 64-bit hash: FNV-1a over the chars, then the MurmurHash3 finaliser to spread bits.
    static long hash64(String s, long seed) {
        long h = 0xcbf29ce484222325L ^ seed;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33; h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    // ---------------------------------------------------------------
    static class BloomFilter {
        final long[] words;
        final int m, k;

        BloomFilter(int m, int k) {
            this.m = m; this.k = k;
            this.words = new long[(m + 63) / 64];
        }

        static BloomFilter create(int n, double p) {
            int m = optimalBits(n, p);
            return new BloomFilter(m, optimalHashes(m, n));
        }

        // m = ceil(-n ln p / (ln 2)^2)
        static int optimalBits(int n, double p) {
            return (int) Math.ceil(-n * Math.log(p) / (Math.log(2) * Math.log(2)));
        }

        // k = round((m / n) ln 2), at least 1
        static int optimalHashes(int m, int n) {
            return Math.max(1, (int) Math.round((double) m / n * Math.log(2)));
        }

        // Kirsch-Mitzenmacher: index_i = h1 + i*h2 (mod m), two real hashes give k "independent" ones.
        int index(String key, int i) {
            long h1 = hash64(key, 0);
            long h2 = hash64(key, 0x9e3779b97f4a7c15L) | 1;
            return (int) Math.floorMod(h1 + i * h2, (long) m);
        }

        void add(String key) {
            for (int i = 0; i < k; i++) {
                int b = index(key, i);
                words[b >>> 6] |= 1L << (b & 63);
            }
        }

        boolean mightContain(String key) {
            for (int i = 0; i < k; i++) {
                int b = index(key, i);
                if ((words[b >>> 6] & (1L << (b & 63))) == 0) return false;
            }
            return true;
        }

        int bitCount() {
            int c = 0;
            for (long w : words) c += Long.bitCount(w);
            return c;
        }
    }

    // ---------------------------------------------------------------
    static class CountMinSketch {
        final long[][] table;
        final int depth, width;

        CountMinSketch(int depth, int width) {
            this.depth = depth; this.width = width;
            this.table = new long[depth][width];
        }

        int col(String key, int row) {
            return (int) Math.floorMod(hash64(key, 0x51ed27L * (row + 1)), (long) width);
        }

        void add(String key, long count) {
            if (count < 0) throw new IllegalArgumentException("count must be >= 0");
            for (int r = 0; r < depth; r++) table[r][col(key, r)] += count;
        }

        long estimate(String key) {
            long min = Long.MAX_VALUE;
            for (int r = 0; r < depth; r++) min = Math.min(min, table[r][col(key, r)]);
            return min;
        }
    }

    // ---------------------------------------------------------------
    static class HyperLogLog {
        final int p, m;
        final byte[] reg;

        HyperLogLog(int p) {
            this.p = p; this.m = 1 << p;
            this.reg = new byte[m];
        }

        void add(String key) {
            long h = hash64(key, 0x2545F4914F6CDD1DL);
            int idx = (int) (h >>> (64 - p));            // first p bits pick the register
            long rest = h << p;                          // remaining 64-p bits
            int rho = Math.min(Long.numberOfLeadingZeros(rest), 64 - p) + 1; // position of first 1
            if (rho > reg[idx]) reg[idx] = (byte) rho;
        }

        void merge(HyperLogLog o) {
            if (o.p != p) throw new IllegalArgumentException("precision mismatch");
            for (int i = 0; i < m; i++) if (o.reg[i] > reg[i]) reg[i] = o.reg[i];
        }

        long estimate() {
            double sum = 0;
            int zeros = 0;
            for (byte r : reg) {
                sum += Math.pow(2, -r);
                if (r == 0) zeros++;
            }
            double alpha = 0.7213 / (1 + 1.079 / m);
            double e = alpha * m * m / sum;
            if (e <= 2.5 * m && zeros > 0) e = m * Math.log((double) m / zeros); // linear counting
            return Math.round(e);
        }
    }
}
