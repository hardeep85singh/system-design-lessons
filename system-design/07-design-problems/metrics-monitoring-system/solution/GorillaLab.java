import java.util.*;

public class GorillaLab {
    static int failures = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    static boolean sameSeries(long[] ts, double[] vs, Gorilla.Series s) {
        if (s == null || s.ts().length != ts.length || s.vs().length != vs.length) return false;
        for (int i = 0; i < ts.length; i++) {
            if (s.ts()[i] != ts[i]) return false;
            // compare raw bits so NaN, -0.0 and infinities must survive exactly
            if (Double.doubleToRawLongBits(s.vs()[i]) != Double.doubleToRawLongBits(vs[i])) return false;
        }
        return true;
    }

    static boolean roundTrip(long[] ts, double[] vs) {
        BitWriter w = Gorilla.encode(ts, vs);
        return sameSeries(ts, vs, Gorilla.decode(w));
    }

    public static void main(String[] args) {
        // 1. empty chunk: only the 32-bit count header
        {
            long[] ts = {};
            double[] vs = {};
            BitWriter w = Gorilla.encode(ts, vs);
            check("empty chunk is exactly 32 bits", w.bitLength() == 32);
            check("empty chunk decodes to 0 points", sameSeries(ts, vs, Gorilla.decode(w)));
        }
        // 2. one point: 32 + 64 + 64 bits
        {
            long[] ts = {1_700_000_000_000L};
            double[] vs = {42.5};
            BitWriter w = Gorilla.encode(ts, vs);
            check("single point is 160 bits", w.bitLength() == 160);
            check("single point round trip", sameSeries(ts, vs, Gorilla.decode(w)));
        }
        // 3. regular 60 s scrape, constant value: 2 bits per point after the second
        {
            int n = 120;
            long[] ts = new long[n];
            double[] vs = new double[n];
            for (int i = 0; i < n; i++) { ts[i] = 1_700_000_000_000L + i * 60_000L; vs[i] = 7.0; }
            BitWriter w = Gorilla.encode(ts, vs);
            // 32 header + 128 first point + (4+64 ts, 1 value) second point + 118 * (1 + 1)
            check("regular constant series is exactly 465 bits (got " + w.bitLength() + ")", w.bitLength() == 465);
            check("regular constant series round trip", sameSeries(ts, vs, Gorilla.decode(w)));
        }
        // 4. XOR window reuse: 2.0, 3.0, 2.0 at 10 s
        {
            long[] ts = {0L, 10_000L, 20_000L};
            double[] vs = {2.0, 3.0, 2.0};
            BitWriter w = Gorilla.encode(ts, vs);
            // 160 + (68 ts + '11'+5+6+1 = 14 value) + (1 ts + '10'+1 = 3 value)
            check("window reuse costs 3 bits for the third value (total 246, got " + w.bitLength() + ")", w.bitLength() == 246);
            check("window reuse round trip", sameSeries(ts, vs, Gorilla.decode(w)));
        }
        // 5. jitter hits each delta-of-delta bucket, including negative ones
        {
            long[] ts = {1000, 1015, 1030, 1046, 1060, 1300, 1301, 1600, 1600, 5000, 5001, 1_000_000_000L, 999_999_000L};
            double[] vs = new double[ts.length];
            for (int i = 0; i < ts.length; i++) vs[i] = i * 1.25 - 3;
            check("jittered, duplicate and backwards timestamps round trip", roundTrip(ts, vs));
        }
        // 6. special doubles survive bit-exactly
        {
            long[] ts = {10, 20, 30, 40, 50, 60, 70, 80};
            double[] vs = {Double.NaN, -0.0, 0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                           Double.MIN_VALUE, -Double.MAX_VALUE, 1e-300};
            check("NaN, -0.0, infinities and extremes round trip", roundTrip(ts, vs));
        }
        // 7. bucket boundaries for the delta-of-delta encoding
        {
            long[] dods = {-64, 63, 64, -65, -256, 255, 256, -257, -2048, 2047, 2048, -2049};
            long[] ts = new long[dods.length + 2];
            ts[0] = 0; ts[1] = 100_000;
            long delta = 100_000;
            for (int i = 0; i < dods.length; i++) { delta += dods[i]; ts[i + 2] = ts[i + 1] + delta; }
            double[] vs = new double[ts.length];
            Arrays.fill(vs, 1.0);
            check("delta-of-delta bucket boundaries round trip", roundTrip(ts, vs));
        }
        // 8. large realistic gauge: round trip and compresses well below 16 bytes/point
        {
            int n = 10_000;
            long[] ts = new long[n];
            double[] vs = new double[n];
            Random r = new Random(42);
            long t = 1_700_000_000_000L;
            double v = 50.0;
            for (int i = 0; i < n; i++) {
                t += 15_000 + (r.nextInt(10) == 0 ? r.nextInt(41) - 20 : 0);
                if (r.nextInt(4) == 0) v += (r.nextInt(3) - 1) * 0.5;
                ts[i] = t; vs[i] = v;
            }
            BitWriter w = Gorilla.encode(ts, vs);
            double bitsPerPoint = (double) w.bitLength() / n;
            check("large gauge round trip", sameSeries(ts, vs, Gorilla.decode(w)));
            check(String.format("large gauge under 12 bits/point (got %.2f)", bitsPerPoint), bitsPerPoint < 12);
        }
        // 9. large random doubles: worst case still round trips
        {
            int n = 5_000;
            long[] ts = new long[n];
            double[] vs = new double[n];
            Random r = new Random(7);
            for (int i = 0; i < n; i++) { ts[i] = r.nextLong(); vs[i] = Double.longBitsToDouble(r.nextLong()); }
            check("random timestamps and random bit patterns round trip", roundTrip(ts, vs));
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures > 0) System.exit(1);
    }
}

/** Append-only bit buffer, most significant bit first. Provided; no changes needed. */
final class BitWriter {
    private long[] words = new long[4];
    private int bits = 0;

    /** Write the low {@code n} bits of {@code value}, highest of them first. 0 <= n <= 64. */
    void write(long value, int n) {
        for (int i = n - 1; i >= 0; i--) {
            if ((bits >>> 6) == words.length) words = Arrays.copyOf(words, words.length * 2);
            if (((value >>> i) & 1L) != 0) words[bits >>> 6] |= 1L << (63 - (bits & 63));
            bits++;
        }
    }

    int bitLength() { return bits; }

    BitReader reader() { return new BitReader(words, bits); }
}

/** Reads back what a BitWriter wrote. Provided; no changes needed. */
final class BitReader {
    private final long[] words;
    private final int limit;
    private int pos = 0;

    BitReader(long[] words, int limit) { this.words = words; this.limit = limit; }

    /** Read {@code n} bits (0 <= n <= 64) as an unsigned value. */
    long read(int n) {
        long v = 0;
        for (int i = 0; i < n; i++) {
            if (pos >= limit) throw new IllegalStateException("read past end");
            long bit = (words[pos >>> 6] >>> (63 - (pos & 63))) & 1L;
            v = (v << 1) | bit;
            pos++;
        }
        return v;
    }

    int readBit() { return (int) read(1); }
}

/**
 * Gorilla-style chunk codec (Pelkonen et al., VLDB 2015), simplified and fully specified:
 *
 * header : count n, 32 bits. If n == 0 stop.
 * point 0: timestamp 64 bits, value raw IEEE-754 bits 64 bits.
 * point i (i >= 1), timestamp first, then value:
 *   delta = ts[i] - ts[i-1]; dod = delta - prevDelta  (prevDelta starts at 0)
 *     dod == 0                 -> '0'
 *     dod in [-64, 63]         -> '10'   + 7 bits two's complement
 *     dod in [-256, 255]       -> '110'  + 9 bits
 *     dod in [-2048, 2047]     -> '1110' + 12 bits
 *     otherwise                -> '1111' + 64 bits
 *   x = bits(v[i]) XOR bits(v[i-1])
 *     x == 0 -> '0'
 *     else '1', then lead = min(leadingZeros(x), 31), trail = trailingZeros(x):
 *       if a window exists and lead >= prevLead and trail >= prevTrail
 *            -> '0' + the (64 - prevLead - prevTrail) bits of x >>> prevTrail   (window kept)
 *       else -> '1' + lead (5 bits) + (sig - 1) (6 bits) + sig bits of x >>> trail,
 *               where sig = 64 - lead - trail; this becomes the new window.
 */
final class Gorilla {
    record Series(long[] ts, double[] vs) {}

    static boolean fits(long v, int n) {
        return v >= -(1L << (n - 1)) && v <= (1L << (n - 1)) - 1;
    }

    static BitWriter encode(long[] ts, double[] vs) {
        BitWriter w = new BitWriter();
        int n = ts.length;
        w.write(n, 32);
        if (n == 0) return w;
        w.write(ts[0], 64);
        long prevBits = Double.doubleToRawLongBits(vs[0]);
        w.write(prevBits, 64);
        long prevTs = ts[0], prevDelta = 0;
        int prevLead = -1, prevTrail = 0;
        for (int i = 1; i < n; i++) {
            long delta = ts[i] - prevTs;
            long dod = delta - prevDelta;
            if (dod == 0) w.write(0, 1);
            else if (fits(dod, 7)) { w.write(0b10, 2); w.write(dod, 7); }
            else if (fits(dod, 9)) { w.write(0b110, 3); w.write(dod, 9); }
            else if (fits(dod, 12)) { w.write(0b1110, 4); w.write(dod, 12); }
            else { w.write(0b1111, 4); w.write(dod, 64); }
            prevTs = ts[i];
            prevDelta = delta;

            long bits = Double.doubleToRawLongBits(vs[i]);
            long x = bits ^ prevBits;
            if (x == 0) {
                w.write(0, 1);
            } else {
                w.write(1, 1);
                int lead = Math.min(Long.numberOfLeadingZeros(x), 31);
                int trail = Long.numberOfTrailingZeros(x);
                if (prevLead >= 0 && lead >= prevLead && trail >= prevTrail) {
                    w.write(0, 1);
                    w.write(x >>> prevTrail, 64 - prevLead - prevTrail);
                } else {
                    int sig = 64 - lead - trail;
                    w.write(1, 1);
                    w.write(lead, 5);
                    w.write(sig - 1, 6);
                    w.write(x >>> trail, sig);
                    prevLead = lead;
                    prevTrail = trail;
                }
            }
            prevBits = bits;
        }
        return w;
    }

    static long signExtend(long v, int n) {
        return (v << (64 - n)) >> (64 - n);
    }

    static Series decode(BitWriter w) {
        BitReader r = w.reader();
        int n = (int) r.read(32);
        long[] ts = new long[n];
        double[] vs = new double[n];
        if (n == 0) return new Series(ts, vs);
        ts[0] = r.read(64);
        long prevBits = r.read(64);
        vs[0] = Double.longBitsToDouble(prevBits);
        long prevDelta = 0;
        int prevLead = -1, prevTrail = 0;
        for (int i = 1; i < n; i++) {
            long dod;
            if (r.readBit() == 0) dod = 0;
            else if (r.readBit() == 0) dod = signExtend(r.read(7), 7);
            else if (r.readBit() == 0) dod = signExtend(r.read(9), 9);
            else if (r.readBit() == 0) dod = signExtend(r.read(12), 12);
            else dod = r.read(64);
            long delta = prevDelta + dod;
            ts[i] = ts[i - 1] + delta;
            prevDelta = delta;

            if (r.readBit() == 1) {
                long x;
                if (r.readBit() == 0) {
                    x = r.read(64 - prevLead - prevTrail) << prevTrail;
                } else {
                    int lead = (int) r.read(5);
                    int sig = (int) r.read(6) + 1;
                    int trail = 64 - lead - sig;
                    x = r.read(sig) << trail;
                    prevLead = lead;
                    prevTrail = trail;
                }
                prevBits ^= x;
            }
            vs[i] = Double.longBitsToDouble(prevBits);
        }
        return new Series(ts, vs);
    }
}
