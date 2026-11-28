package edu.lab.ledger.fund;

import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class FundService {
    public static final long PUBLIC = 0;

    private final Store store;
    private final PermissionService permissions;

    public FundService(Store store, PermissionService permissions) {
        this.store = store;
        this.permissions = permissions;
    }

    public long cash(long ledger) {
        return store.number("SELECT COALESCE(SUM(amount), 0) FROM fund_flow WHERE ledger_id=?", ledger);
    }

    public long expectedRounding(long ledger) {
        return store.number("""
                SELECT COALESCE(SUM(expected_fund), 0) FROM accounting_item WHERE ledger_id=? AND active
                """, ledger);
    }

    public long expectedIncome(long ledger) {
        return store.number("""
                SELECT COALESCE(SUM(i.income), 0)
                FROM accounting_item i LEFT JOIN fund_receipt r ON r.entry_id=i.entry_id
                WHERE i.ledger_id=? AND i.active AND r.entry_id IS NULL
                """, ledger);
    }

    public long available(long ledger) {
        long reserved = store.number("""
                SELECT COALESCE(SUM(o.amount - COALESCE((
                    SELECT SUM(r.amount) FROM payment t JOIN receipt r ON r.payment_id=t.id
                    WHERE t.obligation_id=o.id
                ), 0)), 0)
                FROM obligation o JOIN preview p ON p.id=o.preview_id
                LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND o.payer_id=0 AND s.id IS NULL
                """, ledger);
        return cash(ledger) - reserved;
    }

    public boolean distributionInProgress(long ledger) {
        return store.number("""
                SELECT COUNT(*) FROM preview p LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND p.kind='DISTRIBUTION' AND s.id IS NULL
                """, ledger) > 0;
    }

    public long post(long ledger, Long item, Long receipt, String source, long delta, long actor, String evidence) {
        RuleViolation.require(!distributionInProgress(ledger) || "DISTRIBUTION".equals(source),
                "公共结余正在分配，请先完成到账确认和结算");
        if (delta == 0) {
            return 0;
        }
        long balance = receipt == null ? available(ledger) : cash(ledger);
        RuleViolation.require(delta >= 0 || balance >= -delta, "公共资金实际可用余额不足");
        return store.insert("""
                INSERT INTO fund_flow(ledger_id, item_id, receipt_id, source, amount, actor_id, posted_at, evidence)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, ledger, item, receipt, source, delta, actor, store.now(), evidence);
    }

    public long receiveIncome(long ledger, long actor, long entry, String evidence) {
        permissions.owner(ledger, actor);
        String note = Inputs.required(evidence, 300, "到账依据");
        var prior = store.first("SELECT flow_id FROM fund_receipt WHERE entry_id=?",
                (rs, row) -> rs.getLong(1), entry);
        long item = store.get("""
                SELECT i.id FROM accounting_item i JOIN ledger_entry e ON e.id=i.entry_id
                WHERE i.ledger_id=? AND e.id=? AND i.active AND i.income>0 AND i.change_id IS NULL
                """, (rs, row) -> rs.getLong(1), ledger, entry);
        if (prior.isPresent()) {
            return prior.orElseThrow();
        }
        long amount = store.number("""
                SELECT COALESCE(SUM(income), 0) FROM accounting_item WHERE entry_id=? AND ledger_id=? AND active
                """, entry, ledger);
        RuleViolation.require(amount > 0, "没有待到账的公共收入");
        long flow = post(ledger, item, null, "PUBLIC_INCOME", amount, actor, note);
        store.update("INSERT INTO fund_receipt(entry_id, flow_id) VALUES (?, ?)", entry, flow);
        return flow;
    }

    public List<Map<String, Object>> flows(long ledger) {
        return store.rows("""
                SELECT f.id, f.source, f.amount, f.evidence, f.posted_at, u.display_name, f.item_id, f.receipt_id
                FROM fund_flow f JOIN app_user u ON u.id=f.actor_id
                WHERE f.ledger_id=? ORDER BY f.id DESC
                """, ledger);
    }
}
