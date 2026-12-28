import java.util.*;

public class AbrController {
    // Hybrid ABR: throughput estimate picks the target, the buffer level gates it.
    static final int WINDOW = 5;              // samples in the harmonic mean
    static final double SAFETY = 0.8;         // use 80% of estimated bandwidth
    static final double PANIC_SEC = 5.0;      // below this: lowest rung, now
    static final double UPSWITCH_SEC = 10.0;  // need this much buffer to step up

    final int[] ladderKbps;                   // ascending bitrates of the renditions
    final ArrayDeque<Double> samples = new ArrayDeque<>();
    int current = 0;                          // index into ladder

    AbrController(int[] ladderKbps) {
        if (ladderKbps == null || ladderKbps.length == 0) throw new IllegalArgumentException("empty ladder");
        for (int i = 1; i < ladderKbps.length; i++)
            if (ladderKbps[i] <= ladderKbps[i - 1]) throw new IllegalArgumentException("ladder must be strictly ascending");
        this.ladderKbps = ladderKbps.clone();
    }

    // One finished segment download. bytes * 8 / ms = kilobits per second.
    void recordSegment(long bytes, long downloadMillis) {
        if (bytes <= 0 || downloadMillis <= 0) return;   // ignore cache hits reported as 0 ms, aborted downloads
        samples.addLast(bytes * 8.0 / downloadMillis);
        if (samples.size() > WINDOW) samples.removeFirst();
    }

    // Harmonic mean: one fast segment (CDN cache hit, burst) cannot inflate it.
    double estimateKbps() {
        if (samples.isEmpty()) return 0;
        double inv = 0;
        for (double s : samples) inv += 1.0 / s;
        return samples.size() / inv;
    }

    // Decide the rendition for the next segment.
    int chooseNext(double bufferSec) {
        if (samples.isEmpty() || bufferSec < PANIC_SEC) { current = 0; return current; }
        double budget = estimateKbps() * SAFETY;
        int target = 0;
        for (int i = 0; i < ladderKbps.length; i++) if (ladderKbps[i] <= budget) target = i;
        if (target < current) current = target;                       // down: immediately
        else if (target > current && bufferSec >= UPSWITCH_SEC) current = current + 1;  // up: one rung
        return current;
    }

    // bytes for a segment that took `ms` at `kbps`
    static long bytesAt(double kbps, long ms) { return (long) (kbps * ms / 8.0); }

    public static void main(String[] args) {
        int failed = 0;
        int[] ladder = {235, 750, 1750, 3000, 5800};   // kbps, 240p..1080p
        failed += check("rejects empty ladder", throwsIAE(new int[]{}));
        failed += check("rejects unsorted ladder", throwsIAE(new int[]{750, 235}));
        failed += check("rejects duplicate rungs", throwsIAE(new int[]{750, 750}));

        AbrController a = new AbrController(ladder);
        failed += check("no estimate yet", a.estimateKbps() == 0);
        failed += check("startup picks lowest", a.chooseNext(30) == 0);

        a.recordSegment(bytesAt(4000, 2000), 2000);
        failed += check("single sample estimate", Math.abs(a.estimateKbps() - 4000) < 1e-6);
        a.recordSegment(0, 100);
        a.recordSegment(1000, 0);
        failed += check("ignores bad samples", a.samples.size() == 1);

        AbrController h = new AbrController(ladder);
        for (int i = 0; i < 4; i++) h.recordSegment(bytesAt(2000, 2000), 2000);
        h.recordSegment(bytesAt(100_000, 2000), 2000);       // one cache-hit burst
        failed += check("harmonic mean resists spike", h.estimateKbps() < 2600);

        AbrController w = new AbrController(ladder);
        for (int i = 0; i < 5; i++) w.recordSegment(bytesAt(500, 2000), 2000);
        for (int i = 0; i < 5; i++) w.recordSegment(bytesAt(8000, 2000), 2000);
        failed += check("window keeps last 5", w.samples.size() == 5 && Math.abs(w.estimateKbps() - 8000) < 1e-6);

        AbrController u = new AbrController(ladder);
        for (int i = 0; i < 5; i++) u.recordSegment(bytesAt(10_000, 2000), 2000);
        failed += check("low buffer blocks upswitch", u.chooseNext(8) == 0);
        failed += check("up one rung at a time", u.chooseNext(12) == 1 && u.chooseNext(12) == 2 && u.chooseNext(12) == 3 && u.chooseNext(12) == 4);
        failed += check("stays at top", u.chooseNext(20) == 4);
        for (int i = 0; i < 5; i++) u.recordSegment(bytesAt(1000, 2000), 2000);
        failed += check("downswitch is immediate", u.chooseNext(20) == 1);   // 1000*0.8=800 -> 750
        failed += check("panic drops to lowest", u.chooseNext(3) == 0);

        AbrController edge = new AbrController(ladder);
        for (int i = 0; i < 5; i++) edge.recordSegment(bytesAt(2187.5, 8000), 8000);   // 2187.5*0.8 = 1750 exactly
        edge.chooseNext(15); 
        failed += check("budget boundary inclusive", edge.chooseNext(15) == 2);

        AbrController one = new AbrController(new int[]{400});
        one.recordSegment(bytesAt(50, 1000), 1000);
        failed += check("single-rung ladder", one.chooseNext(30) == 0);

        // Large: 2000-segment bandwidth trace. Never climbs more than one rung per
        // decision, never picks above budget, and ends at the top on a fast link.
        AbrController sim = new AbrController(ladder);
        Random r = new Random(3);
        double buffer = 0;
        boolean ok = true;
        int prev = 0;
        for (int s = 0; s < 2000 && ok; s++) {
            double bw = (s / 200) % 2 == 0 ? 600 + r.nextDouble() * 400 : 6000 + r.nextDouble() * 4000;
            if (s >= 1900) bw = 20_000;
            int q = sim.chooseNext(buffer);
            if (q > prev + 1) ok = false;
            if (buffer >= PANIC_SEC && q > prev && ladder[q] > sim.estimateKbps() * SAFETY + 1e-9) ok = false;
            prev = q;
            double segSec = 4.0;
            long ms = (long) Math.max(1, ladder[q] * segSec / bw * 1000);
            sim.recordSegment(bytesAt(ladder[q] * segSec / (ms / 1000.0), ms), ms);
            buffer = Math.max(0, buffer - ms / 1000.0) + segSec;
            buffer = Math.min(buffer, 30);
        }
        failed += check("large trace invariants", ok && prev == 4);
        System.exit(failed == 0 ? 0 : 1);
    }

    static boolean throwsIAE(int[] ladder) {
        try { new AbrController(ladder); return false; } catch (IllegalArgumentException e) { return true; }
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
