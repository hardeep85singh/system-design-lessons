import java.util.*;

public class PaymentLedger {
    public static void main(String[] args) {
        int failed = 0;
        Ledger l = new Ledger();

        // invalid shapes are rejected and NOT remembered under the key
        failed += check("empty entries", l.post("k0", null, List.of()).status().equals("INVALID"));
        failed += check("single entry", l.post("k0", null, List.of(e("cash", 100))).status().equals("INVALID"));
        failed += check("zero-amount entry", l.post("k0", null, List.of(e("a", 0), e("b", 0))).status().equals("INVALID"));
        failed += check("unbalanced", l.post("k1", "p1", List.of(e("psp_clearing", 10_000), e("merchant_payable", -9_000))).status().equals("UNBALANCED"));
        failed += check("rejected posts move no money", l.balance("psp_clearing") == 0 && l.balance("merchant_payable") == 0);

        // a card payment of 100.00 with a 3.00 fee: debits positive, credits negative, sum zero
        List<Entry> pay = List.of(e("psp_clearing", 10_000), e("merchant_payable", -9_700), e("fee_revenue", -300));
        Result r1 = l.post("k1", "p1", pay); // same key as the failed unbalanced attempt: allowed
        failed += check("posted after a rejected try with the same key", r1.status().equals("POSTED"));
        failed += check("balances", l.balance("psp_clearing") == 10_000 && l.balance("merchant_payable") == -9_700 && l.balance("fee_revenue") == -300);

        // retries
        Result r2 = l.post("k1", "p1", pay);
        failed += check("replay returns the same transaction", r2.status().equals("REPLAYED") && r2.txnId().equals(r1.txnId()));
        failed += check("replay moves no money", l.balance("psp_clearing") == 10_000);
        failed += check("same key, different amount -> CONFLICT", l.post("k1", "p1", List.of(e("psp_clearing", 5), e("x", -5))).status().equals("CONFLICT"));
        failed += check("same key, different psp ref -> CONFLICT", l.post("k1", "p999", pay).status().equals("CONFLICT"));
        failed += check("unknown account has zero balance", l.balance("nobody") == 0);

        // a partial refund of 20.00 is a NEW transaction (the ledger is append-only)
        Result ref = l.post("k2", null, List.of(e("merchant_payable", 2_000), e("psp_clearing", -2_000)));
        failed += check("refund posted with new id", ref.status().equals("POSTED") && !ref.txnId().equals(r1.txnId()));
        failed += check("balances after refund", l.balance("psp_clearing") == 8_000 && l.balance("merchant_payable") == -7_700);
        failed += check("same account twice in one transaction nets out", l.post("k3", null, List.of(e("a", 50), e("a", 25), e("b", -75))).status().equals("POSTED") && l.balance("a") == 75);
        failed += check("trial balance is zero", l.trialBalance() == 0);

        // reconciliation against the PSP settlement report (pspRef -> amount settled)
        Ledger rec = new Ledger();
        rec.post("a", "p1", List.of(e("psp_clearing", 1_000), e("merchant_payable", -1_000)));
        rec.post("b", "p2", List.of(e("psp_clearing", 2_000), e("merchant_payable", -2_000)));
        rec.post("c", "p3", List.of(e("psp_clearing", 3_000), e("merchant_payable", -2_900), e("fee_revenue", -100)));
        rec.post("d", null, List.of(e("ops", 7), e("cash", -7))); // internal, no PSP ref: ignored
        Map<String, Long> report = new HashMap<>();
        report.put("p1", 1_000L);   // matches
        report.put("p3", 2_900L);   // PSP says 29.00, ledger says 30.00
        report.put("p9", 500L);     // PSP settled something we never recorded
        failed += check("reconcile finds all three kinds", rec.reconcile(report).equals(
                List.of("AMOUNT_MISMATCH:p3", "MISSING_IN_LEDGER:p9", "MISSING_IN_PSP:p2")));
        failed += check("reconcile clean", rec.reconcile(Map.of("p1", 1_000L, "p2", 2_000L, "p3", 3_000L)).isEmpty());
        failed += check("reconcile empty ledger vs empty report", new Ledger().reconcile(Map.of()).isEmpty());

        // large: 20,000 payments, every one retried, then reconciled
        Ledger big = new Ledger();
        Map<String, Long> settled = new HashMap<>();
        int posted = 0, replayed = 0;
        for (int i = 0; i < 20_000; i++) {
            long amt = 100 + (i % 977);
            long fee = amt * 3 / 100;
            List<Entry> en = List.of(e("psp_clearing", amt), e("merchant_payable", -(amt - fee)), e("fee_revenue", -fee));
            if (big.post("key" + i, "ref" + i, en).status().equals("POSTED")) posted++;
            if (big.post("key" + i, "ref" + i, en).status().equals("REPLAYED")) replayed++;
            if (i != 4_242) settled.put("ref" + i, amt);
        }
        failed += check("large: 20,000 posted, 20,000 replayed", posted == 20_000 && replayed == 20_000);
        failed += check("large: trial balance zero", big.trialBalance() == 0);
        failed += check("large: one missing settlement found", big.reconcile(settled).equals(List.of("MISSING_IN_PSP:ref4242")));

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static Entry e(String account, long amount) { return new Entry(account, amount); }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    /** One leg of a transaction. Amount in minor units (cents): positive = debit, negative = credit. */
    record Entry(String account, long amount) {}

    /** status: POSTED, REPLAYED, CONFLICT, UNBALANCED or INVALID; txnId set for POSTED and REPLAYED. */
    record Result(String status, String txnId) {}

    /**
     * Append-only double-entry ledger with idempotency keys.
     * Balances are a materialised view of the journal; nothing is ever updated in place.
     */
    static final class Ledger {
        private record Txn(String id, String key, String pspRef, List<Entry> entries) {}

        private final List<Txn> journal = new ArrayList<>();
        private final Map<String, Txn> byKey = new HashMap<>();
        private final Map<String, Long> balances = new HashMap<>();

        Result post(String idemKey, String pspRef, List<Entry> entries) {
            Txn prev = byKey.get(idemKey);
            if (prev != null) {
                boolean same = prev.entries().equals(entries) && Objects.equals(prev.pspRef(), pspRef);
                return same ? new Result("REPLAYED", prev.id()) : new Result("CONFLICT", null);
            }
            // Validation failures are not stored under the key (like Stripe v1): the client may fix and retry.
            if (entries.size() < 2) return new Result("INVALID", null);
            long sum = 0;
            for (Entry en : entries) {
                if (en.amount() == 0) return new Result("INVALID", null);
                sum += en.amount();
            }
            if (sum != 0) return new Result("UNBALANCED", null);

            // In a database these three writes are one transaction: journal rows, key row, balance rows.
            Txn t = new Txn("txn-" + (journal.size() + 1), idemKey, pspRef, List.copyOf(entries));
            journal.add(t);
            byKey.put(idemKey, t);
            for (Entry en : entries) balances.merge(en.account(), en.amount(), Long::sum);
            return new Result("POSTED", t.id());
        }

        long balance(String account) { return balances.getOrDefault(account, 0L); }

        /** Sum of every account balance. Double entry guarantees 0. */
        long trialBalance() {
            long s = 0;
            for (long b : balances.values()) s += b;
            return s;
        }

        /** Compare transactions carrying a PSP reference with the PSP's settlement report.
         *  The ledger amount of a transaction is its total debits. Output is sorted. */
        List<String> reconcile(Map<String, Long> pspReport) {
            Map<String, Long> ours = new HashMap<>();
            for (Txn t : journal) {
                if (t.pspRef() == null) continue;
                long debits = 0;
                for (Entry en : t.entries()) if (en.amount() > 0) debits += en.amount();
                ours.merge(t.pspRef(), debits, Long::sum);
            }
            List<String> out = new ArrayList<>();
            for (var e : ours.entrySet()) {
                Long theirs = pspReport.get(e.getKey());
                if (theirs == null) out.add("MISSING_IN_PSP:" + e.getKey());
                else if (theirs.longValue() != e.getValue()) out.add("AMOUNT_MISMATCH:" + e.getKey());
            }
            for (String ref : pspReport.keySet()) if (!ours.containsKey(ref)) out.add("MISSING_IN_LEDGER:" + ref);
            Collections.sort(out);
            return out;
        }
    }
}
