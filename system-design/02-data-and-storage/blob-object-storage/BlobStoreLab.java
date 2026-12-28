import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;

public class BlobStoreLab {
    static int failures = 0;

    static void test(String name, BooleanSupplier t) {
        boolean ok;
        try { ok = t.getAsBoolean(); }
        catch (RuntimeException e) { ok = false; name += " (threw " + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static boolean throwsWith(Runnable r, Class<? extends RuntimeException> type, String msg) {
        try { r.run(); return false; }
        catch (RuntimeException e) { return type.isInstance(e) && msg.equals(e.getMessage()); }
    }

    static byte[][] copyWithout(byte[][] shards, int... lost) {
        byte[][] c = new byte[shards.length][];
        for (int i = 0; i < shards.length; i++) c[i] = shards[i] == null ? null : shards[i].clone();
        for (int i : lost) c[i] = null;
        return c;
    }

    public static void main(String[] args) {
        // ---------- Part 1: erasure coding with one XOR parity shard ----------
        test("encode: k data shards + 1 parity, equal length, zero padded", () -> {
            byte[][] s = XorErasure.encode(b("abcdefghij"), 4); // 10 bytes -> 4 shards of 3
            if (s.length != 5) return false;
            for (byte[] x : s) if (x.length != 3) return false;
            return Arrays.equals(s[0], b("abc")) && Arrays.equals(s[3], new byte[]{'j', 0, 0})
                && s[4][0] == (byte) ('a' ^ 'd' ^ 'g' ^ 'j');
        });
        test("decode with all shards returns the original bytes (padding trimmed)", () -> {
            byte[] data = b("abcdefghij");
            return Arrays.equals(XorErasure.decode(XorErasure.encode(data, 4), data.length), data);
        });
        test("any single lost shard (data or parity) is rebuilt exactly", () -> {
            byte[] data = b("the quick brown fox jumps over the lazy dog");
            byte[][] s = XorErasure.encode(data, 5);
            for (int lost = 0; lost < s.length; lost++) {
                byte[][] r = XorErasure.reconstruct(copyWithout(s, lost));
                if (!Arrays.equals(r[lost], s[lost])) return false;
                if (!Arrays.equals(XorErasure.decode(r, data.length), data)) return false;
            }
            return true;
        });
        test("decode repairs a missing data shard by itself", () -> {
            byte[] data = b("object-storage");
            byte[][] s = copyWithout(XorErasure.encode(data, 3), 1);
            return Arrays.equals(XorErasure.decode(s, data.length), data);
        });
        test("empty object and k = 1 (mirror) both work", () -> {
            byte[][] e = XorErasure.encode(new byte[0], 3);
            byte[][] m = XorErasure.encode(b("xy"), 1);
            return e.length == 4 && XorErasure.decode(e, 0).length == 0
                && Arrays.equals(m[1], b("xy")) // with k = 1 the parity is a copy
                && Arrays.equals(XorErasure.decode(copyWithout(m, 0), 2), b("xy"));
        });
        test("two lost shards cannot be repaired", () -> {
            byte[][] s = copyWithout(XorErasure.encode(b("abcdef"), 3), 0, 2);
            return throwsWith(() -> XorErasure.reconstruct(s), IllegalStateException.class, "too many lost shards");
        });
        test("large: 1 MiB seeded random object, k = 10, lose shard 7", () -> {
            byte[] data = new byte[1 << 20];
            new Random(42).nextBytes(data);
            byte[][] s = copyWithout(XorErasure.encode(data, 10), 7);
            return Arrays.equals(XorErasure.decode(s, data.length), data);
        });

        // ---------- Part 2: multipart upload (S3 rules, tiny min part size) ----------
        test("complete in order: bytes joined, composite ETag = md5(concat of part md5s)-N", () -> {
            MultipartUpload u = new MultipartUpload(5);
            String e1 = u.uploadPart(1, b("hello"));
            String e2 = u.uploadPart(2, b("world"));
            String e3 = u.uploadPart(3, b("!"));
            MultipartUpload.Completed c = u.complete(List.of(
                new MultipartUpload.Part(1, e1), new MultipartUpload.Part(2, e2), new MultipartUpload.Part(3, e3)));
            byte[] concat = new byte[48];
            System.arraycopy(MultipartUpload.md5(b("hello")), 0, concat, 0, 16);
            System.arraycopy(MultipartUpload.md5(b("world")), 0, concat, 16, 16);
            System.arraycopy(MultipartUpload.md5(b("!")), 0, concat, 32, 16);
            String want = MultipartUpload.hex(MultipartUpload.md5(concat)) + "-3";
            return e1.equals(MultipartUpload.hex(MultipartUpload.md5(b("hello"))))
                && Arrays.equals(c.data(), b("helloworld!")) && c.etag().equals(want);
        });
        test("part numbers may have gaps; parts can arrive in any order", () -> {
            MultipartUpload u = new MultipartUpload(5);
            String e7 = u.uploadPart(7, b("BBBBB"));
            String e2 = u.uploadPart(2, b("AAAAA"));
            MultipartUpload.Completed c = u.complete(List.of(
                new MultipartUpload.Part(2, e2), new MultipartUpload.Part(7, e7)));
            return Arrays.equals(c.data(), b("AAAAABBBBB")) && c.etag().endsWith("-2");
        });
        test("re-uploading a part number replaces the earlier bytes", () -> {
            MultipartUpload u = new MultipartUpload(5);
            String old = u.uploadPart(1, b("first"));
            String neu = u.uploadPart(1, b("FIRST"));
            boolean oldRejected = throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(1, old))),
                IllegalArgumentException.class, "InvalidPart");
            return oldRejected && Arrays.equals(u.complete(List.of(new MultipartUpload.Part(1, neu))).data(), b("FIRST"));
        });
        test("list not in strictly ascending order -> InvalidPartOrder (duplicates too)", () -> {
            MultipartUpload u = new MultipartUpload(1);
            String e1 = u.uploadPart(1, b("a"));
            String e2 = u.uploadPart(2, b("b"));
            return throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(2, e2), new MultipartUpload.Part(1, e1))),
                    IllegalArgumentException.class, "InvalidPartOrder")
                && throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(1, e1), new MultipartUpload.Part(1, e1))),
                    IllegalArgumentException.class, "InvalidPartOrder");
        });
        test("unknown part or wrong ETag -> InvalidPart", () -> {
            MultipartUpload u = new MultipartUpload(1);
            String e1 = u.uploadPart(1, b("a"));
            return throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(1, "deadbeef"))),
                    IllegalArgumentException.class, "InvalidPart")
                && throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(1, e1), new MultipartUpload.Part(2, e1))),
                    IllegalArgumentException.class, "InvalidPart");
        });
        test("non-last part below minimum -> EntityTooSmall; small last part is fine", () -> {
            MultipartUpload u = new MultipartUpload(5);
            String e1 = u.uploadPart(1, b("abc"));
            String e2 = u.uploadPart(2, b("defgh"));
            String e3 = u.uploadPart(3, b("i"));
            boolean tooSmall = throwsWith(() -> u.complete(List.of(new MultipartUpload.Part(1, e1), new MultipartUpload.Part(2, e2))),
                IllegalArgumentException.class, "EntityTooSmall");
            return tooSmall && Arrays.equals(u.complete(List.of(new MultipartUpload.Part(2, e2), new MultipartUpload.Part(3, e3))).data(), b("defghi"));
        });
        test("part number outside 1..10000 rejected at upload; empty list rejected", () -> {
            MultipartUpload u = new MultipartUpload(1);
            return throwsWith(() -> u.uploadPart(0, b("x")), IllegalArgumentException.class, "InvalidPartNumber")
                && throwsWith(() -> u.uploadPart(10_001, b("x")), IllegalArgumentException.class, "InvalidPartNumber")
                && throwsWith(() -> u.complete(List.of()), IllegalArgumentException.class, "MalformedXML");
        });
        test("large: 1000 parts of 1 KiB uploaded in reverse order", () -> {
            MultipartUpload u = new MultipartUpload(1024);
            Random rnd = new Random(7);
            byte[][] data = new byte[1000][1024];
            String[] etags = new String[1000];
            for (int i = 999; i >= 0; i--) { rnd.nextBytes(data[i]); etags[i] = u.uploadPart(i + 1, data[i]); }
            List<MultipartUpload.Part> list = new ArrayList<>();
            for (int i = 0; i < 1000; i++) list.add(new MultipartUpload.Part(i + 1, etags[i]));
            byte[] got = u.complete(list).data();
            for (int i = 0; i < 1000; i++)
                if (!Arrays.equals(Arrays.copyOfRange(got, i * 1024, (i + 1) * 1024), data[i])) return false;
            return got.length == 1000 * 1024;
        });

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}

/** k data shards + 1 XOR parity shard (RAID-5 style). Real systems use Reed-Solomon to survive m > 1 losses. */
class XorErasure {
    /** Split data into k equal shards of ceil(len/k) bytes (zero padded) and append one parity shard. */
    static byte[][] encode(byte[] data, int k) {
        if (k < 1) throw new IllegalArgumentException("k must be >= 1");
        // TODO: compute shardLen = ceil(len / k); copy bytes into k shards (zero padded); parity = XOR of all data shards.
        return new byte[k + 1][0];
    }

    /** Rebuild at most one null shard in place and return the array. Throws IllegalStateException("too many lost shards") if 2+ are null. */
    static byte[][] reconstruct(byte[][] shards) {
        // TODO: find the missing shard; it is the XOR of every surviving shard (data and parity alike).
        return shards;
    }

    /** Return the original object: repair if needed, join the k data shards, trim to originalLength. */
    static byte[] decode(byte[][] shards, int originalLength) {
        // TODO: reconstruct, then copy the first originalLength bytes from data shards 0..k-1 (the last shard is parity).
        return new byte[0];
    }
}

/** One multipart upload session, following S3's CompleteMultipartUpload rules. */
class MultipartUpload {
    record Part(int number, String etag) {}
    record Completed(byte[] data, String etag) {}

    private final int minPartSize; // S3 uses 5 MiB; tests shrink it
    private final Map<Integer, byte[]> parts = new HashMap<>();

    MultipartUpload(int minPartSize) { this.minPartSize = minPartSize; }

    static byte[] md5(byte[] data) {
        try { return MessageDigest.getInstance("MD5").digest(data); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte x : bytes) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** Store a part (1..10000, else IllegalArgumentException("InvalidPartNumber")); a repeat number overwrites. Returns hex md5. */
    String uploadPart(int partNumber, byte[] data) {
        // TODO: validate the number, keep a copy of the bytes, return the part ETag (hex md5).
        return "";
    }

    /**
     * Validate the client's list and stitch the object. Errors (IllegalArgumentException message):
     * MalformedXML (empty list), InvalidPartOrder (not strictly ascending), InvalidPart (unknown part or ETag mismatch),
     * EntityTooSmall (a part other than the last is below minPartSize). Parts not listed are discarded.
     * Composite ETag: hex(md5(md5(part1) || md5(part2) || ...)) + "-" + count.
     */
    Completed complete(List<Part> list) {
        // TODO: check the four rules in that order, then concatenate the bytes and build the composite ETag.
        return new Completed(new byte[0], "");
    }
}
