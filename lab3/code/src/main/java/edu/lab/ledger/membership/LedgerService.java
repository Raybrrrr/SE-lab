package edu.lab.ledger.membership;

import edu.lab.ledger.access.AccountService;
import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.AccountingService;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.settlement.SettlementService;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class LedgerService {
    private record Invite(long ledger, long sender, Long target, LocalDateTime expires, Long accepted) {
    }

    private final Store store;
    private final PermissionService permissions;
    private final SettlementService settlements;
    private final AccountingService accounting;
    private final FundService fund;

    public LedgerService(Store store, PermissionService permissions, SettlementService settlements,
                         AccountingService accounting, FundService fund) {
        this.store = store;
        this.permissions = permissions;
        this.settlements = settlements;
        this.accounting = accounting;
        this.fund = fund;
    }

    public long create(long owner, String name, String purpose) {
        long id = store.insert("INSERT INTO ledger(owner_id, name, purpose) VALUES (?, ?, ?)",
                owner, Inputs.required(name, 80, "账本名称"), Inputs.required(purpose, 240, "用途"));
        join(id, owner);
        store.update("INSERT INTO fund_account(ledger_id) VALUES (?)", id);
        store.log(id, owner, "LEDGER_CREATED", "ledger:" + id, "SUCCESS", "", name.strip(), null);
        return id;
    }

    public String invite(long ledger, long actor, String username, int validHours) {
        permissions.invite(ledger, actor);
        RuleViolation.require(validHours >= 1 && validHours <= 720, "邀请有效时间须为 1～720 小时");
        Long target = null;
        if (username != null && !username.isBlank()) {
            target = permissions.account(AccountService.username(username)).id();
            RuleViolation.require(permissions.activeMember(ledger, target).isEmpty(), "受邀人已是成员");
        }
        String token = UUID.randomUUID().toString();
        store.update("""
                INSERT INTO invitation(token, ledger_id, sender_id, target_id, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, token, ledger, actor, target, store.now().plusHours(validHours));
        return token;
    }

    public long inviteLedger(String token) {
        return store.get("SELECT ledger_id FROM invitation WHERE token=?", (rs, row) -> rs.getLong(1), token);
    }

    public long accept(long actor, String token) {
        Invite invite = store.get("""
                SELECT ledger_id, sender_id, target_id, expires_at, accepted_by FROM invitation WHERE token=?
                """, (rs, row) -> new Invite(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class),
                rs.getObject(4, LocalDateTime.class), rs.getObject(5, Long.class)), token);
        if (invite.accepted() != null) {
            RuleViolation.require(invite.accepted() == actor, "邀请已被使用");
            return invite.ledger();
        }
        RuleViolation.require(invite.expires().isAfter(store.now()), "邀请已过期");
        RuleViolation.require(invite.target() == null || invite.target() == actor, "邀请属于另一账户");
        // 发出者被撤权或退出后，尚未接受的邀请不再生效。
        permissions.invite(invite.ledger(), invite.sender());
        RuleViolation.require(!fund.distributionInProgress(invite.ledger()), "公共结余分配期间暂缓加入");
        RuleViolation.require(permissions.activeMember(invite.ledger(), actor).isEmpty(), "你已是该账本成员");
        join(invite.ledger(), actor);
        store.update("UPDATE invitation SET accepted_by=?, accepted_at=? WHERE token=?", actor, store.now(), token);
        return invite.ledger();
    }

    public void setInvitePermission(long ledger, long actor, long user, boolean allowed) {
        var book = permissions.owner(ledger, actor);
        var member = permissions.member(ledger, user);
        RuleViolation.require(book.ownerId() != user, "所有者已具有邀请权限");
        // 授权本身不改变固定成员快照。实际入账本时另行检查分配是否进行中。
        store.update("UPDATE membership SET invite_allowed=? WHERE id=?", allowed, member.id());
        store.log(ledger, actor, "INVITE_PERMISSION", "member:" + member.id(), "SUCCESS", "",
                member.canInvite() + " → " + allowed, null);
    }

    public void transfer(long ledger, long actor, long target) {
        permissions.owner(ledger, actor);
        permissions.member(ledger, target);
        RuleViolation.require(actor != target, "请选择其他在册成员");
        RuleViolation.require(!settlements.inProgress(ledger), "完成当前结算后才能移交公共资金保管职责");
        store.update("UPDATE ledger SET owner_id=? WHERE id=?", target, ledger);
        store.update("""
                INSERT INTO ownership_change(ledger_id, from_id, to_id, changed_at) VALUES (?, ?, ?, ?)
                """, ledger, actor, target, store.now());
    }

    public void requestExit(long ledger, long actor) {
        var book = permissions.writable(ledger, actor);
        RuleViolation.require(book.ownerId() != actor, "请先移交所有权，最后一人可结束账本");
        store.update("UPDATE membership SET exit_requested=TRUE WHERE id=?",
                permissions.member(ledger, actor).id());
    }

    public void approveExit(long ledger, long actor, long target) {
        permissions.owner(ledger, actor);
        checkExitBeforeDistribution(ledger, actor, target);
        var member = permissions.member(ledger, target);
        long allocation = remainingExitShare(ledger, member.id());
        long paid = store.number("""
                SELECT COUNT(*) FROM preview p JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? AND p.kind='DISTRIBUTION' AND p.distribution_for=?
                """, ledger, member.id());
        RuleViolation.require(allocation == 0 || paid > 0, "请先分配该成员的公共结余并确认实际到账");
        store.update("UPDATE membership SET exited_at=?, invite_allowed=FALSE WHERE id=?", store.now(), member.id());
    }

    public void checkExitBeforeDistribution(long ledger, long actor, long target) {
        permissions.owner(ledger, actor);
        RuleViolation.require(actor != target, "所有者须先移交所有权");
        var member = permissions.member(ledger, target);
        RuleViolation.require(!fund.distributionInProgress(ledger), "请先完成公共结余分配");
        RuleViolation.require(!settlements.hasOpenObligation(ledger, target), "该成员参与中的结算尚未结束");
        RuleViolation.require(accounting.outstanding(ledger).getOrDefault(target, 0L) == 0,
                "该成员仍有未清应收应付");
        long pending = store.number("""
                SELECT COUNT(*) FROM ledger_entry e JOIN entry_version v
                ON v.entry_id=e.id AND v.version_no=e.current_version
                WHERE e.ledger_id=? AND (e.status='PENDING' OR EXISTS (
                    SELECT 1 FROM change_request c WHERE c.entry_id=e.id AND c.status='PENDING'
                )) AND (e.submitter_id=? OR v.party_id=? OR EXISTS (
                    SELECT 1 FROM split_detail d WHERE d.entry_id=e.id AND d.version_no=e.current_version
                    AND d.member_id=?
                ))
                """, ledger, target, target, member.id());
        long applications = store.number("""
                SELECT COUNT(*) FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id
                WHERE e.ledger_id=? AND c.status='PENDING' AND c.applicant_id=?
                """, ledger, target);
        RuleViolation.require(pending + applications == 0, "请先处理该成员相关的审核待办");
    }

    private long remainingExitShare(long ledger, long member) {
        List<Long> members = store.list("SELECT id FROM membership WHERE ledger_id=? AND exited_at IS NULL",
                (rs, row) -> rs.getLong(1), ledger);
        return Money.distributeFund(fund.cash(ledger), members).get(member);
    }

    public void hide(long ledger, long actor, boolean hidden) {
        var book = permissions.ledger(ledger);
        RuleViolation.require(book.ownerId() == actor, "只有账本所有者可以调整列表位置");
        if (hidden && book.open()) {
            checkClear(ledger);
        }
        store.update("UPDATE ledger SET hidden=? WHERE id=?", hidden, ledger);
    }

    public void close(long ledger, long actor) {
        permissions.owner(ledger, actor);
        RuleViolation.require(store.number("""
                SELECT COUNT(*) FROM membership WHERE ledger_id=? AND exited_at IS NULL
                """, ledger) == 1, "仅剩最后一名成员时才能结束账本");
        checkClear(ledger);
        RuleViolation.require(fund.cash(ledger) == 0, "请先领取剩余公共资金并确认到账");
        store.update("UPDATE ledger SET closed_at=?, hidden=TRUE WHERE id=?", store.now(), ledger);
    }

    private void checkClear(long ledger) {
        RuleViolation.require(!settlements.inProgress(ledger), "请先完成当前结算");
        long pendingEntries = store.number("SELECT COUNT(*) FROM ledger_entry WHERE ledger_id=? AND status='PENDING'",
                ledger);
        long pendingChanges = store.number("""
                SELECT COUNT(*) FROM change_request c JOIN ledger_entry e ON e.id=c.entry_id
                WHERE e.ledger_id=? AND c.status='PENDING'
                """, ledger);
        long unclosed = store.number("""
                SELECT COUNT(*) FROM accounting_item WHERE ledger_id=? AND active AND settlement_id IS NULL
                """, ledger);
        RuleViolation.require(pendingEntries + pendingChanges + unclosed == 0 && fund.expectedIncome(ledger) == 0,
                "请先处理待审核、未结算及未到账公共收入");
    }

    public List<Map<String, Object>> books(PermissionService.Account actor, boolean history, boolean platform) {
        if (platform) {
            RuleViolation.require(actor.admin(), "当前账号没有平台账务查看权限");
            return store.rows("SELECT id, name, purpose, hidden, closed_at FROM ledger ORDER BY id DESC");
        }
        return store.rows("""
                SELECT l.id, l.name, l.purpose, l.hidden, l.closed_at
                FROM ledger l WHERE (l.hidden OR l.closed_at IS NOT NULL)=? AND EXISTS (
                  SELECT 1 FROM membership m WHERE m.ledger_id=l.id AND m.user_id=?
                  AND (m.exited_at IS NULL OR l.closed_at IS NOT NULL)
                ) ORDER BY l.id DESC
                """, history, actor.id());
    }

    public List<Map<String, Object>> members(long ledger) {
        return store.rows("""
                SELECT m.id, m.user_id, m.joined_at, m.exited_at, m.invite_allowed, m.exit_requested,
                       u.username, u.display_name, CASE WHEN l.owner_id=u.id THEN 'OWNER' ELSE 'MEMBER' END AS role_name
                FROM membership m JOIN app_user u ON u.id=m.user_id JOIN ledger l ON l.id=m.ledger_id
                WHERE m.ledger_id=? ORDER BY m.exited_at NULLS FIRST, m.id
                """, ledger);
    }

    private void join(long ledger, long user) {
        store.update("INSERT INTO membership(ledger_id, user_id, joined_at) VALUES (?, ?, ?)",
                ledger, user, store.now());
    }
}
