package edu.lab.ledger.web;

import edu.lab.ledger.access.BusinessRequests;
import edu.lab.ledger.access.PermissionService;
import edu.lab.ledger.entry.EntryService;
import edu.lab.ledger.fund.FundService;
import edu.lab.ledger.membership.LedgerService;
import edu.lab.ledger.query.QueryService;
import edu.lab.ledger.review.ChangeService;
import edu.lab.ledger.settlement.SettlementService;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.Set;
import org.springframework.stereotype.Controller;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class LedgerCommands {
    private static final Set<String> ENTRY_DETAIL = Set.of(
            "edit", "resubmit", "withdraw", "approve", "reject", "change", "change-decision");

    private final PermissionService permissions;
    private final BusinessRequests requests;
    private final LedgerService ledgers;
    private final EntryService entries;
    private final ChangeService changes;
    private final FundService fund;
    private final SettlementService settlements;
    private final QueryService queries;

    public LedgerCommands(PermissionService permissions, BusinessRequests requests, LedgerService ledgers,
                          EntryService entries, ChangeService changes, FundService fund,
                          SettlementService settlements, QueryService queries) {
        this.permissions = permissions;
        this.requests = requests;
        this.ledgers = ledgers;
        this.entries = entries;
        this.changes = changes;
        this.fund = fund;
        this.settlements = settlements;
        this.queries = queries;
    }

    @PostMapping("/books")
    public String create(@RequestParam MultiValueMap<String, String> fields, Principal principal,
                         RedirectAttributes flash) {
        WebInputs input = new WebInputs(fields);
        long actor = permissions.account(principal.getName()).id();
        try {
            String id = requests.run(null, actor, input.token(), "CREATE_LEDGER", "ledger", input.canonical(),
                    () -> String.valueOf(ledgers.create(actor, input.raw("name"), input.raw("purpose"))));
            return "redirect:/books/" + id;
        } catch (RuleViolation ex) {
            flash.addFlashAttribute("error", ex.getMessage());
            return "redirect:/";
        }
    }

    @PostMapping("/invitations/accept")
    public String accept(@RequestParam MultiValueMap<String, String> fields, Principal principal,
                         RedirectAttributes flash) {
        WebInputs input = new WebInputs(fields);
        long actor = permissions.account(principal.getName()).id();
        try {
            String token = Inputs.required(input.raw("token"), 36, "邀请码");
            long book = ledgers.inviteLedger(token);
            String id = requests.run(book, actor, input.token(), "ACCEPT_INVITE", "ledger:" + book,
                    input.canonical(), () -> String.valueOf(ledgers.accept(actor, token)));
            return "redirect:/books/" + id;
        } catch (RuleViolation ex) {
            flash.addFlashAttribute("error", ex.getMessage());
            return "redirect:/";
        }
    }

    @PostMapping("/books/{ledger}/actions/{action}")
    public String command(@PathVariable long ledger, @PathVariable String action,
                          @RequestParam MultiValueMap<String, String> fields, Principal principal,
                          HttpSession session, RedirectAttributes flash) {
        WebInputs input = new WebInputs(fields);
        long actor = permissions.account(principal.getName()).id();
        String page = switch (action) {
            case "invite", "grant", "transfer", "exit", "remove", "hide", "unhide", "close" -> "members";
            case "activity", "budget" -> "statistics";
            case "submit" -> "new-entry";
            case "income", "distribution" -> "fund";
            case "preview", "pay", "revise-payment", "dispute", "confirm", "finalize" -> "settlement";
            default -> "entries";
        };
        String back = "/books/" + ledger + "?tab=" + page;
        String payload = input.canonical();
        try {
            String challenge = actor + ":" + ledger + ":" + input.token() + ":" + payload;
            boolean proceed = "yes".equals(input.raw("continueSimilar"))
                    && challenge.equals(session.getAttribute("similar"));
            String result = requests.run(ledger, actor, input.token(), action, object(ledger, action, input),
                    payload, () -> apply(ledger, actor, action, input, proceed));
            if ("invite".equals(action)) {
                flash.addFlashAttribute("invitation", "/join/" + result);
            }
            flash.addFlashAttribute("notice", "操作已保存");
            if ("submit".equals(action)) {
                return "redirect:/books/" + ledger + "/entries/" + result;
            }
            if (ENTRY_DETAIL.contains(action)) {
                long entry = "change-decision".equals(action) ? Long.parseLong(result) : input.id("target");
                return "redirect:/books/" + ledger + "/entries/" + entry;
            }
            if ("preview".equals(action) || "distribution".equals(action)) {
                return "redirect:/books/" + ledger + "?tab=settlement&preview=" + result + "#payment-due";
            }
            if ("finalize".equals(action)) {
                return "redirect:/books/" + ledger + "?tab=settlement&preview=" + input.id("target")
                        + "#settlement-detail";
            }
            if ("hide".equals(action) || "close".equals(action)) {
                return "redirect:/?history=true";
            }
            return "redirect:" + back;
        } catch (EntryService.SimilarEntry ex) {
            session.setAttribute("similar", actor + ":" + ledger + ":" + input.token() + ":" + payload);
            flash.addFlashAttribute("similar", ex.matches());
            flash.addFlashAttribute("submission", input.preserved());
            return "redirect:" + back;
        } catch (RuleViolation ex) {
            flash.addFlashAttribute("error", ex.getMessage());
            return "redirect:" + back;
        }
    }

    private String apply(long ledger, long actor, String action, WebInputs input, boolean proceed) {
        return switch (action) {
            case "invite" -> ledgers.invite(ledger, actor, input.optional("username"), input.integer("hours"));
            case "grant" -> done(() -> ledgers.setInvitePermission(ledger, actor, input.id("target"),
                    "true".equals(input.raw("enabled"))));
            case "transfer" -> done(() -> ledgers.transfer(ledger, actor, input.id("target")));
            case "exit" -> done(() -> ledgers.requestExit(ledger, actor));
            case "remove" -> done(() -> ledgers.approveExit(ledger, actor, input.id("target")));
            case "hide", "unhide" -> done(() -> ledgers.hide(ledger, actor, "hide".equals(action)));
            case "close" -> done(() -> ledgers.close(ledger, actor));
            case "submit" -> String.valueOf(entries.submit(ledger, actor, input.draft(), proceed));
            case "edit", "resubmit" -> String.valueOf(entries.revise(ledger, actor, input.id("target"),
                    input.integer("version"), input.draft(), input.raw("reason"), "resubmit".equals(action)));
            case "withdraw" -> String.valueOf(entries.withdraw(ledger, actor, input.id("target"),
                    input.integer("version"), input.raw("reason")));
            case "approve", "reject" -> String.valueOf(entries.review(ledger, actor, input.id("target"),
                    input.integer("version"), "approve".equals(action), input.raw("reason")));
            case "change" -> String.valueOf(changes.submit(ledger, actor, input.id("target"), input.integer("version"),
                    Inputs.choice(ChangeService.Kind.class, input.raw("changeKind")), input.draft(),
                    input.raw("refundAmount"), input.optionalId("receiver"), input.raw("receivedAt"), input.raw("reason")));
            case "change-decision" -> String.valueOf(changes.decide(ledger, actor, input.id("target"),
                    input.raw("decision"), input.raw("reason")));
            case "activity" -> String.valueOf(queries.createActivity(ledger, actor, input.raw("name"),
                    input.day("from"), input.day("to")));
            case "budget" -> String.valueOf(queries.budget(ledger, actor, input.optional("month"),
                    input.optionalId("activityId"), input.raw("amount")));
            case "income" -> String.valueOf(fund.receiveIncome(ledger, actor, input.id("target"), input.raw("reason")));
            case "preview" -> String.valueOf(settlements.create(ledger, actor, input.day("from"), input.day("to")));
            case "distribution" -> distribute(ledger, actor, input.optionalId("target"));
            case "pay" -> String.valueOf(settlements.recordPayment(ledger, actor, input.id("target"),
                    input.raw("amount"), input.raw("reason")));
            case "revise-payment" -> String.valueOf(settlements.revisePayment(ledger, actor, input.id("target"),
                    input.integer("version"), input.raw("amount"), input.raw("reason")));
            case "dispute" -> String.valueOf(settlements.dispute(ledger, actor, input.id("target"),
                    input.integer("version"), input.raw("reason")));
            case "confirm" -> String.valueOf(settlements.confirm(ledger, actor, input.id("target"),
                    input.integer("version")));
            case "finalize" -> String.valueOf(settlements.finalizePreview(ledger, actor, input.id("target")));
            default -> throw new RuleViolation("操作不存在");
        };
    }

    private String distribute(long ledger, long actor, Long target) {
        if (target != null) {
            ledgers.checkExitBeforeDistribution(ledger, actor, target);
        }
        return String.valueOf(settlements.distribute(ledger, actor, target));
    }

    private static String object(long ledger, String action, WebInputs input) {
        String kind = switch (action) {
            case "edit", "resubmit", "withdraw", "approve", "reject", "change", "income" -> "entry";
            case "change-decision" -> "change";
            case "revise-payment", "dispute", "confirm" -> "payment";
            case "pay" -> "obligation";
            case "finalize" -> "preview";
            case "grant", "transfer", "remove", "distribution" -> "user";
            default -> "ledger";
        };
        return kind + ":" + ("ledger".equals(kind) || input.optionalId("target") == null
                ? ledger : input.id("target"));
    }

    private static String done(Runnable operation) {
        operation.run();
        return "已完成";
    }
}
