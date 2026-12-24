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

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A cron expression of five fields, as {@code on.schedule.cron} declares it: minute (0-59), hour
 * (0-23), day of month (1-31), month (1-12 or {@code JAN}-{@code DEC}) and day of week (0-7 or
 * {@code SUN}-{@code SAT}, 0 and 7 both Sunday). A field is {@code *}, a value, a range
 * ({@code 1-5}), a list ({@code 1,15}) or a step over {@code *} or a range ({@code *}{@code /15},
 * {@code 8-18/2}). There is no seconds field, no macro ({@code @daily}) and none of the Quartz
 * extensions ({@code ?}, {@code L}, {@code W}, {@code #}).
 *
 * <p>When both the day of month and the day of week are restricted (neither is {@code *}), a day
 * that matches either fires, as in Vixie cron; otherwise a day must match both.</p>
 *
 * <p>The times are local times of a zone. A local time that a daylight-saving change skips fires
 * at the first valid instant after it, the instant of the change; a local time that it repeats
 * fires once, on its first occurrence.</p>
 */
public final class CronExpression {

    /** How far ahead a next time is looked for: past the longest wait between two 29 Februaries. */
    static final int SEARCH_YEARS = 9;

    private static final List<String> MONTHS = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN",
            "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> DAYS = List.of("SUN", "MON", "TUE", "WED", "THU", "FRI",
            "SAT");

    private final String text;
    /** Bit {@code n} set: the value {@code n} matches. */
    private final long minutes;
    private final long hours;
    private final long daysOfMonth;
    private final long months;
    /** Bits 0 (Sunday) to 6 (Saturday). */
    private final long daysOfWeek;
    private final boolean anyDayOfMonth;
    private final boolean anyDayOfWeek;

    private CronExpression(String text, long minutes, long hours, long daysOfMonth, long months,
            long daysOfWeek, boolean anyDayOfMonth, boolean anyDayOfWeek) {
        this.text = text;
        this.minutes = minutes;
        this.hours = hours;
        this.daysOfMonth = daysOfMonth;
        this.months = months;
        this.daysOfWeek = daysOfWeek;
        this.anyDayOfMonth = anyDayOfMonth;
        this.anyDayOfWeek = anyDayOfWeek;
    }

    /**
     * Reads a five-field cron expression.
     *
     * @throws IllegalArgumentException saying what is wrong with it: its number of fields, a
     *         value out of range, or a date that never comes, such as 31 February
     */
    public static CronExpression parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("a cron expression has five fields, this one is"
                    + " empty");
        }
        String[] fields = expression.strip().split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException("a cron expression has five fields (minute, hour,"
                    + " day of month, month, day of week), this one has " + fields.length
                    + (fields[0].startsWith("@") ? ": macros such as @daily are not read"
                            : fields.length == 6 ? ": there is no seconds field" : ""));
        }
        long minutes = field(fields[0], "minute", 0, 59, null);
        long hours = field(fields[1], "hour", 0, 23, null);
        long daysOfMonth = field(fields[2], "day of month", 1, 31, null);
        long months = field(fields[3], "month", 1, 12, MONTHS);
        long daysOfWeek = field(fields[4], "day of week", 0, 7, DAYS);
        if ((daysOfWeek & (1L << 7)) != 0) {
            // 7 is Sunday, as 0
            daysOfWeek = (daysOfWeek & ~(1L << 7)) | 1L;
        }
        CronExpression cron = new CronExpression(String.join(" ", fields), minutes, hours,
                daysOfMonth, months, daysOfWeek, fields[2].startsWith("*"),
                fields[4].startsWith("*"));
        if (cron.nextLocal(LocalDateTime.of(2000, 1, 1, 0, 0)).isEmpty()) {
            throw new IllegalArgumentException("its day of month never comes in its months");
        }
        return cron;
    }

    private static long field(String field, String what, int min, int max, List<String> names) {
        long bits = 0;
        for (String part : field.split(",", -1)) {
            String range = part;
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                range = part.substring(0, slash);
                step = number(part.substring(slash + 1), what, part, null, 0);
                if (step < 1) {
                    throw new IllegalArgumentException("the step of '" + part + "' (" + what
                            + ") is at least 1");
                }
            }
            int from;
            int to;
            if (range.equals("*")) {
                from = min;
                to = names == DAYS ? 6 : max;
            } else {
                int dash = range.indexOf('-');
                if (dash > 0) {
                    from = number(range.substring(0, dash), what, part, names, min);
                    to = number(range.substring(dash + 1), what, part, names, min);
                } else if (slash >= 0) {
                    throw new IllegalArgumentException("the step of '" + part + "' (" + what
                            + ") follows * or a range, such as */" + step + " or " + min + "-"
                            + max + "/" + step);
                } else {
                    from = number(range, what, part, names, min);
                    to = from;
                }
            }
            if (from < min || to > max) {
                throw new IllegalArgumentException("'" + part + "' (" + what + ") is out of "
                        + min + "-" + max);
            }
            if (from > to) {
                throw new IllegalArgumentException("the range '" + part + "' (" + what
                        + ") ends before it starts");
            }
            for (int value = from; value <= to; value += step) {
                bits |= 1L << value;
            }
        }
        return bits;
    }

    private static int number(String text, String what, String part, List<String> names,
            int first) {
        if (names != null) {
            int index = names.indexOf(text.toUpperCase(Locale.ROOT));
            if (index >= 0) {
                return index + first;
            }
        }
        if (text.isEmpty() || text.length() > 4
                || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("'" + part + "' (" + what + ") is not read: a"
                    + " field is *, a value, a range (1-5), a list (1,15) or a step (*/15)");
        }
        return Integer.parseInt(text);
    }

    /**
     * The first scheduled instant after {@code after}, in {@code zone}, or empty when none comes
     * within {@value #SEARCH_YEARS} years.
     */
    public Optional<Instant> next(Instant after, ZoneId zone) {
        ZoneRules rules = zone.getRules();
        LocalDateTime local = LocalDateTime.ofInstant(after, zone).truncatedTo(ChronoUnit.MINUTES);
        LocalDateTime limit = local.plusYears(SEARCH_YEARS);
        while (true) {
            Optional<LocalDateTime> candidate = nextLocal(local);
            if (candidate.isEmpty() || candidate.get().isAfter(limit)) {
                return Optional.empty();
            }
            local = candidate.get();
            Instant instant = instant(local, rules);
            // Not after it: the second occurrence of a repeated local time, or a second local
            // time of a skipped hour, which fired at the instant of the change already
            if (instant.isAfter(after)) {
                return Optional.of(instant);
            }
        }
    }

    /**
     * The instant a local time fires at: the instant of the change for one that a daylight-saving
     * change skips, the first occurrence of one that it repeats.
     */
    static Instant instant(LocalDateTime local, ZoneRules rules) {
        List<ZoneOffset> offsets = rules.getValidOffsets(local);
        if (offsets.isEmpty()) {
            ZoneOffsetTransition gap = rules.getTransition(local);
            return gap.getInstant();
        }
        // The first of two is the offset before the change: the earlier instant
        return local.toInstant(offsets.get(0));
    }

    /**
     * The first matching local time after {@code after}, whatever the zone, or empty when none
     * comes within {@value #SEARCH_YEARS} years.
     */
    Optional<LocalDateTime> nextLocal(LocalDateTime after) {
        LocalDate day = after.toLocalDate();
        LocalDate last = day.plusYears(SEARCH_YEARS);
        // On the first day, only the times after it
        int minuteOfDay = after.getHour() * 60 + after.getMinute() + 1;
        while (!day.isAfter(last)) {
            if ((months & (1L << day.getMonthValue())) == 0) {
                day = day.withDayOfMonth(1).plusMonths(1);
                minuteOfDay = 0;
                continue;
            }
            if (matchesDay(day)) {
                for (int hour = minuteOfDay / 60; hour < 24; hour++) {
                    if ((hours & (1L << hour)) == 0) {
                        continue;
                    }
                    int from = hour == minuteOfDay / 60 ? minuteOfDay % 60 : 0;
                    long later = minutes >>> from;
                    if (later != 0) {
                        return Optional.of(LocalDateTime.of(day, LocalTime.of(hour,
                                from + Long.numberOfTrailingZeros(later))));
                    }
                }
            }
            day = day.plusDays(1);
            minuteOfDay = 0;
        }
        return Optional.empty();
    }

    private boolean matchesDay(LocalDate day) {
        boolean ofMonth = (daysOfMonth & (1L << day.getDayOfMonth())) != 0;
        // DayOfWeek counts Monday 1 to Sunday 7; cron counts Sunday 0 to Saturday 6
        boolean ofWeek = (daysOfWeek & (1L << (day.getDayOfWeek().getValue() % 7))) != 0;
        if (anyDayOfMonth || anyDayOfWeek) {
            return ofMonth && ofWeek;
        }
        return ofMonth || ofWeek;
    }

    /** The expression, its fields separated by one space. */
    @Override
    public String toString() {
        return text;
    }
}
