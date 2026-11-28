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

        public String initial(String name) {
            String visibleName = name.startsWith("演示·") ? name.substring(3) : name;
            return visibleName.isBlank() ? "账" : visibleName.substring(0, visibleName.offsetByCodePoints(0, 1));
        }

        public String action(String value) {
            return switch (value) {
                case "LEDGER_CREATED", "CREATE_LEDGER" -> "创建账本";
                case "submit" -> "提交收支";
                case "edit", "ENTRY_VERSION" -> "修改收支";
                case "resubmit" -> "重新提交";
                case "withdraw", "ENTRY_TRANSITION", "CHANGE_WITHDRAWN" -> "撤回";
                case "approve" -> "通过审核";
                case "reject" -> "驳回审核";
                case "change" -> "提交变更申请";
                case "change-decision" -> "处理变更申请";
                case "invite" -> "邀请成员";
                case "ACCEPT_INVITE" -> "接受邀请";
                case "grant", "INVITE_PERMISSION" -> "修改邀请权限";
                case "transfer" -> "移交所有权";
                case "exit" -> "申请退出";
                case "remove" -> "移出成员";
                case "activity" -> "创建活动";
                case "budget" -> "设置预算";
                case "preview" -> "生成结算预览";
                case "pay" -> "登记付款";
                case "confirm" -> "确认到账";
                case "dispute", "PAYMENT_DISPUTED" -> "提出付款异议";
                case "revise-payment", "PAYMENT_VERSION" -> "更正付款登记";
                case "finalize" -> "生成正式结算单";
                case "distribution" -> "生成结余分配";
                case "income" -> "公共收入到账";
                case "hide", "unhide" -> "调整账本列表位置";
                case "close" -> "结束账本";
                default -> value;
            };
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
            if (value instanceof Timestamp sqlTime) {
                date = sqlTime.toLocalDateTime().toLocalDate();
            } else if (value instanceof LocalDateTime localTime) {
                date = localTime.toLocalDate();
            } else if (value instanceof Date sqlDate) {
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
