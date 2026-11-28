package edu.lab.ledger.entry;

import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.EntryData.Draft;
import edu.lab.ledger.entry.EntryData.Entry;
import edu.lab.ledger.entry.EntryData.Kind;
import edu.lab.ledger.entry.EntryData.SplitMode;
import edu.lab.ledger.entry.EntryData.Status;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

@Service
public class EntryService {
    private final Store store;
    private final PermissionService permissions;
    private final AccountingService accounting;

    public EntryService(Store store, PermissionService permissions, AccountingService accounting) {
        this.store = store;
        this.permissions = permissions;
        this.accounting = accounting;
    }

    public Entry get(long ledger, long id) {
        return store.get("""
                SELECT id, ledger_id, submitter_id, status, current_version, settlement_id, created_at
                FROM ledger_entry WHERE ledger_id=? AND id=?
                """, (rs, row) -> new Entry(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                Status.valueOf(rs.getString(4)), rs.getInt(5), rs.getObject(6, Long.class),
                rs.getObject(7, LocalDateTime.class)), ledger, id);
    }

    public EntryData data(long entry, int version) {
        Map<Long, Long> shares = new LinkedHashMap<>();
        for (var split : store.rows("""
                SELECT member_id, amount FROM split_detail WHERE entry_id=? AND version_no=? ORDER BY member_id
                """, entry, version)) {
            shares.put(((Number) split.get("member_id")).longValue(), ((Number) split.get("amount")).longValue());
        }
        return store.get("""
                SELECT kind, split_mode, category, amount, party_id, event_at, place, activity_id
                FROM entry_version WHERE entry_id=? AND version_no=?
                """, (rs, row) -> new EntryData(Kind.valueOf(rs.getString(1)), SplitMode.valueOf(rs.getString(2)),
                rs.getString(3), rs.getLong(4), rs.getObject(5, Long.class), rs.getObject(6, LocalDateTime.class),
                rs.getString(7), rs.getObject(8, Long.class), shares), entry, version);
    }

    public EntryData validate(long ledger, Draft draft) {
        Kind kind = Inputs.choice(Kind.class, draft.kind());
        String category = Inputs.required(draft.category(), 60, "分类");
        long amount = Money.cents(draft.amount());
        LocalDateTime time = Inputs.time(draft.eventAt(), store.now());
        String place = Inputs.required(draft.place(), 120, "地点");
        if (draft.activityId() != null) {
            RuleViolation.require(store.number("""
                    SELECT COUNT(*) FROM activity WHERE id=? AND ledger_id=? AND ? BETWEEN starts_on AND ends_on
                    """, draft.activityId(), ledger, time.toLocalDate()) == 1, "活动或发生日期无效");
        }
        Long party = draft.partyId();
        if (kind != Kind.FUND_EXPENSE) {
            RuleViolation.require(party != null, "请选择付款人或收款人");
            permissions.member(ledger, party);
        }
        Map<Long, Long> shares = new LinkedHashMap<>();
        SplitMode mode = SplitMode.NONE;
        if (kind == Kind.EXPENSE) {
            mode = Inputs.choice(SplitMode.class, draft.splitMode());
            List<Long> members = draft.members();
            RuleViolation.require(!members.isEmpty() && members.stream().distinct().count() == members.size(),
                    "请选择不重复的分摊成员");
            validateMembers(ledger, members);
            if (mode == SplitMode.EQUAL) {
                shares = Money.equal(amount, members);
            } else {
                RuleViolation.require(mode == SplitMode.SPECIFIED, "请选择分摊方式");
                for (long member : members) {
                    shares.put(member, Money.cents(draft.specified().get(member)));
                }
                RuleViolation.require(Money.sum(shares) == amount, "指定分摊合计须等于支出金额");
            }
        }
        return new EntryData(kind, mode, category, amount, kind == Kind.FUND_EXPENSE ? null : party, time,
                place, draft.activityId(), shares);
    }

    public void validateMembers(long ledger, Iterable<Long> members) {
        for (long member : members) {
            RuleViolation.require(store.number("""
                    SELECT COUNT(*) FROM membership WHERE ledger_id=? AND id=? AND exited_at IS NULL
                    """, ledger, member) == 1, "分摊对象已退出或不属于此账本");
        }
    }

    public List<Long> similar(long ledger, EntryData data) {
        return store.list("""
                SELECT e.id FROM ledger_entry e JOIN entry_version v
                ON v.entry_id=e.id AND v.version_no=e.current_version
                WHERE e.ledger_id=? AND e.status IN ('PENDING','APPROVED') AND v.kind=? AND v.amount=?
                  AND v.party_id IS NOT DISTINCT FROM ? AND v.event_at=?
                ORDER BY e.id DESC
                """, (rs, row) -> rs.getLong(1), ledger, data.kind().name(), data.amount(), data.partyId(),
                data.eventAt()).stream().filter(id -> {
                    Entry entry = get(ledger, id);
                    return data(id, entry.version()).shares().keySet().equals(data.shares().keySet());
                }).toList();
    }

    public long submit(long ledger, long actor, Draft draft, boolean continueSimilar) {
        permissions.writable(ledger, actor);
        EntryData data = validate(ledger, draft);
        if (!continueSimilar) {
            List<Long> matches = similar(ledger, data);
            if (!matches.isEmpty()) {
                throw new SimilarEntry(matches);
            }
        }
        return create(ledger, actor, actor, data, Status.PENDING, null, "首次提交");
    }

    public long create(long ledger, long submitter, long editor, EntryData data, Status status, Long replaces,
                       String reason) {
        long id = store.insert("""
                INSERT INTO ledger_entry(ledger_id, submitter_id, created_at, status, current_version, replaces_id)
                VALUES (?, ?, ?, ?, 1, ?)
                """, ledger, submitter, store.now(), status.name(), replaces);
        saveVersion(id, 1, editor, data, reason);
        return id;
    }

    public long revise(long ledger, long actor, long id, int version, Draft draft, String reason, boolean resubmit) {
        permissions.writable(ledger, actor);
        Entry entry = get(ledger, id);
        requireVersion(entry, version);
        RuleViolation.require(entry.submitterId() == actor, "仅原提交人可修改或重新提交");
        boolean allowed = resubmit
                ? entry.status() == Status.REJECTED || entry.status() == Status.WITHDRAWN
                : entry.status() == Status.PENDING;
        RuleViolation.require(allowed, "当前状态不允许此操作");
        EntryData before = data(id, version);
        EntryData after = validate(ledger, draft);
        String why = Inputs.required(reason, 300, "修改理由");
        saveVersion(id, version + 1, actor, after, why);
        store.update("UPDATE ledger_entry SET status='PENDING', current_version=? WHERE id=?", version + 1, id);
        store.log(ledger, actor, "ENTRY_VERSION", "entry:" + id, "SUCCESS", why,
                "版本 " + version + " → " + (version + 1) + "；" + before + " → " + after, null);
        return id;
    }

    public long withdraw(long ledger, long actor, long id, int version, String reason) {
        permissions.writable(ledger, actor);
        Entry entry = get(ledger, id);
        requireVersion(entry, version);
        RuleViolation.require(entry.submitterId() == actor && entry.status() == Status.PENDING,
                "只有原提交人可撤回待审记录");
        setStatus(id, Status.WITHDRAWN);
        store.log(ledger, actor, "ENTRY_TRANSITION", "entry:" + id, "SUCCESS",
                Inputs.optional(reason, 300, "理由"), "PENDING → WITHDRAWN，版本 " + version, null);
        return id;
    }

    public long review(long ledger, long actor, long id, int version, boolean approve, String reason) {
        permissions.writable(ledger, actor);
        Entry entry = get(ledger, id);
        requireVersion(entry, version);
        RuleViolation.require(entry.status() == Status.PENDING, "记录已处理，请刷新");
        RuleViolation.require(entry.submitterId() != actor, "原提交人不能审核自己的记录");
        String why = approvalReason(approve, reason);
        if (approve) {
            EntryData data = data(id, version);
            validateParties(ledger, data);
            accounting.postOriginal(ledger, actor, id, data);
        }
        setStatus(id, approve ? Status.APPROVED : Status.REJECTED);
        store.update("""
                INSERT INTO review_record(entry_id, version_no, reviewer_id, decision, reason, reviewed_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, version, actor, approve ? "APPROVED" : "REJECTED", why, store.now());
        return id;
    }

    public void validateParties(long ledger, EntryData data) {
        if (data.partyId() != null) {
            permissions.member(ledger, data.partyId());
        }
        validateMembers(ledger, data.shares().keySet());
    }

    public static String approvalReason(boolean approve, String reason) {
        return approve ? Inputs.optional(reason, 300, "审核意见") : Inputs.required(reason, 300, "驳回理由");
    }

    public static void requireVersion(Entry entry, int version) {
        RuleViolation.require(entry.version() == version, "版本已变化，请刷新后查看并处理");
    }

    public void setStatus(long entry, Status status) {
        store.update("UPDATE ledger_entry SET status=? WHERE id=?", status.name(), entry);
    }

    public boolean hasLockedItem(long entry) {
        return store.number("""
                SELECT COUNT(*) FROM accounting_item i JOIN preview_item p ON p.item_id=i.id
                WHERE i.entry_id=? AND i.settlement_id IS NULL
                """, entry) > 0;
    }

    private void saveVersion(long entry, int version, long editor, EntryData data, String reason) {
        store.update("""
                INSERT INTO entry_version(entry_id, version_no, kind, split_mode, category, amount, party_id,
                                          event_at, place, activity_id, editor_id, recorded_at, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, entry, version, data.kind().name(), data.splitMode().name(), data.category(), data.amount(),
                data.partyId(), data.eventAt(), data.place(), data.activityId(), editor, store.now(), reason);
        data.shares().forEach((member, amount) -> store.update("""
                INSERT INTO split_detail(entry_id, version_no, member_id, amount) VALUES (?, ?, ?, ?)
                """, entry, version, member, amount));
    }

    public static final class SimilarEntry extends RuntimeException {
        private final List<Long> matches;

        SimilarEntry(List<Long> matches) {
            this.matches = List.copyOf(Objects.requireNonNull(matches));
        }

        public List<Long> matches() {
            return matches;
        }
    }
}
