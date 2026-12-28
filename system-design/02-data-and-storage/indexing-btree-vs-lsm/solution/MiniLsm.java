import java.util.*;
import java.util.function.BooleanSupplier;

public class MiniLsm {
    public static void main(String[] args) {
        int failed = 0;
        failed += run("empty store: get null, no runs, empty scan", () -> {
            LsmStore s = new LsmStore(4);
            return s.get("a") == null && s.runCount() == 0 && s.scan("a", "z").isEmpty();
        });
        failed += run("memtable: put, overwrite, get", () -> {
            LsmStore s = new LsmStore(4);
            s.put("k", "v1"); s.put("k", "v2");
            return "v2".equals(s.get("k")) && s.runCount() == 0 && s.lastGetRunsProbed() == 0;
        });
        failed += run("flush happens when memtable reaches the limit", () -> {
            LsmStore s = new LsmStore(2);
            s.put("a", "1"); s.put("b", "2");
            return s.runCount() == 1 && s.memtableSize() == 0 && "1".equals(s.get("a")) && s.lastGetRunsProbed() == 1;
        });
        failed += run("newest run wins and is probed first", () -> {
            LsmStore s = new LsmStore(1);
            s.put("k", "old");    // run 1
            s.put("k", "new");    // run 2 (newer)
            return s.runCount() == 2 && "new".equals(s.get("k")) && s.lastGetRunsProbed() == 1;
        });
        failed += run("tombstone in a newer run hides an older value", () -> {
            LsmStore s = new LsmStore(1);
            s.put("k", "v");
            s.delete("k");
            return s.runCount() == 2 && s.get("k") == null && s.scan("a", "z").isEmpty();
        });
        failed += run("tombstone still in memtable hides a flushed value", () -> {
            LsmStore s = new LsmStore(10);
            s.put("k", "v"); s.flush();
            s.delete("k");
            return s.get("k") == null && s.lastGetRunsProbed() == 0;
        });
        failed += run("delete of a missing key is harmless", () -> {
            LsmStore s = new LsmStore(2);
            s.delete("ghost");
            return s.get("ghost") == null;
        });
        failed += run("key-range pruning: runs whose [min,max] excludes the key are not probed", () -> {
            LsmStore s = new LsmStore(3);
            s.put("a", "1"); s.put("b", "2"); s.put("c", "3");   // run [a..c]
            s.put("x", "7"); s.put("y", "8"); s.put("z", "9");   // run [x..z], newer
            String y = s.get("y"); int py = s.lastGetRunsProbed();
            String b = s.get("b"); int pb = s.lastGetRunsProbed();
            String m = s.get("m"); int pm = s.lastGetRunsProbed();
            return "8".equals(y) && py == 1 && "2".equals(b) && pb == 1 && m == null && pm == 0;
        });
        failed += run("miss inside overlapping ranges probes every overlapping run", () -> {
            LsmStore s = new LsmStore(2);
            s.put("a", "1"); s.put("z", "1");   // run [a..z]
            s.put("b", "1"); s.put("y", "1");   // run [b..y]
            s.put("c", "1"); s.put("x", "1");   // run [c..x]
            return s.get("m") == null && s.lastGetRunsProbed() == 3;
        });
        failed += run("scan merges memtable and runs: sorted, newest wins, [from,to), no tombstones", () -> {
            LsmStore s = new LsmStore(2);
            s.put("a", "a1"); s.put("c", "c1");   // run
            s.put("b", "b1"); s.put("c", "c2");   // run (newer)
            s.delete("a");                        // memtable
            s.put("d", "d1");                     // memtable -> flush (limit 2)
            s.put("e", "e1");                     // memtable
            return s.scan("a", "e").equals(List.of("b=b1", "c=c2", "d=d1"));
        });
        failed += run("compaction: one run, shadowed versions and tombstones dropped", () -> {
            LsmStore s = new LsmStore(2);
            s.put("a", "1"); s.put("b", "1");
            s.put("a", "2"); s.put("c", "1");
            s.delete("b"); s.put("d", "1");
            long before = s.entriesWritten();          // 6 entries flushed
            s.compact();
            return s.runCount() == 1 && "2".equals(s.get("a")) && s.get("b") == null && "1".equals(s.get("c"))
                && before == 6 && s.entriesWritten() == 6 + 3 && s.scan("a", "z").equals(List.of("a=2", "c=1", "d=1"));
        });
        failed += run("compaction of fully deleted data leaves no runs", () -> {
            LsmStore s = new LsmStore(1);
            s.put("a", "1"); s.delete("a");
            s.compact();
            return s.runCount() == 0 && s.get("a") == null;
        });
        failed += run("write amplification: 100 keys flushed then compacted = 2.0", () -> {
            LsmStore s = new LsmStore(10);
            for (int i = 0; i < 100; i++) s.put(String.format("k%03d", i), "v");
            s.compact();
            return s.runCount() == 1 && s.entriesWritten() == 200 && Math.abs(s.entriesWritten() / 100.0 - 2.0) < 1e-9;
        });
        failed += run("large: 50,000 keys, read amp before and after compaction", () -> {
            LsmStore s = new LsmStore(1000);
            int n = 50_000;
            for (int i = 0; i < n; i++) { int k = (int) ((i * 7919L) % n); s.put(String.format("%06d", k), "v" + k); }
            boolean ok = s.runCount() == 50;
            String miss = s.get("025000x"); int before = s.lastGetRunsProbed();   // absent key mid-range
            s.compact();
            String v = s.get("012345");
            String miss2 = s.get("025000x"); int after = s.lastGetRunsProbed();
            return ok && miss == null && before > 40 && s.runCount() == 1 && "v12345".equals(v)
                && miss2 == null && after == 1;
        });
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int run(String name, BooleanSupplier t) {
        try {
            boolean ok = t.getAsBoolean();
            System.out.println((ok ? "PASS " : "FAIL ") + name);
            return ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
    }
}

// A toy LSM tree: a memtable plus immutable sorted runs (SSTables), newest first.
class LsmStore {
    static final String TOMBSTONE = new String("<tombstone>"); // compare with ==

    private final int memtableLimit;
    private TreeMap<String, String> memtable = new TreeMap<>();
    private final List<TreeMap<String, String>> runs = new ArrayList<>(); // index 0 = newest
    private long written = 0;   // entries written to "disk" by flushes and compactions
    private int probed = 0;     // runs searched by the last get

    LsmStore(int memtableLimit) { this.memtableLimit = memtableLimit; }

    int runCount() { return runs.size(); }
    int memtableSize() { return memtable.size(); }
    long entriesWritten() { return written; }
    int lastGetRunsProbed() { return probed; }

    void put(String key, String value) {
        memtable.put(key, value);
        if (memtable.size() >= memtableLimit) flush();
    }

    // A delete is a write of a tombstone; the old value stays in older runs until compaction.
    void delete(String key) {
        memtable.put(key, TOMBSTONE);
        if (memtable.size() >= memtableLimit) flush();
    }

    // Turn the memtable into a new newest run (if non-empty); count entries written.
    void flush() {
        if (memtable.isEmpty()) return;
        runs.add(0, memtable);
        written += memtable.size();
        memtable = new TreeMap<>();
    }

    // Memtable first, then runs newest to oldest. Skip a run (without counting it) when the key
    // is outside that run's [firstKey, lastKey]. Count each run actually searched in lastGetRunsProbed.
    // A tombstone means "deleted": return null and stop.
    String get(String key) {
        probed = 0;
        if (memtable.containsKey(key)) {
            String v = memtable.get(key);
            return v == TOMBSTONE ? null : v;
        }
        for (TreeMap<String, String> run : runs) {
            if (key.compareTo(run.firstKey()) < 0 || key.compareTo(run.lastKey()) > 0) continue;
            probed++;
            if (run.containsKey(key)) {
                String v = run.get(key);
                return v == TOMBSTONE ? null : v;
            }
        }
        return null;
    }

    // Live "key=value" entries with from <= key < to, ascending, newest version of each key.
    List<String> scan(String from, String to) {
        TreeMap<String, String> merged = new TreeMap<>();
        for (int i = runs.size() - 1; i >= 0; i--) merged.putAll(runs.get(i).subMap(from, true, to, false)); // oldest first
        merged.putAll(memtable.subMap(from, true, to, false));                                               // newest last
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : merged.entrySet())
            if (e.getValue() != TOMBSTONE) out.add(e.getKey() + "=" + e.getValue());
        return out;
    }

    // Full compaction: merge every run into one (newest version wins). Because the result is the
    // oldest data there is, tombstones can be dropped. Count surviving entries as written.
    // The memtable is not touched. If nothing survives, leave no runs.
    void compact() {
        TreeMap<String, String> merged = new TreeMap<>();
        for (int i = runs.size() - 1; i >= 0; i--) merged.putAll(runs.get(i));
        merged.values().removeIf(v -> v == TOMBSTONE);
        runs.clear();
        if (!merged.isEmpty()) runs.add(merged);
        written += merged.size();
    }
}
