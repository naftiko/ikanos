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

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What lets agents create schedules on a flow at run time ({@code schedulable}): the forms a
 * schedule may take, and the bounds no schedule goes past.
 *
 * <ul>
 * <li>{@code forms}: {@code at} (once), {@code cron} and {@code everyMs}.</li>
 * <li>{@code minIntervalMs}: the shortest time between two runs of one schedule.</li>
 * <li>{@code maxPerPrincipal}: the most schedules of the flow one caller holds at a time.</li>
 * <li>{@code maxLifetimeMs}: how long a schedule lives at most.</li>
 * <li>{@code with}: inputs of the flow read from the envelope of a firing rather than given by
 * the caller, such as the schedule's identifier or the subject of who created it.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SchedulableSpec {

    public static final String FORM_AT = "at";
    public static final String FORM_CRON = "cron";
    public static final String FORM_EVERY_MS = "everyMs";

    /** The forms a schedule may take, as the schema lists them. */
    public static final List<String> FORMS = List.of(FORM_AT, FORM_CRON, FORM_EVERY_MS);

    /** The longest a schedule may be allowed to live, and its runs to be apart: ten years. */
    public static final long MAX_LIFETIME_MS = 315_360_000_000L;

    /** The most schedules one caller may be allowed, whatever {@code maxPerPrincipal} says. */
    public static final int MAX_PER_PRINCIPAL = 10_000;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final List<String> forms = new CopyOnWriteArrayList<>();
    private volatile Long minIntervalMs;
    private volatile Integer maxPerPrincipal;
    private volatile Long maxLifetimeMs;
    private volatile Map<String, String> with;

    /** @return the forms a schedule may take */
    public List<String> getForms() { return forms; }

    public void setForms(List<String> forms) {
        this.forms.clear();
        if (forms != null) {
            this.forms.addAll(forms);
        }
    }

    /** @return the shortest time between two runs of one schedule, in milliseconds */
    public Long getMinIntervalMs() { return minIntervalMs; }
    public void setMinIntervalMs(Long minIntervalMs) { this.minIntervalMs = minIntervalMs; }

    /** @return the most schedules of the flow one caller holds at a time */
    public Integer getMaxPerPrincipal() { return maxPerPrincipal; }
    public void setMaxPerPrincipal(Integer maxPerPrincipal) {
        this.maxPerPrincipal = maxPerPrincipal;
    }

    /** @return how long a schedule lives at most, in milliseconds */
    public Long getMaxLifetimeMs() { return maxLifetimeMs; }
    public void setMaxLifetimeMs(Long maxLifetimeMs) { this.maxLifetimeMs = maxLifetimeMs; }

    /** @return the flow's inputs bound to JSONPaths over a firing's envelope, or {@code null} */
    public Map<String, String> getWith() { return with; }

    public void setWith(Map<String, String> with) {
        this.with = with == null ? null : java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(with));
    }
}
