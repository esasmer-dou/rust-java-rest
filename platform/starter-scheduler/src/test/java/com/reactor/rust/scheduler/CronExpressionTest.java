package com.reactor.rust.scheduler;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.*;

class CronExpressionTest {

    @Test
    void parses5And6FieldAndMacrosAndTimezone() {
        ZonedDateTime base = ZonedDateTime.of(2026, 12, 28, 8, 15, 30, 0, ZoneId.of("UTC"));
        assertEquals(
                ZonedDateTime.of(2026, 12, 28, 8, 20, 0, 0, ZoneId.of("UTC")),
                CronExpression.parse("*/5 * * * *").nextAfter(base));
        assertEquals(
                ZonedDateTime.of(2026, 12, 28, 8, 15, 45, 0, ZoneId.of("UTC")),
                CronExpression.parse("*/15 * * * * *").nextAfter(base));
        assertEquals(
                ZonedDateTime.of(2026, 12, 29, 0, 0, 0, 0, ZoneId.of("UTC")),
                CronExpression.parse("@daily").nextAfter(base));

        ZonedDateTime trBase = ZonedDateTime.of(2026, 12, 28, 23, 30, 0, 0, ZoneId.of("Europe/Istanbul"));
        assertEquals(
                ZonedDateTime.of(2026, 12, 29, 2, 0, 0, 0, ZoneId.of("Europe/Istanbul")),
                CronExpression.parse("0 2 * * MON-FRI").nextAfter(trBase));
    }

    @Test
    void rejectsMalformedExpressions() {
        assertThrows(IllegalArgumentException.class, () -> CronExpression.parse(""));
        assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("1 2 3"));
        assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("*/0 * * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("99 * * * *"));
    }
}
