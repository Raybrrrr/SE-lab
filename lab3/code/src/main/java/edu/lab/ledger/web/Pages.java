package edu.lab.ledger.web;

import edu.lab.ledger.access.AccountService;
import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.EntryData;
import edu.lab.ledger.entry.EntryService;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.membership.LedgerService;
import edu.lab.ledger.query.QueryService;
import edu.lab.ledger.review.ChangeService;
import edu.lab.ledger.shared.RuleViolation;
import edu.lab.ledger.shared.Store;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

@Controller
public class Pages {
    private final AccountService accounts;
    private final PermissionService permissions;
    private final LedgerService ledgers;
    private final QueryService queries;
    private final EntryService entries;
    private final ChangeService changes;
    private final FundService fund;
    private final Store store;

    public Pages(AccountService accounts, PermissionService permissions, LedgerService ledgers, QueryService queries,
                 EntryService entries, ChangeService changes, FundService fund, Store store) {
        this.accounts = accounts;
        this.permissions = permissions;
        this.ledgers = ledgers;
        this.queries = queries;
        this.entries = entries;
        this.changes = changes;
        this.fund = fund;
        this.store = store;
    }

    @GetMapping("/login")
    public String login() {
        return "login";
    }

    @GetMapping("/register")
    public String register() {
        return "register";
    }

    @PostMapping("/register")
    public String register(@RequestParam String username, @RequestParam String displayName,
                           @RequestParam String password, RedirectAttributes flash) {
        try {
            accounts.register(username, displayName, password);
            flash.addFlashAttribute("notice", "账号已创建，请登录");
            return "redirect:/login";
        } catch (RuleViolation ex) {
            flash.addFlashAttribute("error", ex.getMessage());
            return "redirect:/register";
        }
    }

    @GetMapping("/")
    public String home(@RequestParam(defaultValue = "false") boolean history,
                       @RequestParam(defaultValue = "false") boolean platform, Principal principal, Model model) {
        var account = permissions.account(principal.getName());
        model.addAttribute("account", account);
        model.addAttribute("history", history);
        model.addAttribute("platform", platform);
        model.addAttribute("books", ledgers.books(account, history, platform));
        return "home";
    }

    @GetMapping("/join/{token}")
    public String join(@PathVariable String token, Model model) {
        model.addAttribute("inviteToken", token);
        return "join";
    }

    @GetMapping("/books/{ledger}")
    public String book(@PathVariable long ledger, @RequestParam MultiValueMap<String, String> fields,
                       Principal principal, Model model) {
        WebInputs input = new WebInputs(fields);
        var account = permissions.account(principal.getName());
        boolean platform = "true".equals(input.raw("platform"));
        if (platform) {
            RuleViolation.require(account.admin(), "当前账号没有平台账务查看权限");
        }
        var book = platform ? permissions.entryRead(ledger, account) : permissions.memberRead(ledger, account.id());
        boolean historical = !platform && permissions.activeMember(ledger, account.id()).isEmpty();
        String tab = platform ? "entries" : fields.getFirst("tab");
        if (tab == null) {
            tab = historical ? "entries" : "overview";
        }
        RuleViolation.require(!historical || List.of("entries", "logs").contains(tab),
                "归档只开放参与期间的收支与日志");
        bookModel(model, book, account, platform, historical, tab);
        switch (tab) {
            case "overview" -> dashboard(ledger, account, model);
            case "statistics" -> statistics(ledger, model);
            case "new-entry" -> {
                permissions.writable(ledger, account.id());
                draftOptions(model, ledger);
            }
            case "review" -> {
                String requestedMode = input.optional("mode");
                String mode = requestedMode == null ? "pending" : requestedMode;
                model.addAttribute("reviewMode", mode);
                var rows = queries.reviewQueue(ledger, account.id(), mode, input.page());
                paginate(model, fields, "/books/" + ledger, input.page(), rows);
                var selection = selectRow(model, fields, ledger, rows, "item_key");
                if (selection != null && selection.get("payload") instanceof String payload) {
                    model.addAttribute("reviewPayload", changes.decode(payload));
                }
            }
            case "members" -> model.addAttribute("members", ledgers.members(ledger));
            case "entries" -> {
                var rows = queries.entries(ledger, account, platform, input.filters());
                paginate(model, fields, "/books/" + ledger, input.page(), rows);
                selectRow(model, fields, ledger, rows, "id");
            }
            case "fund" -> fundPage(ledger, model);
            case "settlement" -> settlementPage(ledger, input.optionalId("preview"), model);
            case "logs" -> {
                var rows = queries.logs(ledger, account.id(), input.day("from"), input.day("to"),
                        input.optionalId("user"), input.optional("action"), input.optional("object"), input.page());
                paginate(model, fields, "/books/" + ledger, input.page(), rows);
                selectRow(model, fields, ledger, rows, "id");
            }
            default -> throw new RuleViolation("页面不存在");
        }
        return "book";
    }

    @GetMapping("/books/{ledger}/entries/{id}")
    public String detail(@PathVariable long ledger, @PathVariable long id,
                         @RequestParam(defaultValue = "false") boolean platform,
                         @RequestParam(defaultValue = "false") boolean review,
                         @RequestParam(required = false) Long change,
                         Principal principal, Model model) {
        var account = permissions.account(principal.getName());
        queries.detailPermission(ledger, account, platform, id);
        var book = permissions.ledger(ledger);
        boolean historical = !platform && permissions.activeMember(ledger, account.id()).isEmpty();
        bookModel(model, book, account, platform, historical, !platform && !historical && review ? "review" : "entries");
        model.addAttribute("selectedChange", change);
        var entry = entries.get(ledger, id);
        var versions = queries.versions(ledger, account.id(), platform, id);
        RuleViolation.require(!versions.isEmpty(), "该记录的版本超出你的参与期间");
        int version = ((Number) versions.get(0).get("version_no")).intValue();
        EntryData data = entries.data(id, version);
        model.addAttribute("entry", entry);
        model.addAttribute("draft", data);
        model.addAttribute("versions", versions);
        model.addAttribute("splits", queries.splits(id, version));
        if (!platform && !historical) {
            var requests = queries.changes(id);
            for (var request : requests) {
                var payload = changes.decode((String) request.get("payload"));
                request.put("replacement", payload.replacement());
                request.put("merchantRefund", payload.merchantRefund());
                request.put("receivedAt", payload.receivedAt());
                if (payload.receiver() != null) {
                    request.put("refundReceiver", store.get("SELECT display_name FROM app_user WHERE id=?",
                            (rs, row) -> rs.getString(1), payload.receiver()));
                    request.put("refundSplits", queries.refundSplits(((Number) request.get("id")).longValue()));
                }
            }
            model.addAttribute("changes", requests);
            model.addAttribute("reviews", queries.reviews(id));
            draftOptions(model, ledger);
            if (entry.status() == EntryData.Status.APPROVED) {
                model.addAttribute("position", changes.position(entry));
            }
        }
        return "detail";
    }

    private void bookModel(Model model, PermissionService.Ledger book, PermissionService.Account account,
                           boolean platform, boolean historical, String tab) {
        model.addAttribute("book", book);
        model.addAttribute("account", account);
        model.addAttribute("platform", platform);
        model.addAttribute("historical", historical);
        model.addAttribute("tab", tab);
        model.addAttribute("pageTitle", platform ? "账务明细只读" : switch (tab) {
            case "overview" -> "账本总览";
            case "entries" -> "收支明细";
            case "new-entry" -> "记一笔";
            case "review" -> "审核中心";
            case "statistics" -> "统计与预算";
            case "members" -> "成员管理";
            case "fund" -> "公共资金";
            case "settlement" -> "结算与付款";
            case "logs" -> "操作日志";
            default -> book.name();
        });
        model.addAttribute("writable", !platform && !historical && book.open());
        model.addAttribute("owner", !platform && !historical && book.ownerId() == account.id());
        model.addAttribute("actionBase", "/books/" + book.id() + "/actions/");
        model.addAttribute("now", store.now());
        if (!platform && !historical) {
            var member = permissions.member(book.id(), account.id());
            model.addAttribute("inviter", book.ownerId() == account.id() || member.canInvite());
            model.addAttribute("pendingReviews", queries.pendingFor(book.id(), account.id()));
        }
    }

    private void draftOptions(Model model, long ledger) {
        model.addAttribute("activeMembers", ledgers.members(ledger).stream()
                .filter(member -> member.get("exited_at") == null).toList());
        model.addAttribute("activities", queries.activities(ledger));
    }

    private void dashboard(long ledger, PermissionService.Account account, Model model) {
        totals(ledger, model);
        var filters = new QueryService.Filters(null, null, null, null, null, null, null, null, 0);
        model.addAttribute("recent", queries.entries(ledger, account, false, filters).stream().limit(5).toList());
        model.addAttribute("roster", ledgers.members(ledger).stream().filter(row -> row.get("exited_at") == null).toList());
        model.addAttribute("expectedIncome", fund.expectedIncome(ledger));
        model.addAttribute("budgets", queries.budgets(ledger).stream().limit(3).toList());
        long personal = queries.memberTotals(ledger).stream()
                .filter(row -> ((Number) row.get("account_id")).longValue() == account.id())
                .mapToLong(row -> ((Number) row.get("outstanding")).longValue()).findFirst().orElse(0L);
        model.addAttribute("personalBalance", personal);
    }

    private void statistics(long ledger, Model model) {
        totals(ledger, model);
        model.addAttribute("memberTotals", queries.memberTotals(ledger));
        model.addAttribute("activities", queries.activities(ledger));
        model.addAttribute("budgets", queries.budgets(ledger));
        model.addAttribute("budgetHistory", queries.budgetHistory(ledger));
    }

    private void totals(long ledger, Model model) {
        var categories = queries.categories(ledger);
        long income = categories.stream().mapToLong(row -> ((Number) row.get("income")).longValue()).sum();
        long expense = categories.stream().mapToLong(row -> ((Number) row.get("expense")).longValue()).sum();
        model.addAttribute("income", income);
        model.addAttribute("expense", expense);
        model.addAttribute("net", income - expense);
        model.addAttribute("cash", fund.cash(ledger));
        model.addAttribute("categories", categories);
    }

    private void fundPage(long ledger, Model model) {
        model.addAttribute("cash", fund.cash(ledger));
        model.addAttribute("expectedIncome", fund.expectedIncome(ledger));
        model.addAttribute("expectedRounding", fund.expectedRounding(ledger));
        model.addAttribute("openFundClaim", queries.openFundClaim(ledger));
        model.addAttribute("flows", fund.flows(ledger));
        model.addAttribute("members", ledgers.members(ledger));
        model.addAttribute("unreceived", store.rows("""
                SELECT i.entry_id, MAX(i.category) AS category, SUM(i.income) AS amount
                FROM accounting_item i LEFT JOIN fund_receipt r ON r.entry_id=i.entry_id
                WHERE i.ledger_id=? AND i.active AND r.entry_id IS NULL AND i.income<>0
                GROUP BY i.entry_id HAVING SUM(i.income)>0 ORDER BY i.entry_id
                """, ledger));
    }

    private void settlementPage(long ledger, Long selected, Model model) {
        model.addAttribute("cash", fund.cash(ledger));
        model.addAttribute("expectedIncome", fund.expectedIncome(ledger));
        model.addAttribute("fundClaim", queries.openFundClaim(ledger));
        var previews = store.rows("""
                SELECT p.id, p.kind, p.created_at, p.from_day, p.through_day, p.cash_snapshot,
                       s.id AS official_id, s.settled_at
                FROM preview p LEFT JOIN settlement s ON s.preview_id=p.id
                WHERE p.ledger_id=? ORDER BY s.id NULLS FIRST, p.id DESC
                """, ledger);
        model.addAttribute("previews", previews);
        if (previews.isEmpty()) {
            return;
        }
        Map<String, Object> preview = selected == null ? previews.get(0) : previews.stream()
                .filter(row -> ((Number) row.get("id")).longValue() == selected)
                .findFirst().orElseThrow(() -> new RuleViolation("结算预览不存在"));
        long previewId = ((Number) preview.get("id")).longValue();
        model.addAttribute("preview", preview);
        model.addAttribute("items", store.rows("""
                SELECT p.entry_id, p.version_no, i.id, i.change_id, i.category, i.expense, i.income, i.expected_fund
                FROM preview_item p JOIN accounting_item i ON i.id=p.item_id WHERE p.preview_id=? ORDER BY i.id
                """, previewId));
        model.addAttribute("snapshot", store.rows("""
                SELECT p.account_id, p.advanced, p.share, p.claim, COALESCE(u.display_name, '公共资金') AS name
                FROM preview_member p LEFT JOIN app_user u ON u.id=p.account_id
                WHERE p.preview_id=? ORDER BY p.account_id
                """, previewId));
        var obligations = store.rows("""
                SELECT o.id, o.payer_id, o.receiver_id, o.amount, COALESCE(p.display_name, '公共资金') AS payer,
                       COALESCE(q.display_name, '公共资金') AS receiver,
                       o.amount - COALESCE((SELECT SUM(r.amount) FROM payment t JOIN receipt r
                           ON r.payment_id=t.id WHERE t.obligation_id=o.id), 0) AS outstanding,
                       o.amount - COALESCE((SELECT SUM(t.amount) FROM payment t WHERE t.obligation_id=o.id), 0)
                           AS unregistered
                FROM obligation o LEFT JOIN app_user p ON p.id=o.payer_id LEFT JOIN app_user q ON q.id=o.receiver_id
                WHERE o.preview_id=? ORDER BY o.id
                """, previewId);
        model.addAttribute("obligations", obligations);
        model.addAttribute("settlementTotal", obligations.stream().mapToLong(row -> ((Number) row.get("amount"))
                .longValue()).sum());
        model.addAttribute("settlementOutstanding", obligations.stream().mapToLong(row -> ((Number) row.get("outstanding"))
                .longValue()).sum());
        model.addAttribute("payments", store.rows("""
                SELECT t.id, t.obligation_id, t.amount, t.status, t.version_no, t.note, t.registered_at,
                       o.payer_id, o.receiver_id, r.id AS receipt_id, r.confirmed_at, r.receiver_id AS confirmer
                FROM payment t JOIN obligation o ON o.id=t.obligation_id
                LEFT JOIN receipt r ON r.payment_id=t.id WHERE o.preview_id=? ORDER BY t.id
                """, previewId));
    }

    private static Map<String, Object> selectRow(Model model, MultiValueMap<String, String> fields, long ledger,
                                                 List<Map<String, Object>> rows, String key) {
        if (rows.isEmpty()) {
            return null;
        }
        var visible = rows.stream().limit(50).toList();
        String selection = fields.getFirst("selected");
        var selected = visible.stream().filter(row -> row.get(key).toString().equals(selection))
                .findFirst().orElse(visible.get(0));
        model.addAttribute("selection", selected);
        var base = UriComponentsBuilder.fromPath("/books/" + ledger).queryParams(fields);
        var links = new LinkedHashMap<String, String>();
        visible.forEach(row -> {
            String id = row.get(key).toString();
            links.put(id, base.cloneBuilder().replaceQueryParam("selected", id).build().encode().toUriString());
        });
        model.addAttribute("rowLinks", links);
        return selected;
    }

    private static void paginate(Model model, MultiValueMap<String, String> fields, String path,
                                 int page, List<Map<String, Object>> rows) {
        model.addAttribute("rows", rows.stream().limit(50).toList());
        var uri = UriComponentsBuilder.fromPath(path).queryParams(fields);
        if (page > 0) {
            model.addAttribute("previous", uri.cloneBuilder().replaceQueryParam("page", page - 1)
                    .build().encode().toUriString());
        }
        if (rows.size() > 50) {
            model.addAttribute("next", uri.replaceQueryParam("page", page + 1).build().encode().toUriString());
        }
        model.addAttribute("filters", fields.toSingleValueMap());
    }
}
