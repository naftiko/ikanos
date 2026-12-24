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
package io.ikanos.engine.events;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;

import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.validation.CronExpression;

/**
 * The times a schedule ({@code on.schedule}) fires at: those of its {@code cron} in its
 * {@code timezone}, or one every {@code everyMs}, from {@code startAt} to {@code endAt}.
 *
 * <p>An {@code everyMs} schedule with a {@code startAt} fires at {@code startAt} and every
 * period after it. Without one, each time is a period after the time before it, the first a
 * period after the schedule was first loaded: the checkpointed cursor is what anchors it.</p>
 */
final class ScheduleTimes {

    /** The scheduled times looked at to find the longest wait between two of a cron. */
    static final int PERIOD_SAMPLE = 100;

    private final ScheduleSpec spec;
    private final CronExpression cron;
    private final ZoneId zone;
    private final Duration every;
    private final Instant startAt;
    private final Instant endAt;
    private final String hash;

    /**
     * @throws IllegalArgumentException when the schedule does not read: neither or both forms, a
     *         cron, a zone or a bound that does not parse
     */
    ScheduleTimes(ScheduleSpec spec) {
        this.spec = spec;
        if ((spec.getCron() == null) == (spec.getEveryMs() == null)) {
            throw new IllegalArgumentException("A schedule declares exactly one of cron and"
                    + " everyMs");
        }
        try {
            this.cron = spec.getCron() == null ? null : CronExpression.parse(spec.getCron());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The cron '" + spec.getCron() + "' is not valid: "
                    + e.getMessage(), e);
        }
        try {
            this.zone = ZoneId.of(spec.zone());
            this.startAt = bound(spec.getStartAt());
            this.endAt = bound(spec.getEndAt());
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("The schedule's timezone, startAt or endAt does"
                    + " not read: " + e.getMessage(), e);
        }
        if (spec.getEveryMs() != null && spec.getEveryMs() < ScheduleSpec.MIN_PERIOD_MS) {
            throw new IllegalArgumentException("The everyMs of a schedule is at least "
                    + ScheduleSpec.MIN_PERIOD_MS);
        }
        this.every = spec.getEveryMs() == null ? null : Duration.ofMillis(spec.getEveryMs());
        // What a change of restarts the schedule from now: the form and the zone it is read in
        this.hash = TriggeredExecutions.digest((cron == null ? "" : cron.toString()) + "\n"
                + (every == null ? "" : every.toMillis()) + "\n" + zone.getId());
    }

    private static Instant bound(String text) {
        return text == null ? null : OffsetDateTime.parse(text.strip()).toInstant();
    }

    ScheduleSpec spec() {
        return spec;
    }

    /** A digest of the cron, the period and the zone: a cursor of another one is not followed. */
    String hash() {
        return hash;
    }

    /** {@code cron} or {@code every}, as operators read the schedule's form. */
    String form() {
        return cron != null ? "cron " + cron + " (" + zone.getId() + ")"
                : "every " + every.toMillis() + " ms";
    }

    /**
     * The first scheduled time after {@code after}; empty past {@code endAt}, or when the cron
     * gives none.
     */
    Optional<Instant> next(Instant after) {
        Instant next;
        if (cron != null) {
            // The time at startAt itself fires: look from just before it
            Instant from = startAt != null && after.isBefore(startAt) ? startAt.minusMillis(1)
                    : after;
            next = cron.next(from, zone).orElse(null);
        } else if (startAt == null) {
            next = after.plus(every);
        } else if (after.isBefore(startAt)) {
            next = startAt;
        } else {
            long periods = Duration.between(startAt, after).toMillis() / every.toMillis() + 1;
            next = startAt.plus(every.multipliedBy(periods));
        }
        return next == null || (endAt != null && next.isAfter(endAt)) ? Optional.empty()
                : Optional.of(next);
    }

    /**
     * The longest wait between two scheduled times: {@code everyMs}, or for a cron the longest
     * among its next {@value #PERIOD_SAMPLE} times after {@code from}.
     */
    Duration longestPeriod(Instant from) {
        if (cron == null) {
            return every;
        }
        Duration longest = Duration.ofMillis(ScheduleSpec.MIN_PERIOD_MS);
        Instant previous = cron.next(from, zone).orElse(null);
        for (int i = 0; previous != null && i < PERIOD_SAMPLE; i++) {
            Instant following = cron.next(previous, zone).orElse(null);
            if (following == null) {
                break;
            }
            Duration wait = Duration.between(previous, following);
            longest = wait.compareTo(longest) > 0 ? wait : longest;
            previous = following;
        }
        return longest;
    }
}
