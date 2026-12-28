package com.reactor.rust.scheduler;

import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.Objects;

/** Zero-dependency 5-field and 6-field Cron expression parser with ZoneId/DST support. */
public final class CronExpression {
    private final long seconds;
    private final long minutes;
    private final int hours;
    private final int dom;
    private final int months;
    private final int dow;
    private final boolean domStar;
    private final boolean dowStar;

    private CronExpression(long seconds, long minutes, int hours, int dom, int months, int dow,
                           boolean domStar, boolean dowStar) {
        this.seconds = seconds;
        this.minutes = minutes;
        this.hours = hours;
        this.dom = dom;
        this.months = months;
        this.dow = dow;
        this.domStar = domStar;
        this.dowStar = dowStar;
    }

    public static CronExpression parse(String expression) {
        Objects.requireNonNull(expression, "expression");
        String trimmed = expression.trim();
        String expanded = switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "@yearly", "@annually" -> "0 0 0 1 1 *";
            case "@monthly" -> "0 0 0 1 * *";
            case "@weekly" -> "0 0 0 * * 0";
            case "@daily", "@midnight" -> "0 0 0 * * *";
            case "@hourly" -> "0 0 * * * *";
            case "@every_minute" -> "0 * * * * *";
            default -> trimmed;
        };
        String[] parts = splitWhitespace(expanded);
        String secF, minF, hrF, domF, monF, dowF;
        if (parts.length == 5) {
            secF = "0"; minF = parts[0]; hrF = parts[1]; domF = parts[2]; monF = parts[3]; dowF = parts[4];
        } else if (parts.length == 6) {
            secF = parts[0]; minF = parts[1]; hrF = parts[2]; domF = parts[3]; monF = parts[4]; dowF = parts[5];
        } else {
            throw new IllegalArgumentException("Cron expression must have 5 or 6 fields: " + expression);
        }

        long secs = parseField(secF, 0, 59, false, false);
        long mins = parseField(minF, 0, 59, false, false);
        int hrs = (int) parseField(hrF, 0, 23, false, false);
        int doms = (int) parseField(domF, 1, 31, false, false);
        int mons = (int) parseField(monF, 1, 12, true, false);
        int dows = (int) parseField(dowF, 0, 7, false, true);
        if ((dows & (1 << 7)) != 0) {
            dows = (dows | 1) & ~(1 << 7);
        }
        return new CronExpression(
                secs, mins, hrs, doms, mons, dows,
                domF.equals("*") || domF.equals("?"),
                dowF.equals("*") || dowF.equals("?"));
    }

    /** Returns the next ZonedDateTime strictly after {@code after} respecting DST transitions. */
    public ZonedDateTime nextAfter(ZonedDateTime after) {
        ZonedDateTime cursor = after.withNano(0).plusSeconds(1);
        ZonedDateTime limit = cursor.plusYears(4);
        while (!cursor.isAfter(limit)) {
            if ((months & (1 << cursor.getMonthValue())) == 0) {
                cursor = cursor.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);
                continue;
            }
            int dowVal = cursor.getDayOfWeek().getValue() % 7; // Sunday = 0
            boolean domOk = (dom & (1 << cursor.getDayOfMonth())) != 0;
            boolean dowOk = (dow & (1 << dowVal)) != 0;
            boolean dayMatch = (domStar && dowStar) || (!domStar && dowStar && domOk)
                    || (domStar && !dowStar && dowOk) || (!domStar && !dowStar && (domOk || dowOk));
            if (!dayMatch) {
                cursor = cursor.plusDays(1).withHour(0).withMinute(0).withSecond(0);
                continue;
            }
            if ((hours & (1 << cursor.getHour())) == 0) {
                cursor = cursor.plusHours(1).withMinute(0).withSecond(0);
                continue;
            }
            if ((minutes & (1L << cursor.getMinute())) == 0) {
                cursor = cursor.plusMinutes(1).withSecond(0);
                continue;
            }
            if ((seconds & (1L << cursor.getSecond())) == 0) {
                cursor = cursor.plusSeconds(1);
                continue;
            }
            return cursor;
        }
        throw new IllegalStateException("Cron expression did not match within 4 years");
    }

    private static long parseField(String field, int min, int max, boolean monthNames, boolean dowNames) {
        if (field.isEmpty()) throw new IllegalArgumentException("Empty cron field");
        long mask = 0L;
        int fieldLen = field.length();
        int partStart = 0;
        while (partStart <= fieldLen) {
            int comma = field.indexOf(',', partStart);
            String part = comma < 0 ? field.substring(partStart) : field.substring(partStart, comma);
            partStart = comma < 0 ? fieldLen + 1 : comma + 1;
            String rangePart = part;
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                rangePart = part.substring(0, slash);
                step = Integer.parseInt(part.substring(slash + 1));
                if (step <= 0) throw new IllegalArgumentException("Cron step must be > 0");
            }
            int start, end;
            if (rangePart.equals("*") || rangePart.equals("?")) {
                start = min; end = max;
            } else if (rangePart.indexOf('-') >= 0) {
                int dash = rangePart.indexOf('-');
                start = parseAtom(rangePart.substring(0, dash), min, max, monthNames, dowNames);
                end = parseAtom(rangePart.substring(dash + 1), min, max, monthNames, dowNames);
                if (start > end) throw new IllegalArgumentException("Invalid cron range: " + rangePart);
            } else {
                start = parseAtom(rangePart, min, max, monthNames, dowNames);
                end = slash >= 0 ? max : start;
            }
            for (int v = start; v <= end; v += step) {
                mask |= (1L << v);
            }
        }
        if (mask == 0L) throw new IllegalArgumentException("Cron field matched nothing: " + field);
        return mask;
    }

    private static int parseAtom(String token, int min, int max, boolean monthNames, boolean dowNames) {
        String up = token.trim().toUpperCase(Locale.ROOT);
        int val;
        if (monthNames) {
            val = switch (up) {
                case "JAN" -> 1; case "FEB" -> 2; case "MAR" -> 3; case "APR" -> 4;
                case "MAY" -> 5; case "JUN" -> 6; case "JUL" -> 7; case "AUG" -> 8;
                case "SEP" -> 9; case "OCT" -> 10; case "NOV" -> 11; case "DEC" -> 12;
                default -> Integer.parseInt(up);
            };
        } else if (dowNames) {
            val = switch (up) {
                case "SUN" -> 0; case "MON" -> 1; case "TUE" -> 2; case "WED" -> 3;
                case "THU" -> 4; case "FRI" -> 5; case "SAT" -> 6;
                default -> Integer.parseInt(up);
            };
        } else {
            val = Integer.parseInt(up);
        }
        if (val < min || val > max) {
            throw new IllegalArgumentException("Cron value " + val + " out of range " + min + ".." + max);
        }
        return val;
    }

    private static String[] splitWhitespace(String text) {
        int len = text.length();
        String[] result = new String[6];
        int count = 0;
        int index = 0;
        while (index < len) {
            while (index < len && Character.isWhitespace(text.charAt(index))) index++;
            if (index >= len) break;
            int start = index;
            while (index < len && !Character.isWhitespace(text.charAt(index))) index++;
            if (count == result.length) {
                result = java.util.Arrays.copyOf(result, count * 2);
            }
            result[count++] = text.substring(start, index);
        }
        return java.util.Arrays.copyOf(result, count);
    }
}
