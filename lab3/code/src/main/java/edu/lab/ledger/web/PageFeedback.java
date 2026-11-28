package edu.lab.ledger.web;

import edu.lab.ledger.entry.Money;
import edu.lab.ledger.shared.DateFormats;
import edu.lab.ledger.shared.RuleViolation;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice
public class PageFeedback {
    @ModelAttribute("view")
    public Format format() {
        return new Format();
    }

    @ExceptionHandler(RuleViolation.class)
    public String denied(RuleViolation exception, Model model) {
        model.addAttribute("error", exception.getMessage());
        return "problem";
    }

    public static class Format {
        private static final Pattern AUDIT_EVENT_TIME = Pattern.compile(
                "(?<=, eventAt=)\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?(?=,)");

        public String token() {
            return UUID.randomUUID().toString();
        }

        public String yuan(Number amount) {
            return amount == null ? "—" : Money.yuan(amount.longValue());
        }

        public String label(String value) {
            return switch (value) {
                case "PENDING" -> "待审核";
                case "APPROVED" -> "已审核";
                case "REJECTED" -> "已驳回";
                case "WITHDRAWN" -> "已撤回";
                case "VOIDED" -> "已作废";
                case "CONFIRMED" -> "已确认";
                case "DISPUTED" -> "有异议";
                case "EXPENSE" -> "成员垫付支出";
                case "PUBLIC_INCOME" -> "公共收入";
                case "FUND_EXPENSE" -> "公共资金支出";
                case "EQUAL" -> "均摊";
                case "SPECIFIED" -> "指定分摊";
                case "NONE" -> "无分摊";
                case "CORRECT" -> "更正";
                case "VOID" -> "作废";
                case "ADJUST" -> "差额调整";
                case "REFUND" -> "消费退款";
                case "REGULAR" -> "账务结算";
                case "DISTRIBUTION" -> "公共结余分配";
                case "OWNER" -> "所有者";
                case "MEMBER" -> "普通成员";
                case "SUCCESS" -> "成功";
                case "REPLAY" -> "复用已保存结果";
                default -> value;
            };
        }

        public String time(Object value) {
            if (value == null) {
                return "—";
            }
            LocalDateTime time = value instanceof Timestamp sqlTime ? sqlTime.toLocalDateTime()
                    : (LocalDateTime) value;
            return DateFormats.TIME.format(time);
        }

        public String date(Object value) {
            if (value == null || (value instanceof String text && text.isBlank())) {
                return "";
            }
            LocalDate date;
            if (value instanceof Date sqlDate) {
                date = sqlDate.toLocalDate();
            } else if (value instanceof String text) {
                date = DateFormats.parseDate(text);
            } else {
                date = (LocalDate) value;
            }
            return DateFormats.DATE.format(date);
        }

        public String month(String value) {
            return DateFormats.MONTH.format(DateFormats.parseMonth(value));
        }

        public String auditDetails(String action, String details) {
            if (!"ENTRY_VERSION".equals(action)) {
                return details;
            }
            return AUDIT_EVENT_TIME.matcher(details).replaceAll(match -> {
                try {
                    return time(DateFormats.parseTime(match.group()));
                } catch (DateTimeException ex) {
                    return match.group();
                }
            });
        }
    }
}
