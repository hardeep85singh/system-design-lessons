import java.util.*;
import java.util.function.*;

public class TxnCore {
    public static void main(String[] args) {
        int failed = 0;

        // ---------- 2PC coordinator decision ----------
        failed += check("2pc: all yes commits", decide(List.of(Vote.YES, Vote.YES, Vote.YES), 3) == Decision.COMMIT);
        failed += check("2pc: one no aborts", decide(List.of(Vote.YES, Vote.NO, Vote.YES), 3) == Decision.ABORT);
        failed += check("2pc: missing vote (timeout) aborts", decide(List.of(Vote.YES, Vote.YES), 3) == Decision.ABORT);
        failed += check("2pc: explicit timeout aborts", decide(List.of(Vote.YES, Vote.TIMEOUT, Vote.YES), 3) == Decision.ABORT);
        failed += check("2pc: zero participants commits trivially", decide(List.of(), 0) == Decision.COMMIT);
        failed += check("2pc: duplicate extra votes do not fake unanimity", decide(List.of(Vote.YES, Vote.YES, Vote.YES), 4) == Decision.ABORT);

        // ---------- cooperative termination for a PREPARED participant whose coordinator is gone ----------
        failed += check("term: a peer committed -> commit", terminate(List.of(PState.PREPARED, PState.COMMITTED)) == Outcome.COMMIT);
        failed += check("term: a peer aborted -> abort", terminate(List.of(PState.PREPARED, PState.ABORTED)) == Outcome.ABORT);
        failed += check("term: a peer never voted (INIT) -> safe to abort", terminate(List.of(PState.PREPARED, PState.INIT)) == Outcome.ABORT);
        failed += check("term: all peers prepared -> blocked", terminate(List.of(PState.PREPARED, PState.PREPARED)) == Outcome.BLOCKED);
        failed += check("term: unreachable peers count as unknown -> blocked", terminate(List.of(PState.UNKNOWN, PState.PREPARED)) == Outcome.BLOCKED);
        failed += check("term: no peers -> blocked", terminate(List.of()) == Outcome.BLOCKED);

        // ---------- saga orchestrator ----------
        List<String> log = new ArrayList<>();
        SagaResult ok = runSaga(List.of(
                step("reserve", log, true, 0), step("charge", log, true, 0), step("ship", log, true, 0)), 3);
        failed += check("saga: all steps succeed", ok.status == SagaStatus.COMPLETED
                && log.equals(List.of("do:reserve", "do:charge", "do:ship")));

        log.clear();
        SagaResult rb = runSaga(List.of(
                step("reserve", log, true, 0), step("charge", log, true, 0), step("ship", log, false, 0)), 3);
        failed += check("saga: failure compensates completed steps in reverse", rb.status == SagaStatus.COMPENSATED
                && log.equals(List.of("do:reserve", "do:charge", "do:ship", "undo:charge", "undo:reserve")));

        log.clear();
        SagaResult first = runSaga(List.of(step("reserve", log, false, 0), step("charge", log, true, 0)), 3);
        failed += check("saga: first step fails, nothing to compensate", first.status == SagaStatus.COMPENSATED
                && log.equals(List.of("do:reserve")));

        log.clear();
        SagaResult flaky = runSaga(List.of(step("reserve", log, true, 2), step("charge", log, false, 0)), 3);
        failed += check("saga: flaky compensation retried until success", flaky.status == SagaStatus.COMPENSATED
                && log.equals(List.of("do:reserve", "do:charge", "undo-fail:reserve", "undo-fail:reserve", "undo:reserve")));

        log.clear();
        SagaResult stuck = runSaga(List.of(step("a", log, true, 0), step("b", log, true, 99), step("c", log, false, 0)), 3);
        failed += check("saga: compensation that never succeeds -> STUCK, stops there", stuck.status == SagaStatus.STUCK
                && stuck.stuckAt.equals("b")
                && log.equals(List.of("do:a", "do:b", "do:c", "undo-fail:b", "undo-fail:b", "undo-fail:b")));

        log.clear();
        failed += check("saga: empty saga completes", runSaga(List.of(), 3).status == SagaStatus.COMPLETED && log.isEmpty());

        log.clear();
        List<Step> many = new ArrayList<>();
        for (int i = 0; i < 1000; i++) many.add(step("s" + i, log, i != 999, 0));
        SagaResult big = runSaga(many, 1);
        failed += check("saga: large saga compensates 999 steps in reverse", big.status == SagaStatus.COMPENSATED
                && log.size() == 1000 + 999 && log.get(1000).equals("undo:s998") && log.get(1998).equals("undo:s0"));

        // ---------- transactional outbox relay ----------
        List<Event> outbox = new ArrayList<>(List.of(new Event("e1"), new Event("e2"), new Event("e3")));
        List<String> broker = new ArrayList<>();
        int[] calls = {0};
        // publish: e2 is delivered but the ack is lost the first time (throws after appending)
        Predicate<Event> pub = ev -> {
            calls[0]++;
            broker.add(ev.id);
            if (ev.id.equals("e2") && calls[0] == 2) throw new RuntimeException("ack lost");
            return true;
        };
        int n1 = relay(outbox, pub);
        failed += check("outbox: stops at first unacked event, keeps order", n1 == 1 && outbox.get(0).published && !outbox.get(1).published && !outbox.get(2).published);
        int n2 = relay(outbox, pub);
        failed += check("outbox: retry republishes from first unacked", n2 == 2 && outbox.stream().allMatch(e -> e.published));
        failed += check("outbox: delivery is at-least-once (duplicate e2)", broker.equals(List.of("e1", "e2", "e2", "e3")));
        failed += check("outbox: idempotent consumer dedups by event id", dedup(broker).equals(List.of("e1", "e2", "e3")));
        failed += check("outbox: nothing left to relay", relay(outbox, pub) == 0);
        List<Event> nack = new ArrayList<>(List.of(new Event("x")));
        failed += check("outbox: publish returning false is not acked", relay(nack, e -> false) == 0 && !nack.get(0).published);

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    // ===== Two-phase commit =====
    enum Vote { YES, NO, TIMEOUT }
    enum Decision { COMMIT, ABORT }

    // Coordinator: COMMIT only if every one of the `participants` voted YES.
    // Fewer votes than participants means someone timed out.
    static Decision decide(List<Vote> votes, int participants) {
        if (votes.size() != participants) return Decision.ABORT;
        for (Vote v : votes) if (v != Vote.YES) return Decision.ABORT;
        return Decision.COMMIT;
    }

    enum PState { INIT, PREPARED, COMMITTED, ABORTED, UNKNOWN }
    enum Outcome { COMMIT, ABORT, BLOCKED }

    // Cooperative termination: I am PREPARED and cannot reach the coordinator.
    // I ask my peers. INIT means that peer never voted YES, so the coordinator cannot have committed.
    static Outcome terminate(List<PState> peers) {
        for (PState p : peers) if (p == PState.COMMITTED) return Outcome.COMMIT;
        for (PState p : peers) if (p == PState.ABORTED || p == PState.INIT) return Outcome.ABORT;
        return Outcome.BLOCKED;
    }

    // ===== Saga orchestrator =====
    interface Step {
        String name();
        boolean execute();      // true on success
        boolean compensate();   // true on success; must be idempotent
    }

    enum SagaStatus { COMPLETED, COMPENSATED, STUCK }

    record SagaResult(SagaStatus status, String stuckAt) {}

    // Run steps in order. If step k fails, compensate steps k-1 .. 0 in reverse order.
    // Each compensation is attempted up to maxAttempts times; if it never succeeds, stop and report STUCK.
    static SagaResult runSaga(List<Step> steps, int maxAttempts) {
        int done = 0;
        for (; done < steps.size(); done++) {
            if (!steps.get(done).execute()) break;
        }
        if (done == steps.size()) return new SagaResult(SagaStatus.COMPLETED, null);
        for (int i = done - 1; i >= 0; i--) {
            boolean ok = false;
            for (int a = 0; a < maxAttempts && !ok; a++) ok = steps.get(i).compensate();
            if (!ok) return new SagaResult(SagaStatus.STUCK, steps.get(i).name());
        }
        return new SagaResult(SagaStatus.COMPENSATED, null);
    }

    // Test helper: a step that logs, succeeds or fails, and whose compensation fails `compFailures` times first.
    static Step step(String name, List<String> log, boolean succeeds, int compFailures) {
        int[] left = {compFailures};
        return new Step() {
            public String name() { return name; }
            public boolean execute() { log.add("do:" + name); return succeeds; }
            public boolean compensate() {
                if (left[0] > 0) { left[0]--; log.add("undo-fail:" + name); return false; }
                log.add("undo:" + name);
                return true;
            }
        };
    }

    // ===== Transactional outbox =====
    static final class Event {
        final String id;
        boolean published = false;
        Event(String id) { this.id = id; }
    }

    // Publish unpublished events in order. Mark each published only after the publisher acks (returns true).
    // Stop at the first failure (false or exception) so order is preserved. Returns how many were marked.
    static int relay(List<Event> outbox, Predicate<Event> publish) {
        int n = 0;
        for (Event e : outbox) {
            if (e.published) continue;
            boolean acked;
            try {
                acked = publish.test(e);
            } catch (RuntimeException ex) {
                acked = false;
            }
            if (!acked) break;
            e.published = true;
            n++;
        }
        return n;
    }

    // Idempotent consumer: process each event id once, in first-seen order.
    static List<String> dedup(List<String> delivered) {
        return new ArrayList<>(new LinkedHashSet<>(delivered));
    }
}
