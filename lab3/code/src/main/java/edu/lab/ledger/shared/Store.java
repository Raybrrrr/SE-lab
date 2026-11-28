package edu.lab.ledger.shared;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class Store {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public Store(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock).withNano(0);
    }

    public int update(String sql, Object... values) {
        return jdbc.update(sql, values);
    }

    public long insert(String sql, Object... values) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[]{"ID"});
            for (int index = 0; index < values.length; index++) {
                statement.setObject(index + 1, values[index]);
            }
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    public long number(String sql, Object... values) {
        return jdbc.queryForObject(sql, Long.class, values);
    }

    public <T> List<T> list(String sql, RowMapper<T> mapper, Object... values) {
        return jdbc.query(sql, mapper, values);
    }

    public List<Map<String, Object>> rows(String sql, Object... values) {
        return jdbc.queryForList(sql, values);
    }

    public <T> Optional<T> first(String sql, RowMapper<T> mapper, Object... values) {
        return list(sql, mapper, values).stream().findFirst();
    }

    public <T> T get(String sql, RowMapper<T> mapper, Object... values) {
        return first(sql, mapper, values).orElseThrow(() -> new RuleViolation("对象不存在或无法访问"));
    }

    public void log(Long ledger, long actor, String action, String object, String outcome,
                    String reason, String detail, java.util.UUID request) {
        update("""
                INSERT INTO audit_log(ledger_id, actor_id, action, object_ref, outcome, reason, details,
                                      request_id, logged_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ledger, actor, action, object, outcome, reason, detail, request, now());
    }
}
