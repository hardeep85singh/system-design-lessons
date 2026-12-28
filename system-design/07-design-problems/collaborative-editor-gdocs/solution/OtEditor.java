import java.util.*;
import java.util.function.BooleanSupplier;

public class OtEditor {
    public static void main(String[] args) {
        int failed = 0;
        failed += test("apply: insert into empty doc, delete, noop", () ->
            apply("", ins(0, 'a', 1)).equals("a")
            && apply("abc", del(1, 1)).equals("ac")
            && apply("abc", NOOP).equals("abc")
            && apply("abc", ins(3, 'd', 1)).equals("abcd"));
        failed += test("apply: out-of-range positions throw IllegalArgumentException", () ->
            throwsIAE(() -> apply("ab", ins(3, 'x', 1))) && throwsIAE(() -> apply("ab", del(2, 1)))
            && throwsIAE(() -> apply("", del(0, 1))) && throwsIAE(() -> apply("ab", ins(-1, 'x', 1))));
        failed += test("insert vs insert at different positions", () ->
            transform(ins(1, 'x', 1), ins(3, 'y', 2)).equals(ins(1, 'x', 1))
            && transform(ins(3, 'y', 2), ins(1, 'x', 1)).equals(ins(4, 'y', 2)));
        failed += test("insert vs insert at the same position: lower site id goes left", () ->
            transform(ins(2, 'x', 1), ins(2, 'y', 2)).equals(ins(2, 'x', 1))
            && transform(ins(2, 'y', 2), ins(2, 'x', 1)).equals(ins(3, 'y', 2)));
        failed += test("insert vs delete, both orders", () ->
            transform(ins(5, 'x', 1), del(2, 2)).equals(ins(4, 'x', 1))      // delete before: shift left
            && transform(ins(2, 'x', 1), del(2, 2)).equals(ins(2, 'x', 1))   // same spot: insert stays
            && transform(del(2, 2), ins(2, 'x', 1)).equals(del(3, 2))        // insert at/before: shift right
            && transform(del(1, 2), ins(4, 'x', 1)).equals(del(1, 2)));
        failed += test("delete vs delete: same char twice becomes a noop (duplicate)", () ->
            transform(del(3, 1), del(3, 2)).equals(NOOP)
            && transform(del(4, 1), del(1, 2)).equals(del(3, 1))
            && transform(del(1, 1), del(4, 2)).equals(del(1, 1))
            && transform(NOOP, del(0, 2)).equals(NOOP)
            && transform(ins(0, 'z', 1), NOOP).equals(ins(0, 'z', 1)));
        failed += test("TP1 fuzz: both orders converge for 20,000 random concurrent pairs", () -> {
            Random r = new Random(7);
            for (int i = 0; i < 20_000; i++) {
                String d = randomDoc(r, r.nextInt(6));
                Op a = randomOp(r, d, 1), b = randomOp(r, d, 2);
                String x = apply(apply(d, a), transform(b, a));
                String y = apply(apply(d, b), transform(a, b));
                if (!x.equals(y)) { System.out.println("  diverged on " + d + " " + a + " " + b); return false; }
            }
            return true;
        });
        failed += test("server: op based on an old revision is transformed over newer history", () -> {
            Server s = new Server("abc");
            s.receive(0, ins(0, 'X', 1));        // Xabc   rev 1
            s.receive(1, del(3, 1));             // Xab    rev 2
            Op t = s.receive(0, ins(3, '!', 2)); // client 2 saw "abc", typed after 'c'
            return s.doc().equals("Xab!") && s.revision() == 3 && t.equals(ins(3, '!', 2));
        });
        failed += test("server: duplicate concurrent delete is stored as a noop", () -> {
            Server s = new Server("hello");
            s.receive(0, del(4, 1));
            Op t = s.receive(0, del(4, 2));
            return s.doc().equals("hell") && t.equals(NOOP) && s.revision() == 2;
        });
        failed += test("server: base revision in the future or negative throws", () -> {
            Server s = new Server("");
            return throwsIAE(() -> s.receive(1, ins(0, 'a', 1))) && throwsIAE(() -> s.receive(-1, ins(0, 'a', 1)));
        });
        failed += test("simulation: 3 clients, 3,000 events, all replicas converge", () -> simulate(3, 3_000, 11));
        failed += test("simulation: 10 clients, 30,000 events, all replicas converge", () -> simulate(10, 30_000, 99));
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------------
    // One-character operations. type: 'i' insert ch at pos, 'd' delete char at pos, 'n' noop.
    record Op(char type, int pos, char ch, int site) {
        public String toString() { return type == 'n' ? "noop" : type + "(" + pos + (type == 'i' ? ",'" + ch + "'" : "") + ",s" + site + ")"; }
    }
    static final Op NOOP = new Op('n', 0, '\0', 0);
    static final Op ACK = new Op('a', -1, '\0', -1);   // used only by the provided client/network
    static Op ins(int pos, char ch, int site) { return new Op('i', pos, ch, site); }
    static Op del(int pos, int site) { return new Op('d', pos, '\0', site); }

    // Apply op to doc. Insert allows 0..len, delete allows 0..len-1; otherwise IllegalArgumentException.
    static String apply(String doc, Op op) {
        switch (op.type()) {
            case 'n': return doc;
            case 'i':
                if (op.pos() < 0 || op.pos() > doc.length()) throw new IllegalArgumentException("insert at " + op.pos() + " in length " + doc.length());
                return doc.substring(0, op.pos()) + op.ch() + doc.substring(op.pos());
            case 'd':
                if (op.pos() < 0 || op.pos() >= doc.length()) throw new IllegalArgumentException("delete at " + op.pos() + " in length " + doc.length());
                return doc.substring(0, op.pos()) + doc.substring(op.pos() + 1);
            default: throw new IllegalArgumentException("bad op " + op);
        }
    }

    // Return a' such that a' has the effect of a on a document where b has already been applied.
    // Ties between inserts at the same position: the lower site id ends up on the left.
    static Op transform(Op a, Op b) {
        if (a.type() == 'n' || b.type() == 'n') return a;
        if (a.type() == 'i' && b.type() == 'i') {
            if (a.pos() < b.pos() || (a.pos() == b.pos() && a.site() < b.site())) return a;
            return ins(a.pos() + 1, a.ch(), a.site());
        }
        if (a.type() == 'i') {                       // b is a delete
            return a.pos() <= b.pos() ? a : ins(a.pos() - 1, a.ch(), a.site());
        }
        if (b.type() == 'i') {                       // a is a delete
            return a.pos() < b.pos() ? a : del(a.pos() + 1, a.site());
        }
        if (a.pos() < b.pos()) return a;             // both deletes
        if (a.pos() > b.pos()) return del(a.pos() - 1, a.site());
        return NOOP;
    }

    // Central server: the single source of order (like Google Docs / Jupiter).
    static final class Server {
        private String doc;
        private final List<Op> history = new ArrayList<>();
        Server(String initial) { doc = initial; }
        String doc() { return doc; }
        int revision() { return history.size(); }
        Op historyAt(int i) { return history.get(i); }

        // op was created against revision baseRev. Transform it past every later op, apply, log, return it.
        Op receive(int baseRev, Op op) {
            if (baseRev < 0 || baseRev > history.size()) throw new IllegalArgumentException("bad base revision " + baseRev);
            for (int i = baseRev; i < history.size(); i++) op = transform(op, history.get(i));
            doc = apply(doc, op);
            history.add(op);
            return op;
        }
    }

    // ---------------------------------------------------------------------
    // Provided: a client with one op in flight and a buffer (the Jupiter / Google Wave scheme),
    // and a deterministic network. These only call your apply, transform and Server.receive.
    static final class Client {
        final int site;
        String doc;
        int rev;                                   // server ops this client has incorporated
        Op inflight;                               // sent, not yet acknowledged
        final List<Op> buffer = new ArrayList<>(); // typed while waiting for the ack
        final Deque<int[]> toServerBase = new ArrayDeque<>();
        final Deque<Op> toServer = new ArrayDeque<>();
        final Deque<Op> fromServer = new ArrayDeque<>();   // ACK element = ack of our own op

        Client(int site, String doc) { this.site = site; this.doc = doc; }

        void local(Op op) {
            doc = apply(doc, op);
            if (inflight == null) send(op); else buffer.add(op);
        }
        void send(Op op) { inflight = op; toServer.add(op); toServerBase.add(new int[]{rev}); }

        void deliver() {
            Op op = fromServer.poll();
            if (op == ACK) {                       // ack
                rev++;
                inflight = null;
                if (!buffer.isEmpty()) send(buffer.remove(0));
                return;
            }
            if (inflight != null) {
                Op o = transform(op, inflight);
                inflight = transform(inflight, op);
                op = o;
            }
            for (int i = 0; i < buffer.size(); i++) {
                Op o = transform(op, buffer.get(i));
                buffer.set(i, transform(buffer.get(i), op));
                op = o;
            }
            doc = apply(doc, op);
            rev++;
        }
    }

    static boolean simulate(int nClients, int events, long seed) {
        Random r = new Random(seed);
        String start = "collab";
        Server server = new Server(start);
        List<Client> cs = new ArrayList<>();
        for (int i = 0; i < nClients; i++) cs.add(new Client(i + 1, start));
        for (int e = 0; e < events; e++) {
            Client c = cs.get(r.nextInt(nClients));
            int what = r.nextInt(3);
            if (what == 0) c.local(randomOp(r, c.doc, c.site));
            else if (what == 1 && !c.toServer.isEmpty()) toServer(server, cs, c);
            else if (!c.fromServer.isEmpty()) c.deliver();
        }
        boolean moved = true;                      // drain the network
        while (moved) {
            moved = false;
            for (Client c : cs) {
                while (!c.toServer.isEmpty()) { toServer(server, cs, c); moved = true; }
                while (!c.fromServer.isEmpty()) { c.deliver(); moved = true; }
            }
        }
        for (Client c : cs) {
            if (!c.doc.equals(server.doc()) || c.rev != server.revision()) {
                System.out.println("  client " + c.site + " has \"" + c.doc + "\" server has \"" + server.doc() + "\"");
                return false;
            }
        }
        return true;
    }

    static void toServer(Server server, List<Client> cs, Client from) {
        Op op = from.toServer.poll();
        int base = from.toServerBase.poll()[0];
        Op t = server.receive(base, op);
        for (Client c : cs) c.fromServer.add(c == from ? ACK : t);
    }

    static String randomDoc(Random r, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append((char) ('a' + r.nextInt(26)));
        return sb.toString();
    }

    static Op randomOp(Random r, String doc, int site) {
        if (doc.isEmpty() || r.nextInt(3) > 0) return ins(r.nextInt(doc.length() + 1), (char) ('A' + r.nextInt(26)), site);
        return del(r.nextInt(doc.length()), site);
    }

    static boolean throwsIAE(Runnable run) {
        try { run.run(); return false; } catch (IllegalArgumentException e) { return true; }
    }

    static int test(String name, BooleanSupplier t) {
        boolean ok;
        String extra = "";
        try { ok = t.getAsBoolean(); } catch (RuntimeException e) { ok = false; extra = " (" + e + ")"; }
        System.out.println((ok ? "PASS " : "FAIL ") + name + extra);
        return ok ? 0 : 1;
    }
}
