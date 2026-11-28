package edu.lab.ledger.entry;

import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

@Service
public class AccountingService {
    public record Effect(long claim, long advanced, long share) {
        public Effect plus(Effect other) {
            return new Effect(claim + other.claim, advanced + other.advanced, share + other.share);
        }

        public Effect negate() {
            return new Effect(-claim, -advanced, -share);
        }
    }

    public record Impact(long expense, long income, long rounding, Map<Long, Effect> accounts) {
    }

    private final Store store;
    private final FundService fund;

    public AccountingService(Store store, FundService fund) {
        this.store = store;
        this.fund = fund;
    }

    public Impact impact(EntryData data, Map<Long, Long> shares, long remaining) {
        Map<Long, Effect> accounts = new LinkedHashMap<>();
        if (data.kind() == EntryData.Kind.PUBLIC_INCOME) {
            return new Impact(0, remaining, 0, accounts);
        }
        if (data.kind() == EntryData.Kind.FUND_EXPENSE) {
            return new Impact(remaining, 0, 0, accounts);
        }
        merge(accounts, data.partyId(), new Effect(remaining, remaining, 0));
        shares.forEach((membership, amount) -> {
            long user = store.number("SELECT user_id FROM membership WHERE id=?", membership);
            merge(accounts, user, new Effect(-amount, 0, amount));
        });
        long rounding = Money.sum(shares) - remaining;
        merge(accounts, FundService.PUBLIC, new Effect(rounding, 0, 0));
        return new Impact(remaining, 0, rounding, accounts);
    }

    public Impact delta(Impact before, Impact after) {
        Map<Long, Effect> accounts = new LinkedHashMap<>(after.accounts());
        before.accounts().forEach((key, value) -> merge(accounts, key, value.negate()));
        return new Impact(after.expense() - before.expense(), after.income() - before.income(),
                after.rounding() - before.rounding(), accounts);
    }

    public Impact refund(EntryData data, Map<Long, Long> oldShares, Map<Long, Long> newShares,
                         long amount, long actualReceiver, long oldTotal) {
        Impact before = impact(data, oldShares, oldTotal);
        Impact after = impact(data, newShares, oldTotal - amount);
        Impact delta = delta(before, after);
        if (actualReceiver != data.partyId()) {
            merge(delta.accounts(), data.partyId(), new Effect(amount, amount, 0));
            merge(delta.accounts(), actualReceiver, new Effect(-amount, -amount, 0));
        }
        return delta;
    }

    public long post(long ledger, long entry, Long change, EntryData data, LocalDateTime eventAt, Impact impact) {
        long total = impact.accounts().values().stream().mapToLong(Effect::claim).sum();
        RuleViolation.require(total == 0, "账务影响不平衡");
        long item = store.insert("""
                INSERT INTO accounting_item(ledger_id, entry_id, change_id, booked_at, report_at, category, activity_id,
                                            expense, income, expected_fund)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ledger, entry, change, eventAt, data.eventAt(), data.category(), data.activityId(),
                impact.expense(), impact.income(), impact.rounding());
        impact.accounts().forEach((account, effect) -> store.update("""
                INSERT INTO account_effect(item_id, account_id, claim, advanced, share)
                VALUES (?, ?, ?, ?, ?)
                """, item, account, effect.claim(), effect.advanced(), effect.share()));
        return item;
    }

    public void postOriginal(long ledger, long actor, long entry, EntryData data) {
        long item = post(ledger, entry, null, data, data.eventAt(), impact(data, data.shares(), data.amount()));
        if (data.kind() == EntryData.Kind.FUND_EXPENSE) {
            fund.post(ledger, item, null, "FUND_EXPENSE", -data.amount(), actor, "公共资金支出已审核");
        }
    }

    public void reverseOriginal(long ledger, long actor, long entry, EntryData data) {
        if (data.kind() == EntryData.Kind.FUND_EXPENSE) {
            fund.post(ledger, null, null, "FUND_REVERSAL", data.amount(), actor, "原公共支出作废 #" + entry);
        }
        var receipt = store.first("""
                SELECT f.amount FROM fund_receipt r JOIN fund_flow f ON f.id=r.flow_id WHERE r.entry_id=?
                """, (rs, row) -> rs.getLong(1), entry);
        if (receipt.isPresent()) {
            fund.post(ledger, null, null, "INCOME_REVERSAL", -receipt.orElseThrow(), actor, "原公共收入作废 #" + entry);
        }
        store.update("UPDATE accounting_item SET active=FALSE WHERE entry_id=? AND active", entry);
    }

    public Map<Long, Long> outstanding(long ledger) {
        Map<Long, Long> balances = new TreeMap<>();
        store.list("""
                SELECT e.account_id, SUM(e.claim) FROM account_effect e JOIN accounting_item i ON i.id=e.item_id
                WHERE i.ledger_id=? AND i.active AND i.settlement_id IS NULL GROUP BY e.account_id
                """, (rs, row) -> {
                    balances.put(rs.getLong(1), rs.getLong(2));
                    return rs.getLong(1);
                }, ledger);
        store.list("""
                SELECT o.payer_id, o.receiver_id, r.amount
                FROM receipt r JOIN payment t ON t.id=r.payment_id JOIN obligation o ON o.id=t.obligation_id
                JOIN preview p ON p.id=o.preview_id LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND p.kind='REGULAR' AND s.id IS NULL
                """, (rs, row) -> {
                    balances.merge(rs.getLong(1), rs.getLong(3), Long::sum);
                    balances.merge(rs.getLong(2), -rs.getLong(3), Long::sum);
                    return rs.getLong(3);
                }, ledger);
        return balances;
    }

    public static void merge(Map<Long, Effect> accounts, long account, Effect effect) {
        accounts.merge(account, effect, Effect::plus);
    }
}
