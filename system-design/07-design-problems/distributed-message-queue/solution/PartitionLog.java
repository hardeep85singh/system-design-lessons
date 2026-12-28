import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class PartitionLog {
    public static void main(String[] args) {
        int failed = 0;
        failed += test("empty log: nothing to read, nextOffset 0, one segment at base 0", () -> {
            PartitionLog log = new PartitionLog(1024, 64);
            return log.read(0, 10).isEmpty() && log.nextOffset() == 0 && log.segmentBaseOffsets().equals(List.of(0L));
        });
        failed += test("minimal: first append gets offset 0 and reads back", () -> {
            PartitionLog log = new PartitionLog(1024, 64);
            long o = log.append(bytes("a"));
            return o == 0 && strs(log.read(0, 10)).equals(List.of("a")) && log.read(1, 10).isEmpty();
        });
        failed += test("duplicates: equal payloads keep distinct offsets; maxRecords limits batch", () -> {
            PartitionLog log = new PartitionLog(1024, 64);
            log.append(bytes("x")); log.append(bytes("y")); log.append(bytes("x"));
            return strs(log.read(1, 10)).equals(List.of("y", "x")) && strs(log.read(0, 2)).equals(List.of("x", "y"));
        });
        // each record below is 12 + 10 = 22 bytes; a 100-byte segment holds 4 (88 bytes), the 5th would make 110
        failed += test("roll: segments start at offsets 0, 4, 8", () -> {
            PartitionLog log = filled(100, 30, 12);
            return log.segmentBaseOffsets().equals(List.of(0L, 4L, 8L));
        });
        failed += test("read across a segment boundary", () -> {
            PartitionLog log = filled(100, 30, 12);
            return strs(log.read(2, 4)).equals(List.of("rec-000002", "rec-000003", "rec-000004", "rec-000005"));
        });
        failed += test("read from a segment base offset to the end", () -> {
            PartitionLog log = filled(100, 30, 12);
            return strs(log.read(8, 10)).equals(List.of("rec-000008", "rec-000009", "rec-000010", "rec-000011"));
        });
        failed += test("retention: deletes whole segments only, moves logStartOffset", () -> {
            PartitionLog log = filled(100, 30, 12);
            int removed = log.deleteSegmentsBefore(6);          // segment [0..3] all < 6; segment [4..7] is not
            return removed == 1 && log.segmentBaseOffsets().equals(List.of(4L, 8L)) && log.logStartOffset() == 4
                && strs(log.read(5, 1)).equals(List.of("rec-000005"));
        });
        failed += test("retention: reading below logStartOffset throws IndexOutOfBounds", () -> {
            PartitionLog log = filled(100, 30, 12);
            log.deleteSegmentsBefore(6);
            try { log.read(1, 1); return false; } catch (IndexOutOfBoundsException e) { return true; }
        });
        failed += test("retention: the active segment is never deleted", () -> {
            PartitionLog log = filled(100, 30, 12);
            int removed = log.deleteSegmentsBefore(1_000);
            return removed == 2 && log.segmentBaseOffsets().equals(List.of(8L)) && log.logStartOffset() == 8
                && log.append(bytes("rec-000012")) == 12;
        });
        failed += test("HW: min LEO over the ISR; a replica outside the ISR does not count", () -> {
            Map<String, Long> leo = Map.of("b1", 120L, "b2", 100L, "b3", 40L);
            return highWatermark(leo, Set.of("b1", "b2")) == 100
                && highWatermark(leo, Set.of("b1")) == 120
                && highWatermark(leo, Set.of("b1", "b2", "b3")) == 40;
        });
        failed += test("large: 200k records, correct read, sparse index bounds the scan", () -> {
            PartitionLog log = new PartitionLog(64 * 1024, 4096);
            for (int i = 0; i < 200_000; i++) log.append(bytes("m" + i));
            List<byte[]> got = log.read(123_456, 3);
            return strs(got).equals(List.of("m123456", "m123457", "m123458"))
                && log.segmentBaseOffsets().size() > 50
                && log.lastScanCount() <= 600
                && log.totalIndexEntries() < 200_000 / 50;
        });
        System.exit(failed == 0 ? 0 : 1);
    }

    static PartitionLog filled(int segBytes, int idxBytes, int n) {
        PartitionLog log = new PartitionLog(segBytes, idxBytes);
        for (int i = 0; i < n; i++) log.append(bytes(String.format("rec-%06d", i)));
        return log;
    }

    // ---------------------------------------------------------------------
    // Record layout on "disk": [8-byte offset][4-byte length][payload]
    static final int HEADER = 12;

    static final class Segment {
        final long baseOffset;
        byte[] data = new byte[256];
        int size = 0;                                  // bytes used
        long nextOffset;                               // offset the next record will get
        // sparse index: parallel arrays, relative offset -> byte position
        int[] idxRel = new int[16];
        int[] idxPos = new int[16];
        int idxCount = 0;
        int bytesSinceIndex = 0;

        Segment(long baseOffset) { this.baseOffset = baseOffset; this.nextOffset = baseOffset; }
    }

    final int segmentBytes;
    final int indexIntervalBytes;
    final TreeMap<Long, Segment> segments = new TreeMap<>();
    long logStartOffset = 0;
    int lastScan = 0;

    PartitionLog(int segmentBytes, int indexIntervalBytes) {
        this.segmentBytes = segmentBytes;
        this.indexIntervalBytes = indexIntervalBytes;
        segments.put(0L, new Segment(0));
    }

    long nextOffset() { return segments.lastEntry().getValue().nextOffset; }
    long logStartOffset() { return logStartOffset; }
    List<Long> segmentBaseOffsets() { return new ArrayList<>(segments.keySet()); }
    int lastScanCount() { return lastScan; }
    int totalIndexEntries() { int n = 0; for (Segment s : segments.values()) n += s.idxCount; return n; }

    // Append one record, roll first if the active segment would exceed segmentBytes. Return its offset.
    long append(byte[] payload) {
        Segment active = segments.lastEntry().getValue();
        int recLen = HEADER + payload.length;
        if (active.size > 0 && active.size + recLen > segmentBytes) {
            active = new Segment(active.nextOffset);
            segments.put(active.baseOffset, active);
        }
        long offset = active.nextOffset;
        // sparse index: first record of a segment, then roughly every indexIntervalBytes
        if (active.size == 0 || active.bytesSinceIndex >= indexIntervalBytes) {
            addIndexEntry(active, (int) (offset - active.baseOffset), active.size);
            active.bytesSinceIndex = 0;
        }
        ensure(active, recLen);
        ByteBuffer.wrap(active.data, active.size, recLen).putLong(offset).putInt(payload.length).put(payload);
        active.size += recLen;
        active.bytesSinceIndex += recLen;
        active.nextOffset = offset + 1;
        return offset;
    }

    // Return up to maxRecords payloads starting at offset. Empty if offset >= nextOffset.
    // Throw IndexOutOfBoundsException if offset < logStartOffset.
    List<byte[]> read(long offset, int maxRecords) {
        if (offset < logStartOffset) throw new IndexOutOfBoundsException("offset " + offset + " < logStart " + logStartOffset);
        List<byte[]> out = new ArrayList<>();
        lastScan = 0;
        if (offset >= nextOffset()) return out;
        Map.Entry<Long, Segment> e = segments.floorEntry(offset);
        while (e != null && out.size() < maxRecords) {
            Segment s = e.getValue();
            int pos = 0;
            if (out.isEmpty()) {
                int rel = (int) (offset - s.baseOffset);
                int lo = 0, hi = s.idxCount - 1, best = -1;     // largest index entry with rel <= target
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    if (s.idxRel[mid] <= rel) { best = mid; lo = mid + 1; } else hi = mid - 1;
                }
                pos = best < 0 ? 0 : s.idxPos[best];
            }
            ByteBuffer buf = ByteBuffer.wrap(s.data, 0, s.size);
            while (pos < s.size && out.size() < maxRecords) {
                long recOffset = buf.getLong(pos);
                int len = buf.getInt(pos + 8);
                lastScan++;
                if (recOffset >= offset) out.add(Arrays.copyOfRange(s.data, pos + HEADER, pos + HEADER + len));
                pos += HEADER + len;
            }
            e = segments.higherEntry(e.getKey());
        }
        return out;
    }

    // Retention: delete every non-active segment whose records are all < offset.
    // Return how many segments were removed and advance logStartOffset.
    int deleteSegmentsBefore(long offset) {
        int removed = 0;
        while (segments.size() > 1) {
            Map.Entry<Long, Segment> first = segments.firstEntry();
            if (first.getValue().nextOffset <= offset) {
                segments.pollFirstEntry();
                removed++;
            } else break;
        }
        logStartOffset = Math.max(logStartOffset, segments.firstKey());
        return removed;
    }

    // High watermark: the smallest log-end-offset among in-sync replicas.
    static long highWatermark(Map<String, Long> logEndOffsets, Set<String> isr) {
        long hw = Long.MAX_VALUE;
        for (String r : isr) hw = Math.min(hw, logEndOffsets.get(r));
        return hw;
    }

    // ---------------------------------------------------------------------
    static void addIndexEntry(Segment s, int rel, int pos) {
        if (s.idxCount == s.idxRel.length) {
            s.idxRel = Arrays.copyOf(s.idxRel, s.idxCount * 2);
            s.idxPos = Arrays.copyOf(s.idxPos, s.idxCount * 2);
        }
        s.idxRel[s.idxCount] = rel;
        s.idxPos[s.idxCount] = pos;
        s.idxCount++;
    }

    static void ensure(Segment s, int extra) {
        if (s.size + extra > s.data.length) s.data = Arrays.copyOf(s.data, Math.max(s.data.length * 2, s.size + extra));
    }

    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static List<String> strs(List<byte[]> l) {
        List<String> out = new ArrayList<>();
        for (byte[] b : l) out.add(new String(b, StandardCharsets.UTF_8));
        return out;
    }

    static int test(String name, java.util.function.BooleanSupplier t) {
        boolean ok;
        String extra = "";
        try { ok = t.getAsBoolean(); } catch (RuntimeException e) { ok = false; extra = " (" + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name + extra);
        return ok ? 0 : 1;
    }
}
