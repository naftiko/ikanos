/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The five-field cron of {@code on.schedule}: what it reads, the times it gives, and what a
 * daylight-saving change does to them. Every time is computed from a given instant: no clock.
 */
class CronExpressionTest {

    private static final ZoneId UTC = ZoneOffset.UTC;
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    private static Instant next(String cron, ZoneId zone, String after) {
        return CronExpression.parse(cron).next(Instant.parse(after), zone).orElseThrow();
    }

    private static List<String> following(String cron, ZoneId zone, String after, int count) {
        CronExpression expression = CronExpression.parse(cron);
        List<String> times = new ArrayList<>();
        Instant time = Instant.parse(after);
        for (int i = 0; i < count; i++) {
            time = expression.next(time, zone).orElseThrow();
            times.add(time.toString());
        }
        return times;
    }

    private static void assertRefused(String cron, String part) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> CronExpression.parse(cron), cron);
        assertTrue(refused.getMessage().contains(part), refused.getMessage());
    }

    @Test
    void parseShouldRefuseAnExpressionThatHasNotFiveFields() {
        assertRefused("0 2 * *", "this one has 4");
        assertRefused("0 0 2 * * *", "there is no seconds field");
        assertRefused("@daily", "macros such as @daily are not read");
        assertRefused("  ", "empty");
    }

    @Test
    void parseShouldRefuseAValueOutOfItsFieldsRange() {
        assertRefused("60 * * * *", "(minute) is out of 0-59");
        assertRefused("* 24 * * *", "(hour) is out of 0-23");
        assertRefused("0 0 0 * *", "(day of month) is out of 1-31");
        assertRefused("0 0 * 13 *", "(month) is out of 1-12");
        assertRefused("0 0 * * 8", "(day of week) is out of 0-7");
    }

    @Test
    void parseShouldRefuseTheQuartzExtensions() {
        assertRefused("0 0 ? * *", "is not read");
        assertRefused("0 0 L * *", "is not read");
        assertRefused("0 0 15W * *", "is not read");
        assertRefused("0 0 * * 5#2", "is not read");
    }

    @Test
    void parseShouldRefuseAStepThatFollowsAValueOrIsZero() {
        assertRefused("5/15 * * * *", "follows * or a range");
        assertRefused("*/0 * * * *", "is at least 1");
    }

    @Test
    void parseShouldRefuseARangeThatEndsBeforeItStarts() {
        assertRefused("30-10 * * * *", "ends before it starts");
    }

    @Test
    void parseShouldRefuseADayThatNeverComesInItsMonths() {
        assertRefused("0 0 31 2 *", "never comes");
        assertRefused("0 0 31 4,6,9,11 *", "never comes");
    }

    @Test
    void nextShouldGiveTheNextMinuteThatMatchesAStep() {
        assertEquals(Instant.parse("2026-12-23T10:15:00Z"),
                next("*/15 * * * *", UTC, "2026-12-23T10:07:30Z"));
    }

    @Test
    void nextShouldBeStrictlyAfterATimeThatMatches() {
        assertEquals(Instant.parse("2026-12-23T10:30:00Z"),
                next("*/15 * * * *", UTC, "2026-12-23T10:15:00Z"));
    }

    @Test
    void nextShouldRollOverToTheNextDayMonthAndYear() {
        assertEquals(Instant.parse("2026-12-24T02:00:00Z"),
                next("0 2 * * *", UTC, "2026-12-23T03:00:00Z"));
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                next("0 0 1 * *", UTC, "2026-12-23T03:00:00Z"));
        assertEquals(Instant.parse("2027-06-01T12:00:00Z"),
                next("0 12 1 6 *", UTC, "2026-12-23T03:00:00Z"));
    }

    @Test
    void nextShouldSkipTheMonthsThatLackTheDay() {
        assertEquals(List.of("2027-03-31T00:00:00Z", "2027-05-31T00:00:00Z"),
                following("0 0 31 * *", UTC, "2027-01-31T00:00:00Z", 2));
    }

    @Test
    void nextShouldWaitForALeapYearOn29February() {
        assertEquals(List.of("2028-02-29T00:00:00Z", "2032-02-29T00:00:00Z"),
                following("0 0 29 2 *", UTC, "2027-01-01T00:00:00Z", 2));
    }

    @Test
    void nextShouldReadARangeOfDaysOfWeek() {
        // 25 December 2026 is a Friday
        assertEquals(Instant.parse("2026-12-28T09:00:00Z"),
                next("0 9 * * 1-5", UTC, "2026-12-25T09:00:00Z"));
    }

    @Test
    void nextShouldReadBoth0And7AsSunday() {
        assertEquals(Instant.parse("2026-12-27T00:00:00Z"),
                next("0 0 * * 7", UTC, "2026-12-23T00:00:00Z"));
        assertEquals(Instant.parse("2026-12-27T00:00:00Z"),
                next("0 0 * * 0", UTC, "2026-12-23T00:00:00Z"));
    }

    @Test
    void nextShouldReadTheNamesOfMonthsAndDays() {
        // 1 January 2027 is a Friday
        assertEquals(Instant.parse("2027-01-04T00:00:00Z"),
                next("0 0 * JAN mon", UTC, "2026-12-23T00:00:00Z"));
        assertEquals(Instant.parse("2026-12-25T00:00:00Z"),
                next("0 0 * * FRI-SAT", UTC, "2026-12-23T00:00:00Z"));
    }

    @Test
    void nextShouldMatchEitherDayWhenBothDayFieldsAreRestricted() {
        // Friday 25 December comes before 13 January
        assertEquals(List.of("2026-12-25T00:00:00Z", "2027-01-01T00:00:00Z",
                "2027-01-08T00:00:00Z", "2027-01-13T00:00:00Z"),
                following("0 0 13 * 5", UTC, "2026-12-23T00:00:00Z", 4));
    }

    @Test
    void nextShouldMatchBothDaysWhenOneDayFieldIsAStar() {
        assertEquals(Instant.parse("2027-01-13T00:00:00Z"),
                next("0 0 13 * *", UTC, "2026-12-23T00:00:00Z"));
        // A step over * is still a star: the odd days that are a Friday
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                next("0 0 */2 * 5", UTC, "2026-12-26T00:00:00Z"));
    }

    @Test
    void nextShouldReadAStepOverARangeAndAList() {
        assertEquals(List.of("2026-12-23T08:00:00Z", "2026-12-23T13:00:00Z",
                "2026-12-23T18:00:00Z", "2026-12-24T08:00:00Z"),
                following("0 8-18/5 * * *", UTC, "2026-12-23T00:00:00Z", 4));
        assertEquals(List.of("2026-12-23T00:05:00Z", "2026-12-23T00:35:00Z",
                "2026-12-23T01:05:00Z"),
                following("5,35 * * * *", UTC, "2026-12-23T00:00:00Z", 3));
    }

    @Test
    void nextShouldReadTheCronInItsZone() {
        // 02:00 in Paris is 01:00 UTC in winter and 00:00 UTC in summer
        assertEquals(Instant.parse("2026-12-23T01:00:00Z"),
                next("0 2 * * *", PARIS, "2026-12-23T00:00:00Z"));
        assertEquals(Instant.parse("2027-07-01T00:00:00Z"),
                next("0 2 * * *", PARIS, "2027-06-30T12:00:00Z"));
    }

    @Test
    void nextShouldFireASkippedLocalTimeAtTheFirstValidInstantAfterIt() {
        // Paris skips 02:00 to 03:00 on 28 March 2027: 02:30 does not exist that day
        assertEquals(List.of("2027-03-28T01:00:00Z", "2027-03-29T00:30:00Z"),
                following("30 2 * * *", PARIS, "2027-03-27T12:00:00Z", 2));
    }

    @Test
    void nextShouldFireOnceForSeveralLocalTimesOfTheSkippedHour() {
        assertEquals(List.of("2027-03-28T01:00:00Z", "2027-03-29T00:00:00Z"),
                following("0,30 2 * * *", PARIS, "2027-03-27T12:00:00Z", 2));
    }

    @Test
    void nextShouldNotFireAgainAtTheInstantASkippedTimeFiredAt() {
        // 02:00 fires at 03:00 local, the first valid instant: 03:00 itself adds no firing
        assertEquals(List.of("2027-03-28T01:00:00Z", "2027-03-29T00:00:00Z"),
                following("0 2,3 * * *", PARIS, "2027-03-27T12:00:00Z", 2));
    }

    @Test
    void nextShouldFireARepeatedLocalTimeOnItsFirstOccurrenceOnly() {
        // Paris repeats 02:00 to 03:00 on 31 October 2027: 02:30 comes at 00:30Z and 01:30Z
        assertEquals(List.of("2027-10-31T00:30:00Z", "2027-11-01T01:30:00Z"),
                following("30 2 * * *", PARIS, "2027-10-30T12:00:00Z", 2));
    }

    @Test
    void nextShouldSkipTheRepeatedHourOfATimeEveryQuarterOfAnHour() {
        // After 02:45 CEST, the local times 02:00 to 02:45 come again and do not fire again
        assertEquals(Instant.parse("2027-10-31T02:00:00Z"),
                next("*/15 * * * *", PARIS, "2027-10-31T00:45:00Z"));
    }

    @Test
    void nextShouldNotFireARepeatedTimeAskedDuringItsSecondOccurrence() {
        // 01:10Z is 02:10 CET, the second 02:10 of the day: 02:30 fired at 00:30Z already
        assertEquals(Instant.parse("2027-11-01T01:30:00Z"),
                next("30 2 * * *", PARIS, "2027-10-31T01:10:00Z"));
    }

    @Test
    void nextShouldFollowTheRulesOfAnotherZone() {
        // New York skips 02:00 to 03:00 on 14 March 2027, at 07:00Z
        assertEquals(Instant.parse("2027-03-14T07:00:00Z"),
                next("0 2 * * *", ZoneId.of("America/New_York"), "2027-03-13T12:00:00Z"));
    }

    @Test
    void toStringShouldGiveTheFieldsSeparatedByOneSpace() {
        assertEquals("0 2 * * 1-5", CronExpression.parse("  0  2 * *   1-5 ").toString());
    }
}
