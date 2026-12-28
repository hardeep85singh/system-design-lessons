import java.util.*;

public class RaftCore {
    public static void main(String[] args) {
        int failed = 0;

        // ---------- RequestVote ----------
        Node n = new Node(5, 1, 1, 2, 2);          // currentTerm 5, log terms [1,1,2,2]
        failed += check("vote: stale term rejected", !n.requestVote(4, 7, 10, 9) && n.currentTerm == 5);
        failed += check("vote: up-to-date candidate granted", n.requestVote(5, 7, 4, 2) && n.votedFor == 7);
        failed += check("vote: second candidate same term rejected", !n.requestVote(5, 8, 9, 3));
        failed += check("vote: same candidate retry granted (idempotent)", n.requestVote(5, 7, 4, 2));
        failed += check("vote: higher term clears vote and adopts term", n.requestVote(6, 8, 4, 2) && n.currentTerm == 6 && n.votedFor == 8);
        Node m = new Node(3, 1, 1, 3);             // last term 3, last index 3
        failed += check("vote: longer log with older last term rejected", !m.requestVote(4, 2, 10, 2) && m.currentTerm == 4 && m.votedFor == null);
        failed += check("vote: shorter log with newer last term granted", m.requestVote(4, 3, 1, 4));
        Node e = new Node(0);
        failed += check("vote: empty logs, first candidate granted", e.requestVote(1, 1, 0, 0));
        Node s = new Node(2, 1, 2);
        failed += check("vote: same last term but shorter log rejected", !s.requestVote(3, 9, 1, 2));

        // ---------- AppendEntries ----------
        Node f = new Node(1);
        failed += check("append: heartbeat on empty log", f.appendEntries(1, 0, 0, new long[]{}, 0) && f.lastIndex() == 0);
        failed += check("append: stale leader rejected", new Node(3).appendEntries(2, 0, 0, new long[]{2}, 0) == false);
        Node g = new Node(2, 1, 1);
        failed += check("append: prev index beyond end rejected", !g.appendEntries(2, 5, 1, new long[]{2}, 0));
        failed += check("append: prev term mismatch rejected", !g.appendEntries(2, 2, 2, new long[]{2}, 0));
        failed += check("append: matching prev appends", g.appendEntries(2, 2, 1, new long[]{2, 2}, 0) && g.terms().equals(List.of(1L, 1L, 2L, 2L)));
        Node h = new Node(3, 1, 1, 2, 2, 2);     // follower has stale term-2 tail
        boolean ok = h.appendEntries(3, 2, 1, new long[]{3}, 0);
        failed += check("append: conflicting entry truncates the tail", ok && h.terms().equals(List.of(1L, 1L, 3L)));
        Node d = new Node(2, 1, 2, 2, 2);
        boolean ok2 = d.appendEntries(2, 1, 1, new long[]{2}, 0);   // delayed old RPC, entry already present
        failed += check("append: duplicate/old RPC does not truncate later entries", ok2 && d.terms().equals(List.of(1L, 2L, 2L, 2L)));
        Node c = new Node(2, 1, 1, 1);
        c.appendEntries(2, 3, 1, new long[]{2}, 10);
        failed += check("append: commit = min(leaderCommit, last new entry)", c.commitIndex == 4);
        c.appendEntries(2, 1, 1, new long[]{}, 2);
        failed += check("append: commit index never decreases", c.commitIndex == 4);
        Node t = new Node(1, 1);
        t.appendEntries(4, 1, 1, new long[]{}, 0);
        failed += check("append: newer term adopted, vote cleared", t.currentTerm == 4 && t.votedFor == null);

        // ---------- Leader commit rule ----------
        // 5 nodes, leader term 4, leader log [1,2,4]; matchIndex includes leader itself.
        long[] log = {1, 2, 4};
        failed += check("commit: Figure 8 - old-term entry on majority not committed",
                leaderCommit(log, new int[]{3, 2, 2, 1, 1}, 4, 0) == 0);
        failed += check("commit: current-term entry on majority commits everything before it",
                leaderCommit(log, new int[]{3, 3, 3, 1, 1}, 4, 0) == 3);
        failed += check("commit: no majority, no change", leaderCommit(new long[]{4, 4}, new int[]{2, 2, 0, 0, 0}, 4, 0) == 0);
        failed += check("commit: single node cluster commits own entries", leaderCommit(new long[]{1, 1}, new int[]{2}, 1, 0) == 2);
        failed += check("commit: never goes below old commit", leaderCommit(new long[]{1, 2}, new int[]{2, 0, 0}, 2, 1) == 1);
        failed += check("commit: even cluster needs strict majority (3 of 4)",
                leaderCommit(new long[]{1, 1}, new int[]{2, 2, 0, 0}, 1, 0) == 0
                        && leaderCommit(new long[]{1, 1}, new int[]{2, 2, 2, 0}, 1, 0) == 2);

        // ---------- larger case ----------
        int N = 20_000;
        long[] big = new long[N];
        for (int i = 0; i < N; i++) big[i] = 1 + i / 5000;   // terms 1..4
        Node L = new Node(4);
        boolean bok = L.appendEntries(4, 0, 0, big, 15_000);
        long[] tail = new long[100];
        Arrays.fill(tail, 5);
        boolean bok2 = L.appendEntries(5, 15_000, 3, tail, 15_050);
        failed += check("large: bulk append then truncate-and-replace",
                bok && bok2 && L.lastIndex() == 15_100 && L.termAt(15_000) == 3 && L.termAt(15_001) == 5 && L.commitIndex == 15_050);
        int[] match = new int[7];
        Arrays.fill(match, 15_100);
        match[5] = 10; match[6] = 10;
        long[] leaderLog = new long[15_100];
        for (int i = 0; i < 15_100; i++) leaderLog[i] = L.termAt(i + 1);
        failed += check("large: commit at majority match", leaderCommit(leaderLog, match, 5, 0) == 15_100);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    // One Raft node's persistent state plus commitIndex. Log is 1-based; index 0 is a sentinel with term 0.
    static final class Node {
        long currentTerm;
        Integer votedFor = null;
        final ArrayList<Long> log = new ArrayList<>();
        int commitIndex = 0;

        Node(long currentTerm, long... entryTerms) {
            this.currentTerm = currentTerm;
            log.add(0L);
            for (long t : entryTerms) log.add(t);
        }

        int lastIndex() { return log.size() - 1; }
        long termAt(int i) { return log.get(i); }
        List<Long> terms() { return log.subList(1, log.size()); }

        // Any RPC with a newer term: adopt it and forget the vote (step down to follower).
        private void observeTerm(long term) {
            if (term > currentTerm) {
                currentTerm = term;
                votedFor = null;
            }
        }

        // RequestVote receiver. Returns true if the vote is granted.
        boolean requestVote(long term, int candidateId, int lastLogIndex, long lastLogTerm) {
            if (term < currentTerm) return false;
            observeTerm(term);
            if (votedFor != null && votedFor != candidateId) return false;
            long myLastTerm = termAt(lastIndex());
            boolean upToDate = lastLogTerm > myLastTerm
                    || (lastLogTerm == myLastTerm && lastLogIndex >= lastIndex());
            if (!upToDate) return false;
            votedFor = candidateId;
            return true;
        }

        // AppendEntries receiver. entries[i] is the term of the entry at prevLogIndex + 1 + i.
        boolean appendEntries(long term, int prevLogIndex, long prevLogTerm, long[] entries, int leaderCommit) {
            if (term < currentTerm) return false;
            observeTerm(term);
            if (prevLogIndex > lastIndex() || termAt(prevLogIndex) != prevLogTerm) return false;
            for (int i = 0; i < entries.length; i++) {
                int idx = prevLogIndex + 1 + i;
                if (idx <= lastIndex()) {
                    if (termAt(idx) == entries[i]) continue;          // already have it
                    log.subList(idx, log.size()).clear();             // conflict: drop it and everything after
                }
                log.add(entries[i]);
            }
            int lastNew = prevLogIndex + entries.length;
            if (leaderCommit > commitIndex) commitIndex = Math.max(commitIndex, Math.min(leaderCommit, lastNew));
            return true;
        }
    }

    // Leader commit rule. leaderLog[i] is the term of entry i+1. matchIndex has one slot per server,
    // the leader's own slot included. Returns the new commitIndex: the largest N > oldCommit replicated
    // on a strict majority whose entry is from currentTerm, else oldCommit.
    static int leaderCommit(long[] leaderLog, int[] matchIndex, long currentTerm, int oldCommit) {
        int[] sorted = matchIndex.clone();
        Arrays.sort(sorted);
        int majority = matchIndex.length / 2 + 1;
        int replicated = sorted[matchIndex.length - majority];   // highest index held by a majority
        for (int idx = Math.min(replicated, leaderLog.length); idx > oldCommit; idx--) {
            if (leaderLog[idx - 1] == currentTerm) return idx;
            if (leaderLog[idx - 1] < currentTerm) break;          // older terms below; cannot commit by counting
        }
        return oldCommit;
    }
}
