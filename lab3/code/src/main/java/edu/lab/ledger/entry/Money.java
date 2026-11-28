package edu.lab.ledger.entry;

import edu.lab.ledger.shared.RuleViolation;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Money {
    private Money() {
    }

    public static long cents(String input) {
        RuleViolation.require(input != null && input.strip().matches("[0-9]{1,6}(\\.[0-9]{1,2})?"),
                "金额须为 0.01～999999.99 元，且最多保留两位小数");
        long amount = new BigDecimal(input.strip()).movePointRight(2).longValueExact();
        RuleViolation.require(amount > 0, "金额须大于 0");
        return amount;
    }

    public static String yuan(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    public static Map<Long, Long> equal(long amount, List<Long> members) {
        RuleViolation.require(!members.isEmpty() && members.stream().distinct().count() == members.size(),
                "请至少选择一名成员，且成员不能重复");
        long perPerson = (amount + members.size() - 1) / members.size();
        var shares = new LinkedHashMap<Long, Long>();
        members.stream().sorted().forEach(id -> shares.put(id, perPerson));
        return shares;
    }

    private record Remainder(long member, long fraction) {
    }

    public static Map<Long, Long> proportionalRefund(long amount, Map<Long, Long> remaining) {
        long total = sum(remaining);
        RuleViolation.require(amount > 0 && amount <= total, "退款超过剩余可退金额");
        Map<Long, Long> refund = new LinkedHashMap<>();
        List<Remainder> fractions = new ArrayList<>();
        remaining.forEach((member, share) -> {
            long product = amount * share;
            refund.put(member, product / total);
            if (product % total > 0) {
                fractions.add(new Remainder(member, product % total));
            }
        });
        fractions.sort(Comparator.comparingLong(Remainder::fraction).reversed().thenComparingLong(Remainder::member));
        long leftover = amount - sum(refund);
        for (int index = 0; index < leftover; index++) {
            refund.merge(fractions.get(index).member(), 1L, Long::sum);
        }
        return refund;
    }

    public static Map<Long, Long> distributeFund(long cash, List<Long> members) {
        RuleViolation.require(cash >= 0 && !members.isEmpty(), "公共结余或成员范围无效");
        List<Long> ordered = members.stream().sorted().toList();
        Map<Long, Long> shares = new LinkedHashMap<>();
        for (int index = 0; index < ordered.size(); index++) {
            long remainder = index < cash % ordered.size() ? 1 : 0;
            shares.put(ordered.get(index), cash / ordered.size() + remainder);
        }
        return shares;
    }

    public static long sum(Map<Long, Long> amounts) {
        return amounts.values().stream().mapToLong(Long::longValue).sum();
    }
}
