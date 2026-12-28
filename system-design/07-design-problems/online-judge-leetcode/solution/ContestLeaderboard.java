import java.util.*;
import java.util.function.BooleanSupplier;

public class ContestLeaderboard {
    // ---------- tests ----------
    public static void main(String[] args) {
        int failed = 0;

        failed += check("empty contest has empty standings", () ->
                new ContestLeaderboard(240, 20).standings(false).isEmpty());

        failed += check("single accept: penalty is the accept minute", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 30, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 30)));
        });

        failed += check("wrong attempts before accept add 20 each", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(2, "ann", "A", 20, Verdict.TLE);
            b.record(3, "ann", "A", 50, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 90)));
        });

        failed += check("compile errors are free", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 5, Verdict.CE);
            b.record(2, "ann", "A", 10, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 10)));
        });

        failed += check("attempts after the first accept are ignored", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 10, Verdict.AC);
            b.record(2, "ann", "A", 20, Verdict.WA);
            b.record(3, "ann", "A", 30, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 10)));
        });

        failed += check("wrong attempts on an unsolved problem cost nothing", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 10, Verdict.AC);
            b.record(2, "ann", "B", 15, Verdict.WA);
            b.record(3, "ann", "B", 16, Verdict.RE);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 10)));
        });

        failed += check("more solved beats lower penalty; zero-solved users are listed", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "bob", "A", 100, Verdict.AC);
            b.record(2, "bob", "B", 200, Verdict.AC);
            b.record(3, "ann", "A", 1, Verdict.AC);
            b.record(4, "cat", "A", 5, Verdict.WA);
            return b.standings(false).equals(List.of(
                    new Row(1, "bob", 2, 300), new Row(2, "ann", 1, 1), new Row(3, "cat", 0, 0)));
        });

        failed += check("ties share a rank (1,1,3) and list by name", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "zed", "A", 40, Verdict.AC);
            b.record(2, "amy", "A", 20, Verdict.WA);
            b.record(3, "amy", "A", 20, Verdict.AC);
            b.record(4, "kim", "A", 41, Verdict.AC);
            return b.standings(false).equals(List.of(
                    new Row(1, "amy", 1, 40), new Row(1, "zed", 1, 40), new Row(3, "kim", 1, 41)));
        });

        failed += check("verdicts arriving out of order are ordered by submission", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(2, "ann", "A", 12, Verdict.AC);   // judged first
            b.record(1, "ann", "A", 10, Verdict.WA);   // slow test case, judged later
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 32)));
        });

        failed += check("same minute: lower submission id came first", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(5, "ann", "A", 10, Verdict.WA);
            b.record(4, "ann", "A", 10, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 10)));
        });

        failed += check("duplicate delivery of a verdict is idempotent", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(2, "ann", "A", 30, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 50)));
        });

        failed += check("rejudge replaces the old verdict", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 20);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(2, "ann", "A", 30, Verdict.AC);
            b.record(1, "ann", "A", 10, Verdict.AC);   // tests were fixed; submission 1 is now accepted
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 10)));
        });

        failed += check("freeze hides results from the freeze minute on, admin view sees all", () -> {
            ContestLeaderboard b = new ContestLeaderboard(60, 20);
            b.record(1, "ann", "A", 30, Verdict.AC);
            b.record(2, "bob", "A", 59, Verdict.WA);
            b.record(3, "bob", "A", 60, Verdict.AC);
            b.record(4, "bob", "B", 70, Verdict.AC);
            List<Row> pub = b.standings(true);
            List<Row> admin = b.standings(false);
            return pub.equals(List.of(new Row(1, "ann", 1, 30), new Row(2, "bob", 0, 0)))
                    && admin.equals(List.of(new Row(1, "bob", 2, 150), new Row(2, "ann", 1, 30)));
        });

        failed += check("custom penalty per wrong attempt", () -> {
            ContestLeaderboard b = new ContestLeaderboard(240, 5);
            b.record(1, "ann", "A", 10, Verdict.WA);
            b.record(2, "ann", "A", 11, Verdict.MLE);
            b.record(3, "ann", "A", 12, Verdict.AC);
            return b.standings(false).equals(List.of(new Row(1, "ann", 1, 22)));
        });

        failed += check("large contest: 2,000 users, shuffled arrival, consistent ranking", () -> {
            ContestLeaderboard b = new ContestLeaderboard(300, 20);
            List<long[]> events = new ArrayList<>();
            long id = 0;
            for (int u = 0; u < 2000; u++) {
                int solved = u % 6;                       // user u solves the first (u % 6) of 5 problems
                for (int p = 0; p < 5; p++) {
                    // every problem gets one wrong attempt; solved ones then get an accept
                    events.add(new long[]{++id, u, p, 10 + p, 0});
                    if (p < solved) events.add(new long[]{++id, u, p, 20 + p + (u % 7), 1});
                }
            }
            Collections.shuffle(events, new Random(7));
            for (long[] e : events)
                b.record(e[0], String.format("u%04d", e[1]), "P" + e[2], (int) e[3], e[4] == 1 ? Verdict.AC : Verdict.WA);
            List<Row> s = b.standings(false);
            if (s.size() != 2000) return false;
            for (int i = 1; i < s.size(); i++) {
                Row a = s.get(i - 1), c = s.get(i);
                boolean tie = a.solved() == c.solved() && a.penalty() == c.penalty();
                boolean ordered = a.solved() > c.solved() || (a.solved() == c.solved() && a.penalty() < c.penalty())
                        || (tie && a.user().compareTo(c.user()) < 0);
                boolean rankOk = tie ? a.rank() == c.rank() : c.rank() == i + 1;
                if (!ordered || !rankOk) return false;
            }
            // u0005 solves 5: accepts at 20+p+5 = 25..29 => 135, plus 5 wrongs * 20 = 100 => 235
            // best possible: u%6==5 and u%7==0 (e.g. u0035): 20..24 => 110 + 100 = 210, rank 1
            Row u5 = s.stream().filter(r -> r.user().equals("u0005")).findFirst().orElseThrow();
            Row top = s.get(0);
            return u5.solved() == 5 && u5.penalty() == 235
                    && top.rank() == 1 && top.solved() == 5 && top.penalty() == 210 && top.user().equals("u0035")
                    && s.get(s.size() - 1).solved() == 0;
        });

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int check(String name, BooleanSupplier test) {
        boolean ok;
        try { ok = test.getAsBoolean(); }
        catch (RuntimeException ex) { System.out.println("FAIL " + name + ": " + ex); return 1; }
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    // ---------- types ----------
    // AC accepted; WA wrong answer; TLE time limit; MLE memory limit; RE runtime error; CE compile error.
    enum Verdict { AC, WA, TLE, MLE, RE, CE }
    record Row(int rank, String user, int solved, long penalty) {}
    record Submission(long id, String user, String problem, int minute, Verdict verdict) {}

    // ---------- the leaderboard (ICPC-style rules) ----------
    private final int freezeMinute;
    private final int penaltyPerWrong;
    private final Map<Long, Submission> byId = new HashMap<>();

    ContestLeaderboard(int freezeMinute, int penaltyPerWrong) {
        this.freezeMinute = freezeMinute;
        this.penaltyPerWrong = penaltyPerWrong;
    }

    // Record a judged submission. Verdicts may arrive in any order and may be delivered more than once.
    // Recording an id that already exists replaces its verdict (rejudge); recording the same data again changes nothing.
    void record(long submissionId, String user, String problem, int minute, Verdict verdict) {
        byId.put(submissionId, new Submission(submissionId, user, problem, minute, verdict));
    }

    // Standings. A problem is solved at its first AC in (minute, id) order; its penalty is that minute
    // plus penaltyPerWrong for every earlier non-CE attempt. Unsolved problems add nothing.
    // Sort: solved desc, penalty asc, user name asc. Equal (solved, penalty) share a rank (1,1,3).
    // publicView: ignore submissions with minute >= freezeMinute. Every user with any submission appears.
    List<Row> standings(boolean publicView) {
        Map<String, Map<String, List<Submission>>> grouped = new TreeMap<>();
        for (Submission s : byId.values()) {
            Map<String, List<Submission>> perProblem = grouped.computeIfAbsent(s.user(), u -> new HashMap<>());
            if (publicView && s.minute() >= freezeMinute) continue;
            perProblem.computeIfAbsent(s.problem(), p -> new ArrayList<>()).add(s);
        }
        Comparator<Submission> bySubmitOrder = Comparator.comparingInt(Submission::minute).thenComparingLong(Submission::id);
        List<Row> rows = new ArrayList<>();
        for (var userEntry : grouped.entrySet()) {
            int solved = 0;
            long penalty = 0;
            for (List<Submission> attempts : userEntry.getValue().values()) {
                attempts.sort(bySubmitOrder);
                int wrong = 0;
                for (Submission s : attempts) {
                    if (s.verdict() == Verdict.AC) {
                        solved++;
                        penalty += s.minute() + (long) wrong * penaltyPerWrong;
                        break;
                    }
                    if (s.verdict() != Verdict.CE) wrong++;
                }
            }
            rows.add(new Row(0, userEntry.getKey(), solved, penalty));
        }
        rows.sort(Comparator.comparingInt(Row::solved).reversed()
                .thenComparingLong(Row::penalty)
                .thenComparing(Row::user));
        List<Row> ranked = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            int rank = i + 1;
            if (i > 0) {
                Row prev = ranked.get(i - 1);
                if (prev.solved() == r.solved() && prev.penalty() == r.penalty()) rank = prev.rank();
            }
            ranked.add(new Row(rank, r.user(), r.solved(), r.penalty()));
        }
        return ranked;
    }
}
