package edu.lab.ledger.access;

import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Service;

@Service
public class AccountService {
    private final Store store;
    private final PasswordEncoder encoder;

    public AccountService(Store store, PasswordEncoder encoder) {
        this.store = store;
        this.encoder = encoder;
    }

    public static String username(String raw) {
        String value = Inputs.required(raw, 40, "账号").toLowerCase(Locale.ROOT);
        RuleViolation.require(value.matches("[a-z0-9_.-]{3,40}"), "账号须为 3–40 个英文字母、数字或 . _ -");
        return value;
    }

    public long register(String username, String displayName, String password) {
        return create(username, displayName, password, false);
    }

    long create(String username, String displayName, String password, boolean admin) {
        String name = username(username);
        String display = Inputs.required(displayName, 60, "显示名称");
        RuleViolation.require(password != null && password.length() >= 8
                && password.getBytes(StandardCharsets.UTF_8).length <= 72, "密码至少 8 个字符，最多 72 字节");
        try {
            return store.insert("""
                    INSERT INTO app_user(username, display_name, password_hash, platform_admin)
                    VALUES (?, ?, ?, ?)
                    """, name, display, encoder.encode(password), admin);
        } catch (DuplicateKeyException ex) {
            throw new RuleViolation("账号已被使用");
        }
    }
}

@Configuration
class SecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService userDetails(Store store) {
        return username -> store.first("""
                SELECT username, password_hash, enabled FROM app_user WHERE username=?
                """, (rs, row) -> User.withUsername(rs.getString(1)).password(rs.getString(2))
                .roles("USER").disabled(!rs.getBoolean(3)).build(), username.strip().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new UsernameNotFoundException("账号不存在"));
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(auth -> auth
                        .requestMatchers("/login", "/register", "/css/**", "/error").permitAll()
                        .anyRequest().authenticated())
                .formLogin(login -> login.loginPage("/login").defaultSuccessUrl("/"))
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                .build();
    }

    @Bean
    ApplicationRunner provisionAdmin(AccountService accounts, Store store,
                                     @Value("${ledger.admin.username:}") String user,
                                     @Value("${ledger.admin.password:}") String password) {
        return args -> {
            if (!user.isBlank()) {
                String name = AccountService.username(user);
                var existing = store.first("SELECT platform_admin FROM app_user WHERE username=?",
                        (rs, row) -> rs.getBoolean(1), name);
                if (existing.isEmpty()) {
                    accounts.create(name, "平台管理员", password, true);
                } else {
                    RuleViolation.require(existing.orElseThrow(), "平台管理员账号与已有普通账号冲突");
                }
            }
        };
    }
}
