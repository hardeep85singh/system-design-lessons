import java.util.*;

public class ChatLab {
    public static void main(String[] args) {
        int failed = 0;

        ChatServer s = new ChatServer();
        s.createConversation("dm", List.of("alice", "bob"));
        failed += check("empty sync", s.sync("dm", "bob", 0, 10), List.of());
        failed += check("first seq is 1", s.send("dm", "alice", "c1", "hi"), 1L);
        failed += check("second seq is 2", s.send("dm", "bob", "c9", "yo"), 2L);
        failed += check("retry with same client id is idempotent", s.send("dm", "alice", "c1", "hi"), 1L);
        failed += check("log has no duplicate", s.sync("dm", "bob", 0, 10), List.of("1:alice:hi", "2:bob:yo"));
        failed += check("same client id, other sender is new", s.send("dm", "bob", "c1", "ok"), 3L);
        failed += check("non-member cannot send", s.send("dm", "eve", "x", "spam"), -1L);
        failed += check("sync after cursor with limit", s.sync("dm", "alice", 1, 1), List.of("2:bob:yo"));

        s.createConversation("other", List.of("alice", "carol"));
        failed += check("seq is per conversation", s.send("other", "carol", "k", "hey"), 1L);

        failed += check("1:1 sent", s.status("dm", 1), "SENT");
        s.ackDelivered("dm", "bob", 1);
        failed += check("1:1 delivered", s.status("dm", 1), "DELIVERED");
        s.ackRead("dm", "bob", 1);
        failed += check("1:1 read", s.status("dm", 1), "READ");
        failed += check("unknown seq", s.status("dm", 99), "UNKNOWN");

        s.createConversation("grp", List.of("a", "b", "c"));
        for (int i = 0; i < 5; i++) s.send("grp", "a", "m" + i, "t" + i);
        s.ackDelivered("grp", "b", 5);
        failed += check("group: one of two recipients is not enough", s.status("grp", 3), "SENT");
        s.ackDelivered("grp", "c", 4);
        failed += check("group: watermark covers earlier seqs", s.status("grp", 3), "DELIVERED");
        failed += check("group: seq 5 not yet delivered to c", s.status("grp", 5), "SENT");
        s.ackDelivered("grp", "c", 2);
        failed += check("watermark never moves back", s.status("grp", 4), "DELIVERED");
        s.ackRead("grp", "b", 5);
        s.ackRead("grp", "c", 5);
        failed += check("read implies delivered", s.status("grp", 5), "READ");
        failed += check("sender's own ack is not needed", s.status("grp", 1), "READ");

        ClientInbox in = new ClientInbox();
        failed += check("in order release", in.receive(1), List.of(1L));
        failed += check("gap holds message", in.receive(3), List.of());
        failed += check("missing seq reported", in.firstMissing(), 2L);
        failed += check("duplicate in buffer dropped", in.receive(3), List.of());
        failed += check("fill gap releases run", in.receive(2), List.of(2L, 3L));
        failed += check("old duplicate dropped", in.receive(1), List.of());
        failed += check("no gap", in.firstMissing(), -1L);

        ChatServer big = new ChatServer();
        List<String> members = new ArrayList<>();
        for (int i = 0; i < 50; i++) members.add("u" + i);
        big.createConversation("g", members);
        for (int i = 0; i < 10_000; i++) big.send("g", "u" + (i % 50), "id" + i, "x");
        long cursor = 0; int total = 0;
        while (true) {
            List<String> page = big.sync("g", "u1", cursor, 1000);
            if (page.isEmpty()) break;
            total += page.size();
            cursor = Long.parseLong(page.get(page.size() - 1).split(":")[0]);
        }
        failed += check("large: paged sync sees all", total, 10_000);
        ClientInbox rev = new ClientInbox();
        int released = 0;
        for (long q = 10_000; q >= 2; q--) released += rev.receive(q).size();
        failed += check("large: nothing released before seq 1", released, 0);
        failed += check("large: seq 1 releases everything", rev.receive(1).size(), 10_000);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, Object got, Object want) {
        boolean ok = Objects.equals(String.valueOf(got), String.valueOf(want));
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : " got " + got + " want " + want));
        return ok ? 0 : 1;
    }
}

class ChatServer {
    record Msg(long seq, String sender, String text) {}
    private static final class Conv {
        final Set<String> members; final List<Msg> log = new ArrayList<>();
        final Map<String, Long> byClientId = new HashMap<>();   // sender|clientMsgId -> seq
        final Map<String, Long> delivered = new HashMap<>(), read = new HashMap<>();
        Conv(Collection<String> m) { members = new LinkedHashSet<>(m); }
    }
    private final Map<String, Conv> convs = new HashMap<>();

    void createConversation(String id, List<String> members) { convs.put(id, new Conv(members)); }

    long send(String conv, String sender, String clientMsgId, String text) {
        Conv c = convs.get(conv);
        if (c == null || !c.members.contains(sender)) return -1;
        String k = sender + "|" + clientMsgId;
        Long existing = c.byClientId.get(k);
        if (existing != null) return existing;
        long seq = c.log.size() + 1;            // single sequencer per conversation
        c.log.add(new Msg(seq, sender, text));
        c.byClientId.put(k, seq);
        return seq;
    }

    List<String> sync(String conv, String user, long afterSeq, int limit) {
        Conv c = convs.get(conv);
        List<String> out = new ArrayList<>();
        if (c == null || !c.members.contains(user)) return out;
        for (long q = Math.max(afterSeq, 0) + 1; q <= c.log.size() && out.size() < limit; q++) {
            Msg m = c.log.get((int) q - 1);
            out.add(m.seq() + ":" + m.sender() + ":" + m.text());
        }
        return out;
    }

    void ackDelivered(String conv, String user, long seq) { convs.get(conv).delivered.merge(user, seq, Math::max); }

    void ackRead(String conv, String user, long seq) {
        Conv c = convs.get(conv);
        c.read.merge(user, seq, Math::max);
        c.delivered.merge(user, seq, Math::max);  // read implies delivered
    }

    String status(String conv, long seq) {
        Conv c = convs.get(conv);
        if (c == null || seq < 1 || seq > c.log.size()) return "UNKNOWN";
        String sender = c.log.get((int) seq - 1).sender();
        boolean allRead = true, allDelivered = true;
        for (String m : c.members) {
            if (m.equals(sender)) continue;
            if (c.read.getOrDefault(m, 0L) < seq) allRead = false;
            if (c.delivered.getOrDefault(m, 0L) < seq) allDelivered = false;
        }
        return allRead ? "READ" : allDelivered ? "DELIVERED" : "SENT";
    }
}

class ClientInbox {
    private long lastContiguous = 0;
    private final TreeSet<Long> pending = new TreeSet<>();

    List<Long> receive(long seq) {
        List<Long> out = new ArrayList<>();
        if (seq <= lastContiguous || !pending.add(seq)) return out;   // duplicate
        while (!pending.isEmpty() && pending.first() == lastContiguous + 1) {
            lastContiguous = pending.pollFirst();
            out.add(lastContiguous);
        }
        return out;
    }

    long firstMissing() { return pending.isEmpty() ? -1 : lastContiguous + 1; }
}
