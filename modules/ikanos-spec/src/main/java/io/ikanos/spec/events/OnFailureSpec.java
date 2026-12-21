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

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What happens to an event of a source that cannot be processed ({@code onFailure}): the flows it
 * starts are tried again under a bounded {@code retry} policy, and an event still failing after
 * the last attempt, or whose payload does not fit the source, goes to the {@code deadLetter}
 * target.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OnFailureSpec {

    /** The dead-letter target kept in the durability store (or in memory under {@code none}). */
    public static final String STORE = "store";

    private volatile Retry retry;
    private volatile String deadLetter;

    public Retry getRetry() { return retry; }
    public void setRetry(Retry retry) { this.retry = retry; }

    /** @return where an event that cannot be processed goes: {@value #STORE} */
    public String getDeadLetter() { return deadLetter; }
    public void setDeadLetter(String deadLetter) { this.deadLetter = deadLetter; }

    /**
     * The attempts of a flow an event starts: {@code maxAttempts} in all, the second one after
     * {@code initialDelayMs}, each next one after {@code multiplier} times the delay before it, at
     * most {@code maxDelayMs}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Retry {

        /** The delay before the second attempt when none is declared: one second. */
        public static final long DEFAULT_INITIAL_DELAY_MS = 1_000;

        /** The longest delay between two attempts when none is declared: one minute. */
        public static final long DEFAULT_MAX_DELAY_MS = 60_000;

        /** How the delay grows between attempts when not declared. */
        public static final double DEFAULT_MULTIPLIER = 2.0;

        private volatile Integer maxAttempts;
        private volatile Long initialDelayMs;
        private volatile Long maxDelayMs;
        private volatile Double multiplier;

        public Integer getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(Integer maxAttempts) { this.maxAttempts = maxAttempts; }

        public Long getInitialDelayMs() { return initialDelayMs; }
        public void setInitialDelayMs(Long initialDelayMs) { this.initialDelayMs = initialDelayMs; }

        public Long getMaxDelayMs() { return maxDelayMs; }
        public void setMaxDelayMs(Long maxDelayMs) { this.maxDelayMs = maxDelayMs; }

        public Double getMultiplier() { return multiplier; }
        public void setMultiplier(Double multiplier) { this.multiplier = multiplier; }
    }
}
