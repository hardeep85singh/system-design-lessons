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
    // Suggested state per conversation: members, an append-only log, a map
    // "sender|clientMsgId" -> seq for idempotency, and delivered/read watermarks per member.

    void createConversation(String id, List<String> members) {
        // TODO
    }

    // Assign the next per-conversation seq (starting at 1). Same sender + clientMsgId returns the
    // original seq without appending. Non-members get -1.
    long send(String conv, String sender, String clientMsgId, String text) {
        // TODO
        return 0;
    }

    // Messages with seq > afterSeq, oldest first, at most limit, formatted "seq:sender:text".
    List<String> sync(String conv, String user, long afterSeq, int limit) {
        // TODO
        return new ArrayList<>();
    }

    // Watermarks only move forward. Read implies delivered.
    void ackDelivered(String conv, String user, long seq) {
        // TODO
    }

    void ackRead(String conv, String user, long seq) {
        // TODO
    }

    // READ if every member except the sender has read >= seq, else DELIVERED if all delivered >= seq,
    // else SENT. UNKNOWN for a seq that does not exist.
    String status(String conv, long seq) {
        // TODO
        return "TODO";
    }
}

class ClientInbox {
    // Release messages to the UI strictly in seq order starting at 1; buffer gaps; drop duplicates.
    List<Long> receive(long seq) {
        // TODO
        return new ArrayList<>();
    }

    // Lowest seq the client is waiting for while it holds buffered messages, or -1 if no gap.
    long firstMissing() {
        // TODO
        return 0;
    }
}
