package edu.lab.ledger.query;

import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.AccountingService;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class QueryService {
    public record Filters(String category, LocalDate from, LocalDate to, Long submitter, Long party,
                          Long splitter, Long min, Long max, int page) {
    }

    private final Store store;
    private final PermissionService permissions;
    private final AccountingService accounting;

    public QueryService(Store store, PermissionService permissions, AccountingService accounting) {
        this.store = store;
        this.permissions = permissions;
        this.accounting = accounting;
    }

    public List<Map<String, Object>> entries(long ledger, PermissionService.Account account, boolean platform,
                                              Filters filters) {
        permission(ledger, account, platform);
        var sql = new StringBuilder("""
                SELECT e.id, e.status, e.current_version, e.settlement_id, v.kind, v.category, v.amount,
                       v.event_at, v.place, u.display_name AS submitter_name, p.display_name AS party_name
                FROM ledger_entry e JOIN entry_version v ON v.entry_id=e.id
                JOIN app_user u ON u.id=e.submitter_id LEFT JOIN app_user p ON p.id=v.party_id
                WHERE e.ledger_id=?
                """);
        List<Object> params = new ArrayList<>();
        params.add(ledger);
        if (!platform && permissions.activeMember(ledger, account.id()).isEmpty()) {
            limitHistory(sql, params, ledger, account.id(), "e.created_at");
            sql.append("""
                     AND v.version_no=(SELECT MAX(old.version_no) FROM entry_version old WHERE old.entry_id=e.id
                       AND EXISTS (SELECT 1 FROM membership m WHERE m.ledger_id=e.ledger_id AND m.user_id=?
                                   AND old.recorded_at BETWEEN m.joined_at AND m.exited_at))
                    """);
            params.add(account.id());
        } else {
            sql.append(" AND v.version_no=e.current_version");
        }
        Inputs.checkRange(filters.from(), filters.to(), filters.from() == null || filters.to() == null
                || !filters.from().isAfter(filters.to()));
        Inputs.checkRange(filters.min(), filters.max(), filters.min() == null || filters.max() == null
                || filters.min() <= filters.max());
        filter(sql, params, "v.category=?", filters.category());
        filter(sql, params, "CAST(v.event_at AS DATE)>=?", filters.from());
        filter(sql, params, "CAST(v.event_at AS DATE)<=?", filters.to());
        filter(sql, params, "e.submitter_id=?", filters.submitter());
        filter(sql, params, "v.party_id=?", filters.party());
        filter(sql, params, "v.amount>=?", filters.min());
        filter(sql, params, "v.amount<=?", filters.max());
        filter(sql, params, """
                EXISTS (SELECT 1 FROM split_detail d JOIN membership m ON m.id=d.member_id
                WHERE d.entry_id=e.id AND d.version_no=v.version_no AND m.user_id=?)
                """, filters.splitter());
        sql.append(" ORDER BY v.event_at DESC, e.id DESC LIMIT 51 OFFSET ?");
        params.add(Math.max(0, filters.page()) * 50L);
        return store.rows(sql.toString(), params.toArray());
    }

    public void detailPermission(long ledger, PermissionService.Account account, boolean platform, long entry) {
        permission(ledger, account, platform);
        var sql = new StringBuilder("SELECT COUNT(*) FROM ledger_entry e WHERE e.ledger_id=? AND e.id=?");
        List<Object> params = new ArrayList<>(List.of(ledger, entry));
        if (!platform) {
            limitHistory(sql, params, ledger, account.id(), "e.created_at");
        }
        RuleViolation.require(store.number(sql.toString(), params.toArray()) == 1, "记录不存在或无法访问");
    }

    public List<Map<String, Object>> versions(long ledger, long user, boolean platform, long entry) {
        var sql = new StringBuilder("""
                SELECT v.version_no, v.kind, v.split_mode, v.category, v.amount, v.event_at, v.place,
                       v.recorded_at, v.reason, u.display_name, p.display_name AS party_name
                FROM entry_version v JOIN app_user u ON u.id=v.editor_id
                LEFT JOIN app_user p ON p.id=v.party_id WHERE v.entry_id=?
                """);
        List<Object> params = new ArrayList<>(List.of(entry));
        if (!platform) {
            limitHistory(sql, params, ledger, user, "v.recorded_at");
        }
        return store.rows(sql.append(" ORDER BY v.version_no DESC").toString(), params.toArray());
    }

    public List<Map<String, Object>> splits(long entry, int version) {
        return store.rows("""
                SELECT u.display_name, d.amount FROM split_detail d JOIN membership m ON m.id=d.member_id
                JOIN app_user u ON u.id=m.user_id WHERE d.entry_id=? AND d.version_no=? ORDER BY d.member_id
                """, entry, version);
    }

    public List<Map<String, Object>> changes(long entry) {
        return store.rows("""
                SELECT c.id, c.kind, c.status, c.reason, c.created_at, c.original_settlement_id,
                       c.replacement_id, c.applicant_id, u.display_name, CAST(c.payload AS VARCHAR) AS payload
                FROM change_request c JOIN app_user u ON u.id=c.applicant_id
                WHERE c.entry_id=? ORDER BY c.id DESC
                """, entry);
    }

    public List<Map<String, Object>> reviews(long entry) {
        return store.rows("""
                SELECT r.id, r.version_no, r.change_id, r.decision, r.reason, r.reviewed_at, u.display_name
                FROM review_record r JOIN app_user u ON u.id=r.reviewer_id
                LEFT JOIN change_request c ON c.id=r.change_id
                WHERE r.entry_id=? OR c.entry_id=? ORDER BY r.id DESC
                """, entry, entry);
    }

    public List<Map<String, Object>> logs(long ledger, long actor, LocalDate from, LocalDate to, Long user,
                                          String action, String object, int page) {
        permissions.memberRead(ledger, actor);
        var sql = new StringBuilder("""
                SELECT l.id, l.logged_at, l.action, l.object_ref, l.outcome, l.reason, l.request_id,
                       CAST(l.details AS VARCHAR) AS details, u.display_name
                FROM audit_log l JOIN app_user u ON u.id=l.actor_id WHERE l.ledger_id=?
                """);
        List<Object> params = new ArrayList<>(List.of(ledger));
        limitHistory(sql, params, ledger, actor, "l.logged_at");
        RuleViolation.require(from == null || to == null || !from.isAfter(to), "日志日期起点不能大于终点");
        filter(sql, params, "CAST(l.logged_at AS DATE)>=?", from);
        filter(sql, params, "CAST(l.logged_at AS DATE)<=?", to);
        filter(sql, params, "l.actor_id=?", user);
        filter(sql, params, "l.action=?", action);
        filter(sql, params, "l.object_ref=?", object);
        params.add(Math.max(0, page) * 50L);
        return store.rows(sql.append(" ORDER BY l.id DESC LIMIT 51 OFFSET ?").toString(), params.toArray());
    }

    public long pendingFor(long ledger, long actor) {
        return store.number("""
                SELECT (SELECT COUNT(*) FROM ledger_entry
                        WHERE ledger_id=? AND status='PENDING' AND submitter_id<>?)
                     + (SELECT COUNT(*) FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id
                        WHERE e.ledger_id=? AND c.status='PENDING' AND c.applicant_id<>?)
                """, ledger, actor, ledger, actor);
    }

    public List<Map<String, Object>> reviewQueue(long ledger, long actor, String mode, int page) {
        permissions.memberRead(ledger, actor);
        String condition = switch (mode) {
            case "pending" -> "status='PENDING' AND requester<>?";
            case "mine" -> "requester=?";
            case "handled" -> "status<>'PENDING'";
            default -> throw new RuleViolation("审核筛选无效");
        };
        Object[] args = "handled".equals(mode) ? new Object[]{ledger, ledger, page * 50L}
                : new Object[]{ledger, ledger, actor, page * 50L};
        return store.rows("""
                SELECT * FROM (
                    SELECT CONCAT('entry-', e.id) AS item_key, e.id AS entry_id, NULL AS change_id,
                        e.submitter_id AS requester, e.status, e.created_at AS submitted, e.current_version AS version_no,
                        'ENTRY' AS request_kind, v.category, v.amount, '' AS reason, u.display_name, NULL AS payload
                    FROM ledger_entry e JOIN entry_version v
                        ON v.entry_id=e.id AND v.version_no=e.current_version
                        JOIN app_user u ON u.id=e.submitter_id
                    WHERE e.ledger_id=?
                    UNION ALL
                    SELECT CONCAT('change-', c.id), e.id, c.id, c.applicant_id, c.status, c.created_at,
                        c.target_version, c.kind, v.category, v.amount, c.reason, u.display_name,
                        CAST(c.payload AS VARCHAR)
                    FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id
                        JOIN entry_version v ON v.entry_id=e.id AND v.version_no=c.target_version
                        JOIN app_user u ON u.id=c.applicant_id
                    WHERE e.ledger_id=?
                ) WHERE %s ORDER BY submitted DESC, item_key DESC LIMIT 51 OFFSET ?
                """.formatted(condition), args);
    }

    public long openFundClaim(long ledger) {
        return accounting.outstanding(ledger).getOrDefault(edu.lab.ledger.fund.FundService.PUBLIC, 0L);
    }

    public List<Map<String, Object>> refundSplits(long change) {
        return store.rows("""
                SELECT u.display_name, -a.share AS reduction
                FROM account_effect a JOIN accounting_item i ON i.id=a.item_id
                JOIN app_user u ON u.id=a.account_id
                WHERE i.change_id=? AND a.share<0 ORDER BY a.account_id
                """, change);
    }

    public List<Map<String, Object>> categories(long ledger) {
        return store.rows("""
                SELECT category, SUM(expense) AS expense, SUM(income) AS income FROM accounting_item
                WHERE ledger_id=? AND active GROUP BY category ORDER BY category
                """, ledger);
    }

    public List<Map<String, Object>> memberTotals(long ledger) {
        var rows = store.rows("""
                SELECT a.account_id, u.display_name, SUM(a.advanced) AS advanced, SUM(a.share) AS share
                FROM account_effect a JOIN accounting_item i ON i.id=a.item_id
                LEFT JOIN app_user u ON u.id=a.account_id
                WHERE i.ledger_id=? AND i.active GROUP BY a.account_id, u.display_name ORDER BY a.account_id
                """, ledger);
        var outstanding = accounting.outstanding(ledger);
        rows.forEach(row -> row.put("outstanding", outstanding.getOrDefault(((Number) row.get("account_id")).longValue(),
                0L)));
        return rows;
    }

    public List<Map<String, Object>> activities(long ledger) {
        return store.rows("SELECT id, name, starts_on, ends_on FROM activity WHERE ledger_id=? ORDER BY starts_on DESC",
                ledger);
    }

    public long createActivity(long ledger, long actor, String name, LocalDate start, LocalDate end) {
        permissions.owner(ledger, actor);
        RuleViolation.require(start != null && end != null && !start.isAfter(end), "活动起止日期无效");
        return store.insert("INSERT INTO activity(ledger_id, name, starts_on, ends_on) VALUES (?, ?, ?, ?)",
                ledger, Inputs.required(name, 80, "活动名称"), start, end);
    }

    public long budget(long ledger, long actor, String month, Long activity, String amount) {
        permissions.owner(ledger, actor);
        RuleViolation.require((month != null) != (activity != null), "请选择月度或活动预算中的一种");
        if (activity != null) {
            RuleViolation.require(store.number("SELECT COUNT(*) FROM activity WHERE id=? AND ledger_id=?",
                    activity, ledger) == 1, "请选择本账本活动");
        }
        String key = activity == null ? Inputs.month(month).toString() : "A:" + activity;
        long value = Money.cents(amount);
        var existing = store.first("SELECT id, amount FROM budget WHERE ledger_id=? AND scope_key=?",
                (rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)}, ledger, key);
        long id;
        Long before = null;
        if (existing.isPresent()) {
            long[] saved = existing.orElseThrow();
            id = saved[0];
            before = saved[1];
            store.update("UPDATE budget SET amount=? WHERE id=?", value, id);
        } else {
            id = store.insert("INSERT INTO budget(ledger_id, scope_key, amount) VALUES (?, ?, ?)", ledger, key, value);
        }
        store.update("""
                INSERT INTO budget_history(budget_id, actor_id, before_amount, after_amount, changed_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, actor, before, value, store.now());
        return id;
    }

    public List<Map<String, Object>> budgets(long ledger) {
        var rows = store.rows("SELECT id, scope_key, amount FROM budget WHERE ledger_id=? ORDER BY scope_key", ledger);
        for (var row : rows) {
            String key = (String) row.get("scope_key");
            long used;
            if (key.startsWith("A:")) {
                long activity = Long.parseLong(key.substring(2));
                row.put("label", store.get("SELECT name FROM activity WHERE id=?", (rs, index) -> rs.getString(1),
                        activity));
                used = store.number("""
                        SELECT COALESCE(SUM(expense), 0) FROM accounting_item
                        WHERE ledger_id=? AND active AND activity_id=?
                        """, ledger, activity);
            } else {
                YearMonth month = YearMonth.parse(key);
                row.put("label", key);
                used = store.number("""
                        SELECT COALESCE(SUM(expense), 0) FROM accounting_item
                        WHERE ledger_id=? AND active AND CAST(report_at AS DATE) BETWEEN ? AND ?
                        """, ledger, month.atDay(1), month.atEndOfMonth());
            }
            row.put("used", used);
        }
        return rows;
    }

    public List<Map<String, Object>> budgetHistory(long ledger) {
        return store.rows("""
                SELECT b.scope_key, a.name AS activity_name, h.before_amount, h.after_amount, h.changed_at,
                       u.display_name
                FROM budget_history h JOIN budget b ON b.id=h.budget_id JOIN app_user u ON u.id=h.actor_id
                LEFT JOIN activity a ON a.ledger_id=b.ledger_id AND b.scope_key=CONCAT('A:', a.id)
                WHERE b.ledger_id=? ORDER BY h.id DESC
                """, ledger);
    }

    private void permission(long ledger, PermissionService.Account account, boolean platform) {
        if (platform) {
            RuleViolation.require(account.admin(), "当前账号没有平台账务查看权限");
            permissions.entryRead(ledger, account);
        } else {
            permissions.memberRead(ledger, account.id());
        }
    }

    private void limitHistory(StringBuilder sql, List<Object> params, long ledger, long actor, String field) {
        if (permissions.activeMember(ledger, actor).isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM membership m WHERE m.ledger_id=? AND m.user_id=? AND ")
                    .append(field).append(" BETWEEN m.joined_at AND m.exited_at)");
            params.add(ledger);
            params.add(actor);
        }
    }

    private static void filter(StringBuilder sql, List<Object> params, String clause, Object value) {
        if (value != null && (!(value instanceof String text) || !text.isBlank())) {
            sql.append(" AND ").append(clause);
            params.add(value);
        }
    }
}
