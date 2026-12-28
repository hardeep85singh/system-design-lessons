import java.security.MessageDigest;
import java.util.*;

public class Chunker {
    static final int MIN = 2 * 1024, MAX = 64 * 1024;
    static final long MASK = ((1L << 13) - 1) << 51;
    static final long[] GEAR = new long[256];
    static {
        long s = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < 256; i++) {
            s += 0x9E3779B97F4A7C15L;
            long z = s;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            GEAR[i] = z ^ (z >>> 31);
        }
    }

    // TODO: content-defined cut points (exclusive end offsets). Reset h = 0 at
    // each chunk start; per byte h = (h << 1) + GEAR[b & 0xff]; cut after this byte
    // when chunk length >= MIN and (h & MASK) == 0; force a cut at MAX.
    static List<Integer> cutPoints(byte[] data) {
        return fixedCutPoints(data, 8192);
    }

    static List<Integer> fixedCutPoints(byte[] data, int size) {
        List<Integer> cuts = new ArrayList<>();
        for (int e = size; e < data.length + size; e += size) cuts.add(Math.min(e, data.length));
        if (data.length == 0) cuts.clear();
        return cuts;
    }

    static String sha256(byte[] d, int from, int to) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(d, from, to - from);
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    final Map<String, byte[]> blocks = new HashMap<>();
    long bytesUploaded = 0;

    // TODO: hash each chunk, store only unseen hashes, add their size to
    // bytesUploaded, return the blocklist (hash per chunk, in order).
    List<String> upload(byte[] data, List<Integer> cuts) {
        return new ArrayList<>();
    }

    // TODO: concatenate blocks; IllegalStateException if a hash is missing.
    byte[] download(List<String> blocklist) {
        return new byte[0];
    }

    static byte[] random(int n, long seed) { byte[] b = new byte[n]; new Random(seed).nextBytes(b); return b; }

    static double reuse(List<String> before, List<String> after) {
        Set<String> s = new HashSet<>(before);
        long hit = after.stream().filter(s::contains).count();
        return after.isEmpty() ? 0 : (double) hit / after.size();
    }

    public static void main(String[] args) {
        int failed = 0;
        failed += check("empty file has no chunks", cutPoints(new byte[0]).isEmpty());
        failed += check("tiny file is one chunk", cutPoints(new byte[]{1, 2, 3}).equals(List.of(3)));

        byte[] data = random(4 << 20, 1);    // 4 MiB
        List<Integer> cuts = cutPoints(data);
        boolean sizes = cuts.get(cuts.size() - 1) == data.length;
        int prev = 0;
        for (int i = 0; i < cuts.size(); i++) {
            int len = cuts.get(i) - prev;
            if (len > MAX || len <= 0 || (i < cuts.size() - 1 && len < MIN)) sizes = false;
            prev = cuts.get(i);
        }
        failed += check("chunk sizes within [MIN, MAX]", sizes);
        double avg = (double) data.length / cuts.size();
        failed += check("average near 10 KiB (MIN + 8 KiB)", avg > 7_000 && avg < 14_000);
        failed += check("deterministic", cutPoints(data).equals(cuts));

        Chunker store = new Chunker();
        List<String> v1 = store.upload(data, cuts);
        failed += check("round trip", Arrays.equals(store.download(v1), data));
        long afterFirst = store.bytesUploaded;
        store.upload(data, cutPoints(data));
        failed += check("re-upload sends nothing", store.bytesUploaded == afterFirst && afterFirst == data.length);

        // Insert one byte at the front: the classic case fixed-size blocks lose.
        byte[] shifted = new byte[data.length + 1];
        shifted[0] = 42;
        System.arraycopy(data, 0, shifted, 1, data.length);
        List<String> v2 = store.upload(shifted, cutPoints(shifted));
        failed += check("CDC reuses >= 95% after insert", reuse(v1, v2) >= 0.95);
        failed += check("CDC uploads < 64 KiB new bytes", store.bytesUploaded - afterFirst < 64 * 1024);
        failed += check("shifted round trip", Arrays.equals(store.download(v2), shifted));

        Chunker fixed = new Chunker();
        List<String> f1 = fixed.upload(data, fixedCutPoints(data, 8192));
        List<String> f2 = fixed.upload(shifted, fixedCutPoints(shifted, 8192));
        failed += check("fixed blocks reuse ~0% after insert", reuse(f1, f2) < 0.05);

        // Low-entropy input: all zeros never matches the mask, so every chunk hits MAX,
        // and dedup collapses them into one stored block.
        byte[] zeros = new byte[1 << 20];
        Chunker z = new Chunker();
        List<Integer> zc = cutPoints(zeros);
        z.upload(zeros, zc);
        failed += check("zeros: max-size chunks", zc.size() == 16);
        failed += check("zeros: one unique block", z.blocks.size() == 1 && z.bytesUploaded == MAX);

        boolean threw = false;
        try { new Chunker().download(List.of("deadbeef")); } catch (IllegalStateException e) { threw = true; }
        failed += check("missing block detected", threw);
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
