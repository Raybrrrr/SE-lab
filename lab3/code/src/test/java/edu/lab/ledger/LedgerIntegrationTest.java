package edu.lab.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.lab.ledger.access.AccountService;
import edu.lab.ledger.access.BusinessRequests;
import edu.lab.ledger.entry.EntryData.Draft;
import edu.lab.ledger.entry.EntryData.Status;
import edu.lab.ledger.entry.EntryService;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.membership.LedgerService;
import edu.lab.ledger.query.QueryService;
import edu.lab.ledger.review.ChangeService;
import edu.lab.ledger.settlement.SettlementService;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:ledger-tests;DB_CLOSE_DELAY=-1",
    "spring.thymeleaf.cache=false",
    "ledger.admin.username=labadmin",
    "ledger.admin.password=test-admin-password"
})
@AutoConfigureMockMvc(addFilters = false)
class LedgerIntegrationTest {
    @Autowired private Store store;
    @Autowired private AccountService accounts;
    @Autowired private LedgerService ledgers;
    @Autowired private EntryService entries;
    @Autowired private ChangeService changes;
    @Autowired private SettlementService settlements;
    @Autowired private FundService fund;
    @Autowired private QueryService queries;
    @Autowired private BusinessRequests requests;
    @Autowired private MockMvc mvc;

    private long alice;
    private long bob;
    private long carol;
    private long ledger;
    private List<Long> members;
    private String suffix;

    @BeforeEach
    void createSharedLedger() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        alice = accounts.register("alice-" + suffix, "阿丽", "test-password");
        bob = accounts.register("bob-" + suffix, "小博", "test-password");
        carol = accounts.register("carol-" + suffix, "卡罗", "test-password");
        ledger = mutate(null, alice, "create", () -> ledgers.create(alice, "测试账本", "测试三人记账"));
        String bobInvite = ledgers.invite(ledger, alice, "bob-" + suffix, 24);
        String carolInvite = ledgers.invite(ledger, alice, "carol-" + suffix, 24);
        mutate(ledger, bob, "join", () -> ledgers.accept(bob, bobInvite));
        mutate(ledger, carol, "join", () -> ledgers.accept(carol, carolInvite));
        members = store.list("""
                SELECT id FROM membership WHERE ledger_id=? ORDER BY id
                """, (rs, row) -> rs.getLong(1), ledger);
    }

    @Test
    void equalRefundUsesOriginalRoundingAndSupportsMultipleRefunds() {
        long entry = approveExpense("10.00", "EQUAL", Map.of());
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsExactly(334L, 334L, 334L);
        assertThat(fund.expectedRounding(ledger)).isEqualTo(2);
        long preview = mutate(ledger, alice, "preview", () -> settlements.create(ledger, alice, null, null));
        payAndFinish(preview);
        assertThat(fund.cash(ledger)).isEqualTo(2);

        approveRefund(entry, "1.00");
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsExactly(300L, 300L, 300L);
        assertThat(fund.expectedRounding(ledger)).isZero();
        assertThat(fund.cash(ledger)).isEqualTo(2);
        long next = mutate(ledger, alice, "preview", () -> settlements.create(ledger, alice, null, null));
        assertThat(store.number("SELECT SUM(amount) FROM obligation WHERE preview_id=? AND payer_id=0", next))
                .isEqualTo(2);
        payAndFinish(next);
        assertThat(fund.cash(ledger)).isZero();
        approveRefund(entry, "9.00");
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsOnly(0L);
        assertThat(queries.categories(ledger).get(0).get("expense")).asString().isEqualTo("0");
        assertThatThrownBy(() -> submitRefund(entry, "0.01")).isInstanceOf(RuleViolation.class)
                .hasMessageContaining("累计退款");
    }

    @Test
    void specifiedRefundUsesRemainingSharesAndStableRemainders() {
        long entry = approveExpense("10.00", "SPECIFIED",
                Map.of(members.get(0), "2.00", members.get(1), "3.00", members.get(2), "5.00"));
        approveRefund(entry, "1.00");
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsExactly(180L, 270L, 450L);
        approveRefund(entry, "0.01");
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsExactly(180L, 270L, 449L);
        approveRefund(entry, "8.99");
        assertThat(changes.position(entries.get(ledger, entry)).shares().values()).containsOnly(0L);
        assertThat(Money.proportionalRefund(1, Map.of(2L, 1L, 1L, 1L))).containsEntry(1L, 1L).containsEntry(2L, 0L);
    }

    @Test
    void staleAndSelfReviewAreRejectedAndRequestReplayDoesNotDuplicate() {
        UUID request = UUID.randomUUID();
        Draft original = draft("10.00", "EQUAL", Map.of());
        String entryId = requests.run(ledger, alice, request, "submit", "entry", "draft",
                () -> Long.toString(entries.submit(ledger, alice, original, false)));
        long entry = Long.parseLong(entryId);
        assertThat(requests.run(ledger, alice, request, "submit", "entry", "draft",
                () -> { throw new AssertionError("重放不应再次执行"); })).isEqualTo(entryId);
        assertThatThrownBy(() -> requests.run(ledger, alice, request, "submit", "entry", "different",
                () -> entryId)).isInstanceOf(RuleViolation.class).hasMessageContaining("不同内容");
        assertThatThrownBy(() -> mutate(ledger, alice, "review",
                () -> entries.review(ledger, alice, entry, 1, true, "")))
                .isInstanceOf(RuleViolation.class).hasMessageContaining("自己的记录");
        mutate(ledger, alice, "edit",
                () -> entries.revise(ledger, alice, entry, 1, draft("11.00", "EQUAL", Map.of()), "修改金额", false));
        assertThatThrownBy(() -> mutate(ledger, bob, "review",
                () -> entries.review(ledger, bob, entry, 1, true, "")))
                .isInstanceOf(RuleViolation.class).hasMessageContaining("版本已变化");
        mutate(ledger, bob, "review", () -> entries.review(ledger, bob, entry, 2, true, ""));
        assertThat(entries.get(ledger, entry).status()).isEqualTo(Status.APPROVED);
    }

    @Test
    void correctionAndFinalizationRollbackWithoutLosingConfirmedPayments() {
        long entry = approveExpense("9.00", "EQUAL", Map.of());
        long correction = mutate(ledger, alice, "change", () -> changes.submit(ledger, alice, entry, 1,
                ChangeService.Kind.CORRECT, draft("12.00", "EQUAL", Map.of()), null, null, null, "更正金额"));
        store.update("ALTER TABLE entry_version ADD CONSTRAINT test_block_replacement CHECK(amount <> 1200)");
        try {
            assertThatThrownBy(() -> mutate(ledger, bob, "review",
                    () -> changes.decide(ledger, bob, correction, "APPROVE", "")))
                    .isInstanceOf(RuleViolation.class);
            assertThat(entries.get(ledger, entry).status()).isEqualTo(Status.APPROVED);
            assertThat(store.number("SELECT COUNT(*) FROM ledger_entry WHERE replaces_id=?", entry)).isZero();
        } finally {
            store.update("ALTER TABLE entry_version DROP CONSTRAINT test_block_replacement");
        }
        mutate(ledger, bob, "review", () -> changes.decide(ledger, bob, correction, "APPROVE", ""));
        assertThat(entries.get(ledger, entry).status()).isEqualTo(Status.VOIDED);
        long preview = mutate(ledger, alice, "preview", () -> settlements.create(ledger, alice, null, null));
        assertThatThrownBy(() -> mutate(ledger, alice, "finalize",
                () -> settlements.finalizePreview(ledger, alice, preview))).hasMessageContaining("确认结清");
        pay(preview);
        store.update("ALTER TABLE ledger_entry ADD CONSTRAINT test_block_final CHECK(settlement_id IS NULL OR ledger_id<>" + ledger + ")");
        try {
            assertThatThrownBy(() -> mutate(ledger, alice, "finalize",
                    () -> settlements.finalizePreview(ledger, alice, preview))).isInstanceOf(RuleViolation.class);
            assertThat(store.number("SELECT COUNT(*) FROM settlement WHERE preview_id=?", preview)).isZero();
            assertThat(store.number("""
                    SELECT COUNT(*) FROM receipt r JOIN payment t ON t.id=r.payment_id
                    JOIN obligation o ON o.id=t.obligation_id WHERE o.preview_id=?
                    """, preview)).isGreaterThan(0);
        } finally {
            store.update("ALTER TABLE ledger_entry DROP CONSTRAINT test_block_final");
        }
        long official = mutate(ledger, alice, "finalize", () -> settlements.finalizePreview(ledger, alice, preview));
        assertThat(mutate(ledger, bob, "finalize", () -> settlements.finalizePreview(ledger, bob, preview)))
                .isEqualTo(official);
    }

    @Test
    void memberAndReadOnlyAdminPagesRender() throws Exception {
        long id = approveExpense("10.00", "EQUAL", Map.of());
        approveRefund(id, "1.00");
        long preview = mutate(ledger, alice, "preview", () -> settlements.create(ledger, alice, null, null));
        var user = (java.security.Principal) () -> "alice-" + suffix;
        var admin = (java.security.Principal) () -> "labadmin";
        // Filters are disabled only for template rendering below; security checks also live in the services.
        for (String tab : List.of("overview", "statistics", "members", "entries", "new-entry", "review",
                "fund", "settlement", "logs")) {
            mvc.perform(get("/books/{id}", ledger).param("tab", tab).principal(user))
                    .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("测试账本")));
        }
        mvc.perform(get("/books/{id}", ledger).param("tab", "settlement")
                        .param("preview", Long.toString(preview)).principal(user))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("preview=" + preview + "#payment-due")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"payment-due\"")));
        long pending = mutate(ledger, alice, "submit",
                () -> entries.submit(ledger, alice, draft("6.00", "EQUAL", Map.of()), false));
        var reviewer = (java.security.Principal) () -> "bob-" + suffix;
        mvc.perform(get("/books/{id}", ledger).param("tab", "review").principal(reviewer))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "/entries/" + pending + "?review=true")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("#entry-review")));
        mvc.perform(get("/books/{ledger}/entries/{id}", ledger, id).principal(user))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("当前承担 ¥3.00")));
        mvc.perform(get("/books/{ledger}/entries/{id}", ledger, id).param("platform", "true").principal(admin))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("版本历史")));
        mvc.perform(get("/books/{id}", ledger).param("tab", "logs").principal(admin))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("无权访问")));
    }

    @Test
    void partialPaymentDisputeAndCorrectionRequireCurrentReceiverAndVersion() {
        approveExpense("9.00", "EQUAL", Map.of());
        long preview = mutate(ledger, alice, "preview", () -> settlements.create(ledger, alice, null, null));
        long obligation = store.number("SELECT id FROM obligation WHERE preview_id=? AND payer_id=?", preview, bob);
        long payment = mutate(ledger, bob, "pay",
                () -> settlements.recordPayment(ledger, bob, obligation, "1.00", "第一笔付款"));
        assertThatThrownBy(() -> mutate(ledger, carol, "confirm",
                () -> settlements.confirm(ledger, carol, payment, 1))).hasMessageContaining("对应收款人");
        mutate(ledger, alice, "dispute", () -> settlements.dispute(ledger, alice, payment, 1, "实收 0.80 元"));
        mutate(ledger, bob, "revise-payment",
                () -> settlements.revisePayment(ledger, bob, payment, 2, "0.80", "更正实付"));
        assertThatThrownBy(() -> mutate(ledger, alice, "confirm",
                () -> settlements.confirm(ledger, alice, payment, 1))).hasMessageContaining("已变化");
        long receipt = mutate(ledger, alice, "confirm", () -> settlements.confirm(ledger, alice, payment, 3));
        assertThat(mutate(ledger, alice, "confirm", () -> settlements.confirm(ledger, alice, payment, 3)))
                .isEqualTo(receipt);
        assertThat(store.number("SELECT SUM(amount) FROM receipt WHERE payment_id=?", payment)).isEqualTo(80);
        assertThatThrownBy(() -> mutate(ledger, alice, "finalize",
                () -> settlements.finalizePreview(ledger, alice, preview))).hasMessageContaining("确认结清");
    }

    @Test
    void delegatedInviteCanBeRevokedAndHistoryRemainsAccessible() {
        assertThatThrownBy(() -> ledgers.invite(ledger, bob, null, 24)).hasMessageContaining("邀请权限");
        mutate(ledger, alice, "grant", () -> {
            ledgers.setInvitePermission(ledger, alice, bob, true);
            return 0;
        });
        String token = ledgers.invite(ledger, bob, null, 24);
        long guest = accounts.register("guest-" + suffix, "访客", "test-password");
        mutate(ledger, alice, "revoke", () -> {
            ledgers.setInvitePermission(ledger, alice, bob, false);
            return 0;
        });
        assertThatThrownBy(() -> mutate(ledger, guest, "join", () -> ledgers.accept(guest, token)))
                .hasMessageContaining("邀请权限");
        mutate(ledger, alice, "hide", () -> {
            ledgers.hide(ledger, alice, true);
            return 0;
        });
        assertThat(store.number("SELECT COUNT(*) FROM ledger WHERE id=? AND hidden", ledger)).isEqualTo(1);
        assertThat(store.number("SELECT COUNT(*) FROM membership WHERE ledger_id=?", ledger)).isEqualTo(3);
        assertThat(store.number("SELECT COUNT(*) FROM audit_log WHERE ledger_id=?", ledger)).isGreaterThan(0);
    }

    private long approveExpense(String amount, String split, Map<Long, String> values) {
        long id = mutate(ledger, alice, "submit",
                () -> entries.submit(ledger, alice, draft(amount, split, values), false));
        mutate(ledger, bob, "review", () -> entries.review(ledger, bob, id, 1, true, ""));
        return id;
    }

    private Draft draft(String amount, String split, Map<Long, String> values) {
        return new Draft("EXPENSE", split, "采购", amount, alice,
                LocalDate.now().minusDays(2) + "T12:00:00", "宿舍", null, members, values);
    }

    private long submitRefund(long entry, String amount) {
        return mutate(ledger, alice, "change", () -> changes.submit(ledger, alice, entry, 1,
                ChangeService.Kind.REFUND, null, amount, alice, store.now().toString(), "商家退款"));
    }

    private void approveRefund(long entry, String amount) {
        long change = submitRefund(entry, amount);
        mutate(ledger, carol, "review", () -> changes.decide(ledger, carol, change, "APPROVE", ""));
    }

    private void payAndFinish(long preview) {
        pay(preview);
        mutate(ledger, alice, "finalize", () -> settlements.finalizePreview(ledger, alice, preview));
    }

    private void pay(long preview) {
        var obligations = store.list("""
                SELECT id, payer_id, receiver_id, amount FROM obligation WHERE preview_id=? ORDER BY id
                """, (rs, row) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)}, preview);
        for (long[] obligation : obligations) {
            long payer = obligation[1] == 0 ? alice : obligation[1];
            long receiver = obligation[2] == 0 ? alice : obligation[2];
            long payment = mutate(ledger, payer, "pay", () -> settlements.recordPayment(ledger, payer,
                    obligation[0], Money.yuan(obligation[3]), "已线下支付"));
            mutate(ledger, receiver, "confirm", () -> settlements.confirm(ledger, receiver, payment, 1));
        }
    }

    private long mutate(Long book, long actor, String action, LongSupplier work) {
        return Long.parseLong(requests.run(book, actor, UUID.randomUUID(), action, "test", action,
                () -> Long.toString(work.getAsLong())));
    }
}
