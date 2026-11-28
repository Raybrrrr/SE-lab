package edu.lab.ledger.access;

import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;

@Service
public class PermissionService {
    public record Account(long id, String username, String displayName, boolean admin) {
    }

    public record Ledger(long id, String name, String purpose, long ownerId, boolean hidden,
                         LocalDateTime closedAt) {
        public boolean open() {
            return closedAt == null;
        }
    }

    public record Member(long id, long userId, boolean canInvite, boolean exitRequested) {
    }

    private final Store store;

    public PermissionService(Store store) {
        this.store = store;
    }

    public Account account(String username) {
        return store.get("""
                SELECT id, username, display_name, platform_admin FROM app_user WHERE username=? AND enabled
                """, (rs, row) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)),
                username);
    }

    public Ledger ledger(long id) {
        return store.get("""
                SELECT id, name, purpose, owner_id, hidden, closed_at FROM ledger WHERE id=?
                """, (rs, row) -> new Ledger(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getBoolean(5), rs.getObject(6, LocalDateTime.class)), id);
    }

    public Member member(long ledger, long actor) {
        return activeMember(ledger, actor)
                .orElseThrow(() -> new RuleViolation("只有在册成员可执行此操作"));
    }

    public java.util.Optional<Member> activeMember(long ledger, long actor) {
        return store.first("""
                SELECT id, user_id, invite_allowed, exit_requested FROM membership
                WHERE ledger_id=? AND user_id=? AND exited_at IS NULL
                """, (rs, row) -> new Member(rs.getLong(1), rs.getLong(2), rs.getBoolean(3), rs.getBoolean(4)),
                ledger, actor);
    }

    public Ledger writable(long ledger, long actor) {
        Ledger book = ledger(ledger);
        member(ledger, actor);
        RuleViolation.require(book.open(), "历史账本已结束，只能查看");
        return book;
    }

    public Ledger owner(long ledger, long actor) {
        Ledger book = writable(ledger, actor);
        RuleViolation.require(book.ownerId() == actor, "此操作限账本所有者");
        return book;
    }

    public Ledger invite(long ledger, long actor) {
        Ledger book = writable(ledger, actor);
        Member member = member(ledger, actor);
        RuleViolation.require(book.ownerId() == actor || member.canInvite(), "当前成员没有邀请权限");
        return book;
    }

    public boolean archivedParticipant(Ledger book, long actor) {
        return !book.open() && store.number("""
                SELECT COUNT(*) FROM membership WHERE ledger_id=? AND user_id=?
                """, book.id(), actor) > 0;
    }

    public Ledger memberRead(long ledger, long actor) {
        Ledger book = ledger(ledger);
        RuleViolation.require(activeMember(ledger, actor).isPresent() || archivedParticipant(book, actor),
                "当前账户无权访问此账本");
        return book;
    }

    public Ledger entryRead(long ledger, Account actor) {
        return actor.admin() ? ledger(ledger) : memberRead(ledger, actor.id());
    }
}
