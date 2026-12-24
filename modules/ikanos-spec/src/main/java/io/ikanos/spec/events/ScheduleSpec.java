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
package io.ikanos.spec.events;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The schedule of a trigger ({@code on.schedule}): the flow starts on a clock, at the times a
 * five-field {@code cron} gives in {@code timezone}, or every {@code everyMs} milliseconds.
 *
 * <ul>
 * <li>{@code startAt} and {@code endAt} bound the times it fires at.</li>
 * <li>{@code overlap} says what a time does while the previous run is going: {@code skip} (the
 * default), {@code queue} (wait for it to end; one waits at most) or {@code allow}.</li>
 * <li>{@code catchUp} says what the times missed while nothing ran the schedule do:
 * {@code none}, {@code one} (the default: the latest fires once) or {@code all} (each fires,
 * the latest {@code maxCatchUp}).</li>
 * <li>{@code jitterMs} delays each firing by up to that long.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ScheduleSpec {

    public static final String OVERLAP_SKIP = "skip";
    public static final String OVERLAP_QUEUE = "queue";
    public static final String OVERLAP_ALLOW = "allow";

    public static final String CATCH_UP_NONE = "none";
    public static final String CATCH_UP_ONE = "one";
    public static final String CATCH_UP_ALL = "all";

    /** The shortest period of a schedule, in milliseconds. */
    public static final long MIN_PERIOD_MS = 60_000;

    /** The most missed times {@code catchUp: all} fires, by default. */
    public static final int DEFAULT_MAX_CATCH_UP = 100;

    /** The zone a cron is read in, by default. */
    public static final String DEFAULT_TIMEZONE = "UTC";

    private volatile String cron;
    private volatile Long everyMs;
    private volatile String timezone;
    private volatile String startAt;
    private volatile String endAt;
    private volatile String overlap;
    private volatile String catchUp;
    private volatile Integer maxCatchUp;
    private volatile Long jitterMs;

    /** @return the five-field cron expression, or {@code null} with {@code everyMs} */
    public String getCron() { return cron; }
    public void setCron(String cron) { this.cron = cron; }

    /** @return the fixed period in milliseconds, or {@code null} with {@code cron} */
    public Long getEveryMs() { return everyMs; }
    public void setEveryMs(Long everyMs) { this.everyMs = everyMs; }

    /** @return the IANA zone the cron is read in, or {@code null} for UTC */
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }

    /** @return the RFC 3339 time before which nothing fires, or {@code null} */
    public String getStartAt() { return startAt; }
    public void setStartAt(String startAt) { this.startAt = startAt; }

    /** @return the RFC 3339 time after which nothing fires, or {@code null} */
    public String getEndAt() { return endAt; }
    public void setEndAt(String endAt) { this.endAt = endAt; }

    public String getOverlap() { return overlap; }
    public void setOverlap(String overlap) { this.overlap = overlap; }

    public String getCatchUp() { return catchUp; }
    public void setCatchUp(String catchUp) { this.catchUp = catchUp; }

    public Integer getMaxCatchUp() { return maxCatchUp; }
    public void setMaxCatchUp(Integer maxCatchUp) { this.maxCatchUp = maxCatchUp; }

    public Long getJitterMs() { return jitterMs; }
    public void setJitterMs(Long jitterMs) { this.jitterMs = jitterMs; }

    /** @return {@code overlap}, {@code skip} when it is not declared */
    @JsonIgnore
    public String overlapPolicy() {
        return overlap == null ? OVERLAP_SKIP : overlap;
    }

    /** @return {@code catchUp}, {@code one} when it is not declared */
    @JsonIgnore
    public String catchUpPolicy() {
        return catchUp == null ? CATCH_UP_ONE : catchUp;
    }

    /** @return {@code maxCatchUp}, {@value #DEFAULT_MAX_CATCH_UP} when it is not declared */
    @JsonIgnore
    public int catchUpLimit() {
        return maxCatchUp == null ? DEFAULT_MAX_CATCH_UP : maxCatchUp;
    }

    /** @return {@code timezone}, UTC when it is not declared */
    @JsonIgnore
    public String zone() {
        return timezone == null ? DEFAULT_TIMEZONE : timezone;
    }
}
