package edu.lab.ledger.shared;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

public final class DateFormats {
    public static final DateTimeFormatter DATE = formatter("uuuu年M月d日");
    public static final DateTimeFormatter TIME = formatter("uuuu年M月d日 HH:mm:ss");
    public static final DateTimeFormatter MONTH = formatter("uuuu年M月");
    private static final DateTimeFormatter TIME_INPUT = formatter("uuuu年M月d日 HH:mm[:ss]");

    private DateFormats() {
    }

    public static LocalDate parseDate(String raw) {
        String input = raw.strip();
        return LocalDate.parse(input, input.contains("年") ? DATE : DateTimeFormatter.ISO_LOCAL_DATE);
    }

    public static LocalDateTime parseTime(String raw) {
        String input = raw.strip();
        return LocalDateTime.parse(input, input.contains("年") ? TIME_INPUT : DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    public static YearMonth parseMonth(String raw) {
        String input = raw.strip();
        return input.contains("年") ? YearMonth.parse(input, MONTH) : YearMonth.parse(input);
    }

    private static DateTimeFormatter formatter(String pattern) {
        return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    }
}
