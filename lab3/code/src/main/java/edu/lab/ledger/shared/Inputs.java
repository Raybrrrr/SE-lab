package edu.lab.ledger.shared;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;

public final class Inputs {
    private Inputs() {
    }

    public static String required(String raw, int max, String label) {
        String value = optional(raw, max, label);
        RuleViolation.require(!value.isEmpty(), "请填写" + label);
        return value;
    }

    public static String optional(String raw, int max, String label) {
        String value = raw == null ? "" : raw.strip();
        RuleViolation.require(value.length() <= max, label + "过长");
        return value;
    }

    public static LocalDate day(String raw) {
        try {
            LocalDate value = DateFormats.parseDate(raw);
            RuleViolation.require(value.getYear() >= 1900 && value.getYear() <= 9999, "日期超出范围");
            return value;
        } catch (DateTimeException | NullPointerException ex) {
            throw new RuleViolation("请填写有效日期");
        }
    }

    public static LocalDateTime time(String raw, LocalDateTime now) {
        try {
            LocalDateTime value = DateFormats.parseTime(raw).withNano(0);
            RuleViolation.require(value.getYear() >= 1900 && !value.isAfter(now), "发生时间无效或晚于当前时间");
            return value;
        } catch (DateTimeException | NullPointerException ex) {
            throw new RuleViolation("请填写有效的发生时间");
        }
    }

    public static YearMonth month(String raw) {
        try {
            YearMonth value = DateFormats.parseMonth(raw);
            RuleViolation.require(value.getYear() >= 0 && value.getYear() <= 9999, "月份超出范围");
            return value;
        } catch (DateTimeException | NullPointerException ex) {
            throw new RuleViolation("请填写有效月份");
        }
    }

    public static <E extends Enum<E>> E choice(Class<E> type, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new RuleViolation("选项无效，请刷新后重试");
        }
    }

    public static void checkRange(Comparable<?> lower, Comparable<?> upper, boolean valid) {
        RuleViolation.require(lower == null || upper == null || valid, "范围起点不能大于终点");
    }
}
