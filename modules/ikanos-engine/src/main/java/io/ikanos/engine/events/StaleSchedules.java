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

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.engine.execution.Durability;
import io.ikanos.spec.IkanosSpec;

/**
 * Removes the schedule state of a capability that declares no MCP Events any more (#1566). Such
 * a capability has no {@link EventsRuntime}, whose hourly purge removes the checkpoint and the
 * pause of a schedule that is gone: without this, the entries its earlier versions left would
 * stay in the store, and the same schedule declared again later would go on from the old cursor
 * (catching up the whole time in between) and under the old pause.
 *
 * <p>Every schedule entry of the capability's scope ({@link SourceCheckpoints#scopeOf}) is one
 * it no longer declares, so each is removed once no replica holds the lease of its checkpoint.
 * A replica of an earlier version that still reads a schedule, during a rolling update, keeps
 * its entries: they are looked at again every {@link #RETRY} until none is left, then no more.
 * The entries of another capability on the same store are never looked at.</p>
 */
public final class StaleSchedules {

    /** How long to wait before looking again at the entries a replica still reads. */
    static final Duration RETRY = CheckSource.LEASE;

    /** How long a stop waits for a pass in progress. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(2);

    private static final Logger LOGGER = Logger.getLogger(StaleSchedules.class.getName());

    private final SourceCheckpoints checkpoints;
    private final Duration retry;
    private volatile ScheduledExecutorService pruning;

    StaleSchedules(SourceCheckpoints checkpoints, Duration retry) {
        this.checkpoints = checkpoints;
        this.retry = retry;
    }

    /**
     * What removes the schedule state a capability without MCP Events may have left, or
     * {@code null} when its durability mode keeps none in a store.
     *
     * @param spec the capability, which declares no MCP Events
     */
    public static StaleSchedules of(IkanosSpec spec, Durability durability) {
        SubscriptionStore store = durability.subscriptions();
        if (store == null || store.features().isEmpty()) {
            return null;
        }
        return new StaleSchedules(new SourceCheckpoints(store, Clock.systemUTC(),
                UUID.randomUUID().toString(),
                SourceCheckpoints.scopeOf(EventsRuntime.titleOf(spec))), RETRY);
    }

    /**
     * Removes the entries now, at the capability's start, and looks again later at those a
     * replica still reads, or when the store did not answer.
     */
    public void start() {
        if (!pass()) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("ikanos-stale-schedules").factory());
        pruning = executor;
        retryLater(executor);
    }

    /** Stops looking at the entries; those left stay until the next start. */
    public void stop() {
        ScheduledExecutorService executor = pruning;
        if (executor != null) {
            executor.shutdownNow();
            try {
                // A pass in progress ends before the store closes
                executor.awaitTermination(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * One pass that never throws.
     *
     * @return whether another is needed: a replica still reads a schedule, or the pass failed
     */
    private boolean pass() {
        try {
            return prune().leased() > 0;
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Removing the state of the schedules this capability no"
                    + " longer declares failed; trying again in " + retry.toSeconds() + " s", e);
            return true;
        }
    }

    private void retryLater(ScheduledExecutorService executor) {
        try {
            executor.schedule(() -> {
                if (pass()) {
                    retryLater(executor);
                } else {
                    executor.shutdown();
                }
            }, retry.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Stopped meanwhile
        }
    }

    /** One pass: removes every schedule entry of the capability that no replica reads. */
    SourceCheckpoints.Pruned prune() {
        SourceCheckpoints.Pruned pruned = checkpoints.prune(source -> true);
        if (pruned.removed() > 0) {
            LOGGER.log(Level.INFO, () -> "Removed " + pruned.removed() + " checkpoint(s) and"
                    + " pause(s) of schedules this capability no longer declares");
        }
        return pruned;
    }
}
