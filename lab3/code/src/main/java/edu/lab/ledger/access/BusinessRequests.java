package edu.lab.ledger.access;

import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BusinessRequests {
    private record Saved(String digest, String result) {
    }

    private final Store store;
    private final TransactionTemplate transaction;

    public BusinessRequests(Store store, TransactionTemplate transaction) {
        this.store = store;
        this.transaction = transaction;
    }

    public String run(Long ledger, long actor, UUID token, String action, String object,
                      String payload, Supplier<String> operation) {
        RuleViolation.require(token != null, "请求编号缺失，请刷新页面");
        String digest = digest(Arrays.asList(ledger, action, object, payload).toString());
        try {
            return transaction.execute(status -> {
                // 固定锁顺序。账本内校验与写入不会与其他账本内命令交叉执行。
                if (ledger != null) {
                    store.get("SELECT id FROM ledger WHERE id=? FOR UPDATE", (rs, row) -> rs.getLong(1), ledger);
                }
                boolean enabled = store.get("SELECT enabled FROM app_user WHERE id=? FOR UPDATE",
                        (rs, row) -> rs.getBoolean(1), actor);
                RuleViolation.require(enabled, "账户已停用");
                var previous = store.first("""
                        SELECT digest, result FROM business_request WHERE actor_id=? AND request_id=?
                        """, (rs, row) -> new Saved(rs.getString(1), rs.getString(2)), actor, token);
                if (previous.isPresent()) {
                    var saved = previous.orElseThrow();
                    RuleViolation.require(saved.digest().equals(digest), "同一请求编号对应了不同内容");
                    store.log(ledger, actor, action, object, "REPLAY", "", auditResult(action, saved.result()), token);
                    return saved.result();
                }
                String result = operation.get();
                store.update("""
                        INSERT INTO business_request(actor_id, request_id, digest, result, ledger_id, action)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, actor, token, digest, result, ledger, action);
                store.log(ledger, actor, action, object, "SUCCESS", "", auditResult(action, result), token);
                return result;
            });
        } catch (RuleViolation | DataAccessException ex) {
            String message = ex instanceof RuleViolation ? ex.getMessage() : "保存失败，请按原请求重试";
            transaction.executeWithoutResult(status -> {
                Long existingLedger = ledger;
                if (ledger != null && store.number("SELECT COUNT(*) FROM ledger WHERE id=?", ledger) == 0) {
                    existingLedger = null;
                }
                store.log(existingLedger, actor, action, object, "REJECTED", message, "", token);
            });
            throw new RuleViolation(message);
        }
    }

    private static String auditResult(String action, String result) {
        return "invite".equals(action) ? "已创建邀请" : "结果 " + result;
    }

    private static String digest(String payload) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
