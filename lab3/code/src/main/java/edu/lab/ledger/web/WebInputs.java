package edu.lab.ledger.web;

import edu.lab.ledger.entry.EntryData.Draft;
import edu.lab.ledger.entry.Money;
import edu.lab.ledger.query.QueryService.Filters;
import edu.lab.ledger.shared.Inputs;
import edu.lab.ledger.shared.RuleViolation;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.util.MultiValueMap;

record WebInputs(MultiValueMap<String, String> fields) {
    String raw(String key) {
        return fields.getFirst(key);
    }

    String optional(String key) {
        String value = raw(key);
        return value == null || value.isBlank() ? null : value.strip();
    }

    long id(String key) {
        Long value = optionalId(key);
        RuleViolation.require(value != null && value > 0, "请选择有效的编号");
        return value;
    }

    Long optionalId(String key) {
        String value = optional(key);
        return value == null ? null : number(value);
    }

    int integer(String key) {
        long value = id(key);
        RuleViolation.require(value <= Integer.MAX_VALUE, "输入数字过大");
        return (int) value;
    }

    int page() {
        Long value = optionalId("page");
        RuleViolation.require(value == null || value >= 0 && value <= 10000, "页码无效");
        return value == null ? 0 : value.intValue();
    }

    UUID token() {
        try {
            return UUID.fromString(raw("requestId"));
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new RuleViolation("请求编号无效，请刷新页面");
        }
    }

    LocalDate day(String key) {
        return optional(key) == null ? null : Inputs.day(raw(key));
    }

    Filters filters() {
        return new Filters(optional("category"), day("from"), day("to"), optionalId("submitter"),
                optionalId("party"), optionalId("splitter"), cents("min"), cents("max"), page());
    }

    private Long cents(String key) {
        return optional(key) == null ? null : Money.cents(raw(key));
    }

    Draft draft() {
        List<Long> members = fields.getOrDefault("members", List.of()).stream().map(WebInputs::number).toList();
        Map<Long, String> specified = new LinkedHashMap<>();
        members.forEach(member -> specified.put(member, raw("split_" + member)));
        return new Draft(raw("kind"), raw("splitMode"), raw("category"), raw("amount"), optionalId("partyId"),
                raw("eventAt"), raw("place"), optionalId("activityId"), members, specified);
    }

    String canonical() {
        var ordered = new TreeMap<>(fields);
        List.of("_csrf", "requestId", "continueSimilar").forEach(ordered::remove);
        var output = new StringBuilder();
        ordered.forEach((key, values) -> {
            output.append(key.length()).append(':').append(key).append('=');
            for (String value : values) {
                output.append(value.length()).append(':').append(value);
            }
            output.append(';');
        });
        return output.toString();
    }

    Map<String, List<String>> preserved() {
        var result = new LinkedHashMap<>(fields);
        List.of("_csrf", "continueSimilar").forEach(result::remove);
        return result;
    }

    private static long number(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new RuleViolation("请填写有效数字");
        }
    }
}
