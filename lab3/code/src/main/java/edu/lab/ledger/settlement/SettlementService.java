package edu.lab.ledger.settlement;

import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.AccountingService;
import edu.lab.ledger.entry.AccountingService.Effect;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

@Service
public class SettlementService {
    public record Transfer(long payer, long receiver, long cents) {
    }

    private record Preview(long id, boolean distribution) {
    }

    private record Item(long id, long entry, int version) {
    }

    private record Obligation(long id, long payer, long receiver, long amount) {
    }

    private record Payment(long id, long amount, int version, String status, Obligation obligation) {
    }

    private final Store store;
    private final PermissionService permissions;
    private final FundService fund;

    public SettlementService(Store store, PermissionService permissions, FundService fund) {
        this.store = store;
        this.permissions = permissions;
        this.fund = fund;
    }

    public boolean inProgress(long ledger) {
        return store.number("""
                SELECT COUNT(*) FROM preview p LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND s.id IS NULL
                """, ledger) > 0;
    }

    public long create(long ledger, long actor, LocalDate from, LocalDate through) {
        permissions.writable(ledger, actor);
        RuleViolation.require(from == null || through == null || !from.isAfter(through), "结算日期范围无效");
        RuleViolation.require(!inProgress(ledger), "此账本已有正在处理的结算，请先完成该预览");
        LocalDate start = from == null ? LocalDate.of(1900, 1, 1) : from;
        LocalDate end = through == null ? LocalDate.of(9999, 12, 31) : through;
        long pending = store.number("""
                SELECT COUNT(*) FROM ledger_entry e JOIN entry_version v
                ON v.entry_id=e.id AND v.version_no=e.current_version
                WHERE e.ledger_id=? AND e.status='PENDING' AND CAST(v.event_at AS DATE) BETWEEN ? AND ?
                """, ledger, start, end);
        RuleViolation.require(pending == 0, "选定范围内有待审核收支");
        long changes = store.number("""
                SELECT COUNT(*) FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id
                WHERE e.ledger_id=? AND c.status='PENDING' AND (
                    c.scope_day BETWEEN ? AND ?
                    OR EXISTS (SELECT 1 FROM accounting_item i WHERE i.entry_id=e.id
                               AND i.active AND i.settlement_id IS NULL AND CAST(i.booked_at AS DATE) BETWEEN ? AND ?)
                )
                """, ledger, start, end, start, end);
        RuleViolation.require(changes == 0, "选定范围关联待审核变更");
        List<Item> items = store.list("""
                SELECT i.id, e.id, e.current_version FROM accounting_item i JOIN ledger_entry e ON e.id=i.entry_id
                WHERE i.ledger_id=? AND i.active AND i.settlement_id IS NULL AND CAST(i.booked_at AS DATE) BETWEEN ? AND ?
                ORDER BY i.id
                """, (rs, row) -> new Item(rs.getLong(1), rs.getLong(2), rs.getInt(3)), ledger, start, end);
        RuleViolation.require(!items.isEmpty(), "该范围没有可结算的账务");
        long preview = createHeader(ledger, actor, from, through, "REGULAR", null, null);
        Map<Long, Effect> totals = new TreeMap<>();
        for (Item item : items) {
            store.update("INSERT INTO preview_item(preview_id, item_id, entry_id, version_no) VALUES (?, ?, ?, ?)",
                    preview, item.id(), item.entry(), item.version());
            store.list("""
                    SELECT account_id, claim, advanced, share FROM account_effect WHERE item_id=?
                    """, (rs, row) -> {
                        AccountingService.merge(totals, rs.getLong(1),
                                new Effect(rs.getLong(2), rs.getLong(3), rs.getLong(4)));
                        return rs.getLong(1);
                    }, item.id());
        }
        totals.forEach((account, effect) -> snapshot(preview, account, effect));
        Map<Long, Long> claims = new TreeMap<>();
        totals.forEach((account, effect) -> claims.put(account, effect.claim()));
        List<Transfer> transfers = net(claims);
        long needed = transfers.stream().filter(t -> t.payer() == FundService.PUBLIC).mapToLong(Transfer::cents).sum();
        RuleViolation.require(fund.cash(ledger) >= needed, "当前公共余额不足以覆盖本次退款返还");
        transfers.forEach(transfer -> saveTransfer(preview, transfer));
        return preview;
    }

    public long distribute(long ledger, long actor, Long user) {
        permissions.owner(ledger, actor);
        RuleViolation.require(!inProgress(ledger), "请先完成正在处理的结算");
        long cash = fund.cash(ledger);
        List<Long> members = store.list("""
                SELECT id FROM membership WHERE ledger_id=? AND exited_at IS NULL ORDER BY id
                """, (rs, row) -> rs.getLong(1), ledger);
        Long membership = user == null ? null : permissions.member(ledger, user).id();
        Map<Long, Long> allocation = Money.distributeFund(cash, members);
        RuleViolation.require(cash > 0 && (membership == null || allocation.get(membership) > 0),
                "没有可分配的公共结余");
        if (membership != null) {
            RuleViolation.require(store.number("""
                    SELECT COUNT(*) FROM preview WHERE ledger_id=? AND distribution_for=?
                    """, ledger, membership) == 0, "该成员的退出结余已分配，请批准退出");
        }
        long preview = createHeader(ledger, actor, null, null, "DISTRIBUTION", membership, cash);
        if (user == null) {
            RuleViolation.require(store.number("""
                    SELECT COUNT(*) FROM accounting_item WHERE ledger_id=? AND active AND settlement_id IS NULL
                    """, ledger) == 0, "清算全部公共结余前，请先结束尚未结算的账务");
        }
        allocation.forEach((member, amount) -> {
            long account = store.number("SELECT user_id FROM membership WHERE id=?", member);
            boolean selected = membership == null || member.equals(membership);
            snapshot(preview, account, new Effect(selected ? amount : 0, 0, amount));
            if (selected && amount > 0) {
                saveTransfer(preview, new Transfer(FundService.PUBLIC, account, amount));
            }
        });
        return preview;
    }

    public long recordPayment(long ledger, long actor, long obligationId, String amount, String note) {
        var book = permissions.writable(ledger, actor);
        Obligation obligation = obligation(ledger, obligationId);
        requirePayer(book.ownerId(), actor, obligation);
        long value = Money.cents(amount);
        RuleViolation.require(value <= obligation.amount() - registered(obligation.id(), null),
                "登记金额超过剩余可登记金额");
        return store.insert("""
                INSERT INTO payment(obligation_id, amount, registered_by, registered_at, status, note)
                VALUES (?, ?, ?, ?, 'PENDING', ?)
                """, obligation.id(), value, actor, store.now(), Inputs.required(note, 300, "付款依据"));
    }

    public long revisePayment(long ledger, long actor, long paymentId, int version, String amount, String note) {
        var book = permissions.writable(ledger, actor);
        Payment payment = payment(ledger, paymentId);
        requirePayer(book.ownerId(), actor, payment.obligation());
        requirePending(payment, version);
        long value = Money.cents(amount);
        RuleViolation.require(value <= payment.obligation().amount() - registered(payment.obligation().id(), paymentId),
                "更正金额超过剩余可登记金额");
        String why = Inputs.required(note, 300, "更正理由及付款依据");
        store.update("""
                UPDATE payment SET amount=?, note=?, status='PENDING', version_no=version_no + 1 WHERE id=?
                """, value, why, payment.id());
        store.log(ledger, actor, "PAYMENT_VERSION", "payment:" + payment.id(), "SUCCESS", why,
                Money.yuan(payment.amount()) + " → " + Money.yuan(value), null);
        return payment.id();
    }

    public long dispute(long ledger, long actor, long paymentId, int version, String reason) {
        var book = permissions.writable(ledger, actor);
        Payment payment = payment(ledger, paymentId);
        requireReceiver(book.ownerId(), actor, payment.obligation());
        requirePending(payment, version);
        RuleViolation.require("PENDING".equals(payment.status()), "已有异议，请等付款人核对更正");
        String why = Inputs.required(reason, 300, "异议理由");
        store.update("UPDATE payment SET status='DISPUTED', version_no=version_no + 1 WHERE id=?", payment.id());
        store.log(ledger, actor, "PAYMENT_DISPUTED", "payment:" + payment.id(), "SUCCESS", why,
                "登记版本 " + version, null);
        return payment.id();
    }

    public long confirm(long ledger, long actor, long paymentId, int version) {
        var book = permissions.writable(ledger, actor);
        var prior = store.first("""
                SELECT r.id, r.receiver_id FROM receipt r JOIN payment t ON t.id=r.payment_id
                JOIN obligation o ON o.id=t.obligation_id JOIN preview p ON p.id=o.preview_id
                WHERE p.ledger_id=? AND r.payment_id=?
                """, (rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)}, ledger, paymentId);
        if (prior.isPresent()) {
            long[] saved = prior.orElseThrow();
            RuleViolation.require(saved[1] == actor, "只有原确认收款人可获取该处理结果");
            return saved[0];
        }
        Payment payment = payment(ledger, paymentId);
        requireReceiver(book.ownerId(), actor, payment.obligation());
        requirePending(payment, version);
        RuleViolation.require("PENDING".equals(payment.status()), "有异议的登记须先更正");
        Obligation obligation = payment.obligation();
        RuleViolation.require(payment.amount() <= obligation.amount() - confirmed(obligation.id()),
                "确认金额超过未清余额");
        boolean distribution = fund.distributionInProgress(ledger);
        long receipt = store.insert("""
                INSERT INTO receipt(payment_id, receiver_id, confirmed_at, amount) VALUES (?, ?, ?, ?)
                """, payment.id(), actor, store.now(), payment.amount());
        store.update("UPDATE payment SET status='CONFIRMED' WHERE id=?", payment.id());
        if (obligation.payer() == FundService.PUBLIC) {
            fund.post(ledger, null, receipt, distribution ? "DISTRIBUTION" : "SETTLEMENT_OUT",
                    -payment.amount(), actor, "到账确认 #" + receipt);
        }
        if (obligation.receiver() == FundService.PUBLIC) {
            fund.post(ledger, null, receipt, "SETTLEMENT_IN", payment.amount(), actor, "到账确认 #" + receipt);
        }
        return receipt;
    }

    public long finalizePreview(long ledger, long actor, long id) {
        permissions.writable(ledger, actor);
        Preview preview = store.get("SELECT kind FROM preview WHERE ledger_id=? AND id=?",
                (rs, row) -> new Preview(id, "DISTRIBUTION".equals(rs.getString(1))), ledger, id);
        var prior = store.first("SELECT id FROM settlement WHERE preview_id=?", (rs, row) -> rs.getLong(1), id);
        if (prior.isPresent()) {
            return prior.orElseThrow();
        }
        long unpaid = store.number("""
                SELECT COUNT(*) FROM obligation o WHERE o.preview_id=? AND o.amount <> COALESCE((
                    SELECT SUM(r.amount) FROM payment t JOIN receipt r ON r.payment_id=t.id WHERE t.obligation_id=o.id
                ), 0)
                """, id);
        RuleViolation.require(unpaid == 0, "所有对应收款人确认结清后才能生成正式单");
        long invalid = store.number("""
                SELECT COUNT(*) FROM preview_item pi JOIN accounting_item i ON i.id=pi.item_id
                JOIN ledger_entry e ON e.id=pi.entry_id
                WHERE pi.preview_id=? AND (NOT i.active OR i.settlement_id IS NOT NULL
                    OR e.current_version<>pi.version_no OR e.status<>'APPROVED')
                """, id);
        RuleViolation.require(invalid == 0, "固定账务范围已经变化");
        long official = store.insert("INSERT INTO settlement(preview_id, settled_by, settled_at) VALUES (?, ?, ?)",
                preview.id(), actor, store.now());
        if (!preview.distribution()) {
            store.update("""
                    UPDATE accounting_item SET settlement_id=? WHERE id IN (
                        SELECT item_id FROM preview_item WHERE preview_id=?
                    )
                    """, official, id);
            store.update("""
                    UPDATE ledger_entry SET settlement_id=? WHERE settlement_id IS NULL AND id IN (
                        SELECT i.entry_id FROM accounting_item i JOIN preview_item pi ON pi.item_id=i.id
                        WHERE pi.preview_id=? AND i.change_id IS NULL
                    )
                    """, official, id);
        }
        return official;
    }

    public boolean hasOpenObligation(long ledger, long user) {
        return store.number("""
                SELECT COUNT(*) FROM obligation o JOIN preview p ON p.id=o.preview_id
                LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND s.id IS NULL AND (o.payer_id=? OR o.receiver_id=?)
                """, ledger, user, user) > 0;
    }

    private long createHeader(long ledger, long actor, LocalDate from, LocalDate through, String kind,
                              Long distributionFor, Long cash) {
        return store.insert("""
                INSERT INTO preview(ledger_id, created_by, created_at, from_day, through_day, kind,
                                    distribution_for, cash_snapshot) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, ledger, actor, store.now(), from, through, kind, distributionFor, cash);
    }

    private void snapshot(long preview, long account, Effect effect) {
        store.update("""
                INSERT INTO preview_member(preview_id, account_id, advanced, share, claim) VALUES (?, ?, ?, ?, ?)
                """, preview, account, effect.advanced(), effect.share(), effect.claim());
    }

    private void saveTransfer(long preview, Transfer transfer) {
        store.update("INSERT INTO obligation(preview_id, payer_id, receiver_id, amount) VALUES (?, ?, ?, ?)",
                preview, transfer.payer(), transfer.receiver(), transfer.cents());
    }

    private Obligation obligation(long ledger, long id) {
        return store.get("""
                SELECT o.payer_id, o.receiver_id, o.amount FROM obligation o JOIN preview p ON p.id=o.preview_id
                LEFT JOIN settlement s ON s.preview_id=p.id WHERE p.ledger_id=? AND o.id=? AND s.id IS NULL
                """, (rs, row) -> new Obligation(id, rs.getLong(1), rs.getLong(2), rs.getLong(3)), ledger, id);
    }

    private Payment payment(long ledger, long id) {
        return store.get("""
                SELECT t.amount, t.version_no, t.status, o.id, o.payer_id, o.receiver_id, o.amount
                FROM payment t JOIN obligation o ON o.id=t.obligation_id JOIN preview p ON p.id=o.preview_id
                LEFT JOIN settlement s ON s.preview_id=p.id WHERE p.ledger_id=? AND t.id=? AND s.id IS NULL
                """, (rs, row) -> new Payment(id, rs.getLong(1), rs.getInt(2), rs.getString(3),
                new Obligation(rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7))), ledger, id);
    }

    private long registered(long obligation, Long exclude) {
        return store.number("""
                SELECT COALESCE(SUM(amount), 0) FROM payment
                WHERE obligation_id=? AND id IS DISTINCT FROM ?
                """, obligation, exclude);
    }

    private long confirmed(long obligation) {
        return store.number("""
                SELECT COALESCE(SUM(r.amount), 0) FROM receipt r JOIN payment t ON t.id=r.payment_id
                WHERE t.obligation_id=?
                """, obligation);
    }

    private static void requirePending(Payment payment, int version) {
        RuleViolation.require(payment.version() == version && !"CONFIRMED".equals(payment.status()),
                "付款登记已变化或已确认，请刷新");
    }

    private static void requirePayer(long owner, long actor, Obligation obligation) {
        long payer = obligation.payer() == FundService.PUBLIC ? owner : obligation.payer();
        RuleViolation.require(payer == actor, "只有付款人可登记或更正付款");
    }

    private static void requireReceiver(long owner, long actor, Obligation obligation) {
        long receiver = obligation.receiver() == FundService.PUBLIC ? owner : obligation.receiver();
        RuleViolation.require(receiver == actor, "只有对应收款人可以确认到账或提出异议");
    }

    public static List<Transfer> net(Map<Long, Long> claims) {
        RuleViolation.require(claims.values().stream().mapToLong(Long::longValue).sum() == 0, "结算差额不平衡");
        var ordered = new TreeMap<>(claims);
        var debtors = ordered.entrySet().stream().filter(e -> e.getValue() < 0).iterator();
        var creditors = ordered.entrySet().stream().filter(e -> e.getValue() > 0).iterator();
        List<Transfer> result = new ArrayList<>();
        if (!debtors.hasNext()) {
            return result;
        }
        var debtor = debtors.next();
        var creditor = creditors.next();
        long owed = -debtor.getValue();
        long due = creditor.getValue();
        while (owed > 0 && due > 0) {
            long amount = Math.min(owed, due);
            result.add(new Transfer(debtor.getKey(), creditor.getKey(), amount));
            owed -= amount;
            due -= amount;
            if (owed == 0 && debtors.hasNext()) {
                debtor = debtors.next();
                owed = -debtor.getValue();
            }
            if (due == 0 && creditors.hasNext()) {
                creditor = creditors.next();
                due = creditor.getValue();
            }
        }
        return result;
    }
}
