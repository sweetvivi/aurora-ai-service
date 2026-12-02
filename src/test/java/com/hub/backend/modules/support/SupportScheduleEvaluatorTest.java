package com.hub.backend.modules.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupportScheduleEvaluatorTest {

    private static final String TZ = "Asia/Shanghai";
    private static final String WEEKS = """
            {
              "weeks": {
                "mon": [["09:00", "12:00"], ["13:30", "18:00"]],
                "tue": [["09:00", "12:00"], ["13:30", "18:00"]],
                "wed": [["09:00", "12:00"], ["13:30", "18:00"]],
                "thu": [["09:00", "12:00"], ["13:30", "18:00"]],
                "fri": [["09:00", "12:00"], ["13:30", "18:00"]],
                "sat": [],
                "sun": []
              },
              "holidays": ["2026-01-01"],
              "holiday_overrides": {
                "2026-10-01": [["10:00", "14:00"]]
              }
            }
            """;

    private SupportScheduleEvaluator evaluator;

    @BeforeEach
    void setUp() {
        evaluator = new SupportScheduleEvaluator(new ObjectMapper());
    }

    @Test
    void withinBusinessHours_weekdayMorning() {
        ZonedDateTime mondayTen = ZonedDateTime.of(2026, 3, 9, 10, 0, 0, 0, ZoneId.of(TZ));
        assertTrue(evaluator.withinBusinessHours(WEEKS, TZ, mondayTen));
    }

    @Test
    void withinBusinessHours_lunchBreakIsClosed() {
        ZonedDateTime mondayNoon = ZonedDateTime.of(2026, 3, 9, 12, 30, 0, 0, ZoneId.of(TZ));
        assertFalse(evaluator.withinBusinessHours(WEEKS, TZ, mondayNoon));
    }

    @Test
    void withinBusinessHours_weekendClosed() {
        ZonedDateTime saturday = ZonedDateTime.of(2026, 3, 14, 10, 0, 0, 0, ZoneId.of(TZ));
        assertFalse(evaluator.withinBusinessHours(WEEKS, TZ, saturday));
    }

    @Test
    void withinBusinessHours_holidayClosed() {
        ZonedDateTime newYear = ZonedDateTime.of(2026, 1, 1, 10, 0, 0, 0, ZoneId.of(TZ));
        assertFalse(evaluator.withinBusinessHours(WEEKS, TZ, newYear));
    }

    @Test
    void withinBusinessHours_holidayOverride() {
        ZonedDateTime nationalDay = ZonedDateTime.of(2026, 10, 1, 11, 0, 0, 0, ZoneId.of(TZ));
        assertTrue(evaluator.withinBusinessHours(WEEKS, TZ, nationalDay));
        ZonedDateTime tooLate = ZonedDateTime.of(2026, 10, 1, 15, 0, 0, 0, ZoneId.of(TZ));
        assertFalse(evaluator.withinBusinessHours(WEEKS, TZ, tooLate));
    }

    @Test
    void withinBusinessHours_legacyDaysFormat() {
        String legacy = """
                {"days":["MON","TUE","WED","THU","FRI"],"start":"09:00","end":"18:00"}
                """;
        ZonedDateTime monday = ZonedDateTime.of(2026, 3, 9, 10, 0, 0, 0, ZoneId.of(TZ));
        ZonedDateTime sunday = ZonedDateTime.of(2026, 3, 8, 10, 0, 0, 0, ZoneId.of(TZ));
        assertTrue(evaluator.withinBusinessHours(legacy, TZ, monday));
        assertFalse(evaluator.withinBusinessHours(legacy, TZ, sunday));
    }

    @Test
    void withinBusinessHours_blankScheduleAlwaysOpen() {
        ZonedDateTime anytime = ZonedDateTime.of(2026, 3, 14, 3, 0, 0, 0, ZoneId.of(TZ));
        assertTrue(evaluator.withinBusinessHours(null, TZ, anytime));
        assertTrue(evaluator.withinBusinessHours("  ", TZ, anytime));
    }

    @Test
    void nextOpenAt_afterFridayClosePointsToMonday() {
        ZonedDateTime fridayEvening = ZonedDateTime.of(2026, 3, 13, 19, 0, 0, 0, ZoneId.of(TZ));
        Optional<ZonedDateTime> next = evaluator.nextOpenAt(WEEKS, TZ, fridayEvening);
        assertTrue(next.isPresent());
        assertEquals(ZonedDateTime.of(2026, 3, 16, 9, 0, 0, 0, ZoneId.of(TZ)), next.get());
    }

    @Test
    void nextOpenAt_duringOpenReturnsEmpty() {
        ZonedDateTime mondayTen = ZonedDateTime.of(2026, 3, 9, 10, 0, 0, 0, ZoneId.of(TZ));
        assertTrue(evaluator.nextOpenAt(WEEKS, TZ, mondayTen).isEmpty());
    }
}
