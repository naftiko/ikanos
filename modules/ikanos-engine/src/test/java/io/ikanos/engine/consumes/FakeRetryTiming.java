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
package io.ikanos.engine.consumes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A clock that only moves when a retry waits, for tests that must not wait. It records each wait
 * and draws the longest jitter unless told otherwise.
 */
public final class FakeRetryTiming {

    /** What the wall clock reads at the start. */
    public static final Instant START = Instant.parse("2026-12-30T10:00:00Z");

    private long millis;
    private double random = 1;
    private Runnable onSleep = () -> { };

    /** The slices slept, in milliseconds. */
    public final List<Long> sleeps = new ArrayList<>();

    /** Lets time pass, as a slow upstream does. */
    public void advance(long by) {
        millis += by;
    }

    public void random(double value) {
        random = value;
    }

    /** Runs at each wait, before time passes. */
    public void onSleep(Runnable action) {
        onSleep = action;
    }

    public long slept() {
        return sleeps.stream().mapToLong(Long::longValue).sum();
    }

    public RetryPolicy policy(int maxAttempts) {
        return new RetryPolicy(maxAttempts, new RetryPolicy.Timing(() -> millis * 1_000_000,
                () -> START.toEpochMilli() + millis, wait -> {
                    onSleep.run();
                    if (Thread.interrupted()) {
                        throw new InterruptedException();
                    }
                    sleeps.add(wait);
                    millis += wait;
                }, () -> random));
    }
}
