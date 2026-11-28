package edu.lab.ledger.review;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.AccountingService;
import edu.lab.ledger.entry.EntryData;
import edu.lab.ledger.entry.EntryData.Entry;
import edu.lab.ledger.entry.EntryData.Status;
import edu.lab.ledger.entry.EntryService;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class ChangeService {
    public enum Kind {
        CORRECT, VOID, ADJUST, REFUND
    }

    public record Payload(EntryData replacement, Long merchantRefund, Long receiver, LocalDateTime receivedAt) {
    }

    private record Change(long id, long applicant, Entry entry, int version, long revision, Kind kind,
                          Status status, Payload payload) {
    }

    public record Position(EntryData basis, long remaining, Map<Long, Long> shares) {
    }

    private final Store store;
    private final EntryService entries;
    private final PermissionService permissions;
    private final AccountingService accounting;
    private final FundService fund;
    private final ObjectMapper json;

    public ChangeService(Store store, EntryService entries, PermissionService permissions,
                         AccountingService accounting, FundService fund, ObjectMapper json) {
        this.store = store;
        this.entries = entries;
        this.permissions = permissions;
        this.accounting = accounting;
        this.fund = fund;
        this.json = json;
    }

    public long submit(long ledger, long actor, long id, int version, Kind kind, EntryData.Draft draft,
                       String refundAmount, Long receiver, String receivedAt, String reason) {
        permissions.writable(ledger, actor);
        Entry entry = entries.get(ledger, id);
        EntryService.requireVersion(entry, version);
        checkEligible(entry, kind);
        Position current = position(entry);
        RuleViolation.require((kind != Kind.CORRECT && kind != Kind.VOID)
                || current.remaining() == current.basis().amount(),
                "原记录已有生效退款，须先结算其账务后走差额调整");
        EntryData replacement = null;
        Long amount = null;
        LocalDateTime time = null;
        if (kind == Kind.CORRECT || kind == Kind.ADJUST) {
            replacement = entries.validate(ledger, draft);
            if (kind == Kind.ADJUST) {
                RuleViolation.require(current.basis().kind() == replacement.kind(),
                        "已结算调整须保留原收支类型");
            }
        }
        if (kind == Kind.REFUND) {
            RuleViolation.require(receiver != null, "请选择实际收到商家退款的成员");
            permissions.member(ledger, receiver);
            time = Inputs.time(receivedAt, store.now());
            RuleViolation.require(!time.isBefore(current.basis().eventAt()), "退款时间不能早于原支出");
            amount = Money.cents(refundAmount);
            RuleViolation.require(amount <= current.remaining(), "累计退款不能超过有效的原支出金额");
        }
        RuleViolation.require(store.number("""
                SELECT COUNT(*) FROM change_request WHERE entry_id=? AND status='PENDING'
                """, id) == 0, "同一记录已有待审变更，请先处理");
        var scope = entry.settlementId() == null ? current.basis().eventAt().toLocalDate()
                : (time == null ? store.now() : time).toLocalDate();
        Payload payload = new Payload(replacement, amount, receiver, time);
        return store.insert("""
                INSERT INTO change_request(entry_id, target_version, base_revision, applicant_id, kind, status,
                                           reason, payload, created_at, original_settlement_id, scope_day)
                VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?)
                """, id, version, revision(id), actor, kind.name(), Inputs.required(reason, 300, "申请理由"),
                encode(payload), store.now(), entry.settlementId(), scope);
    }

    public long decide(long ledger, long actor, long id, String decision, String reason) {
        permissions.writable(ledger, actor);
        Change change = get(ledger, id);
        RuleViolation.require(change.status() == Status.PENDING, "申请已处理");
        if ("WITHDRAW".equals(decision)) {
            RuleViolation.require(change.applicant() == actor, "只有申请人可撤回申请");
            store.update("UPDATE change_request SET status='WITHDRAWN' WHERE id=?", id);
            store.log(ledger, actor, "CHANGE_WITHDRAWN", "entry:" + change.entry().id(),
                    "SUCCESS", Inputs.optional(reason, 300, "理由"), "变更 #" + id, null);
            return change.entry().id();
        }
        boolean approve = "APPROVE".equals(decision);
        RuleViolation.require(approve || "REJECT".equals(decision), "审核操作无效");
        RuleViolation.require(change.applicant() != actor, "申请人不能审核自己的变更");
        String why = EntryService.approvalReason(approve, reason);
        if (approve) {
            EntryService.requireVersion(change.entry(), change.version());
            RuleViolation.require(revision(change.entry().id()) == change.revision(), "原账务已变化，请重新提交");
            checkEligible(change.entry(), change.kind());
            apply(ledger, actor, change);
        }
        String status = approve ? "APPROVED" : "REJECTED";
        store.update("UPDATE change_request SET status=? WHERE id=?", status, id);
        store.update("""
                INSERT INTO review_record(change_id, reviewer_id, decision, reason, reviewed_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, actor, status, why, store.now());
        return change.entry().id();
    }

    private void checkEligible(Entry entry, Kind kind) {
        RuleViolation.require(entry.status() == Status.APPROVED, "仅可变更已审核记录");
        RuleViolation.require(!entries.hasLockedItem(entry.id()), "该记录已列入结算预览，请先完成结算");
        boolean settled = entry.settlementId() != null;
        if (kind == Kind.CORRECT || kind == Kind.VOID) {
            RuleViolation.require(!settled, "已结算记录请使用调整或退款");
        }
        if (kind == Kind.ADJUST) {
            RuleViolation.require(settled, "未结算记录请使用更正");
        }
        if (kind == Kind.REFUND) {
            RuleViolation.require(entries.data(entry.id(), entry.version()).kind() != EntryData.Kind.PUBLIC_INCOME,
                    "退款须关联支出");
        }
    }

    private void apply(long ledger, long actor, Change change) {
        Entry entry = change.entry();
        Payload payload = change.payload();
        EntryData original = entries.data(entry.id(), entry.version());
        Position before = position(entry);
        if (change.kind() == Kind.CORRECT || change.kind() == Kind.VOID) {
            RuleViolation.require(before.remaining() == original.amount(),
                    "原记录已有生效退款，须先结算其账务后走差额调整");
            accounting.reverseOriginal(ledger, actor, entry.id(), original);
            entries.setStatus(entry.id(), Status.VOIDED);
            if (change.kind() == Kind.CORRECT) {
                EntryData replacement = payload.replacement();
                entries.validateParties(ledger, replacement);
                long next = entries.create(ledger, entry.submitterId(), actor, replacement, Status.APPROVED,
                        entry.id(), "批准更正申请 #" + change.id());
                accounting.postOriginal(ledger, actor, next, replacement);
                store.update("UPDATE change_request SET replacement_id=? WHERE id=?", next, change.id());
            }
            return;
        }
        if (change.kind() == Kind.REFUND) {
            long amount = payload.merchantRefund();
            RuleViolation.require(amount <= before.remaining(), "累计退款不能超过有效的原支出金额");
            permissions.member(ledger, payload.receiver());
            Position next = afterRefund(before, amount);
            LocalDateTime scope = entry.settlementId() == null ? before.basis().eventAt() : payload.receivedAt();
            if (before.basis().kind() == EntryData.Kind.FUND_EXPENSE) {
                postPublicRefund(ledger, actor, change, before, next, scope);
            } else {
                accounting.post(ledger, entry.id(), change.id(), before.basis(), scope,
                        accounting.refund(before.basis(), before.shares(), next.shares(), amount,
                                payload.receiver(), before.remaining()));
            }
            return;
        }
        EntryData replacement = payload.replacement();
        entries.validateParties(ledger, replacement);
        var oldImpact = accounting.impact(before.basis(), before.shares(), before.remaining());
        var newImpact = accounting.impact(replacement, replacement.shares(), replacement.amount());
        // Both sides stay in one settlement scope even when category or activity changes.
        LocalDateTime bookedAt = store.now();
        accounting.post(ledger, entry.id(), null, before.basis(), bookedAt,
                accounting.delta(oldImpact, accounting.impact(before.basis(), Map.of(), 0)));
        long item = accounting.post(ledger, entry.id(), change.id(), replacement, bookedAt, newImpact);
        if (replacement.kind() == EntryData.Kind.FUND_EXPENSE) {
            fund.post(ledger, item, null, "FUND_ADJUSTMENT", oldImpact.expense() - newImpact.expense(),
                    actor, "已结算公共支出调整 #" + change.id());
        }
        if (replacement.kind() == EntryData.Kind.PUBLIC_INCOME && store.number(
                "SELECT COUNT(*) FROM fund_receipt WHERE entry_id=?", entry.id()) > 0) {
            fund.post(ledger, item, null, "INCOME_ADJUSTMENT", newImpact.income() - oldImpact.income(),
                    actor, "已到账公共收入调整 #" + change.id());
        }
    }

    private void postPublicRefund(long ledger, long actor, Change change, Position before, Position after,
                                  LocalDateTime scope) {
        long amount = change.payload().merchantRefund();
        long receiver = change.payload().receiver();
        var previous = accounting.impact(before.basis(), before.shares(), before.remaining());
        var next = accounting.impact(after.basis(), after.shares(), after.remaining());
        var impact = accounting.delta(previous, next);
        long owner = permissions.ledger(ledger).ownerId();
        if (receiver != owner) {
            AccountingService.merge(impact.accounts(), receiver, new AccountingService.Effect(-amount, 0, 0));
            AccountingService.merge(impact.accounts(), FundService.PUBLIC, new AccountingService.Effect(amount, 0, 0));
        }
        long item = accounting.post(ledger, change.entry().id(), change.id(), before.basis(), scope, impact);
        if (receiver == owner) {
            fund.post(ledger, item, null, "FUND_REFUND", amount, actor, "公共支出退款 #" + change.id());
        }
    }

    public Position position(Entry entry) {
        EntryData original = entries.data(entry.id(), entry.version());
        Position current = new Position(original, original.amount(), original.shares());
        List<Payload> applied = store.list("""
                SELECT c.payload FROM accounting_item i JOIN change_request c ON c.id=i.change_id
                WHERE i.entry_id=? AND i.active AND c.kind IN ('REFUND','ADJUST') AND c.status='APPROVED'
                ORDER BY i.id
                """, (rs, row) -> decode(rs.getString(1)), entry.id());
        for (Payload payload : applied) {
            if (payload.replacement() != null) {
                EntryData next = payload.replacement();
                current = new Position(next, next.amount(), next.shares());
            } else {
                current = afterRefund(current, payload.merchantRefund());
            }
        }
        return current;
    }

    private Position afterRefund(Position before, long amount) {
        long remaining = before.remaining() - amount;
        Map<Long, Long> shares;
        if (before.basis().splitMode() == EntryData.SplitMode.EQUAL) {
            shares = Money.equal(remaining, List.copyOf(before.shares().keySet()));
        } else if (before.basis().splitMode() == EntryData.SplitMode.SPECIFIED) {
            shares = new LinkedHashMap<>(before.shares());
            Money.proportionalRefund(amount, before.shares()).forEach((member, value) ->
                    shares.compute(member, (key, previous) -> previous - value));
        } else {
            shares = Map.of();
        }
        return new Position(before.basis(), remaining, shares);
    }

    private long revision(long entry) {
        return store.number("""
                SELECT COALESCE(MAX(id), 0) FROM accounting_item WHERE entry_id=? AND active
                """, entry);
    }

    private Change get(long ledger, long id) {
        return store.get("""
                SELECT c.entry_id, c.applicant_id, c.target_version, c.base_revision, c.kind, c.status, c.payload
                FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id WHERE e.ledger_id=? AND c.id=?
                """, (rs, row) -> new Change(id, rs.getLong(2), entries.get(ledger, rs.getLong(1)), rs.getInt(3),
                rs.getLong(4), Kind.valueOf(rs.getString(5)), Status.valueOf(rs.getString(6)),
                decode(rs.getString(7))), ledger, id);
    }

    private String encode(Payload payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法保存变更内容", ex);
        }
    }

    public Payload decode(String payload) {
        try {
            return json.readValue(payload, Payload.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法读取变更内容", ex);
        }
    }
}
