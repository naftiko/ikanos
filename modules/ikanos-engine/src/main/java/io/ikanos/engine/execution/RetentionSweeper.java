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
package io.ikanos.engine.execution;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.ClientLease;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Stores;
import io.ikanos.engine.observability.TelemetryBootstrap;

/**
 * Deletes what the durability store no longer needs to keep (#1189), in the background:
 *
 * <ul>
 *   <li>the executions that ended (completed, failed or cancelled) more than {@code retention}
 *       ago, and at least {@link #MIN_AGE} ago, so a step still in flight in an execution
 *       cancelled a moment before (cancelling does not wait for it) finishes before its journal
 *       goes, with the executions nested in them, their journal, inbox, blobs, queue entry and
 *       lease. Running and waiting executions are never deleted. The index record goes last and
 *       only if the execution is still terminal and ended before the cutoff, so a sweep cut short
 *       is finished by the next one, and two replicas sweeping at once never conflict;</li>
 *   <li>the client state entries that expired ({@link io.ikanos.durable.store.ClientStateStore}).</li>
 * </ul>
 *
 * <p>Each sweep runs under a lease of the store, so on a shared store one replica sweeps at a time,
 * in batches of {@link #BATCH}, at most {@link #MAX_BATCHES} of each kind per sweep. It logs what
 * it deleted at debug level ({@code FINE}) and counts it in the control port's metrics. Without a
 * {@code retention}, executions are kept for ever and only expired client entries are deleted.</p>
 */
final class RetentionSweeper implements AutoCloseable {

    /** The most executions, or client entries, deleted per batch. */
    static final int BATCH = 100;

    /** The most batches of each kind per sweep, so one sweep never runs for long. */
    static final int MAX_BATCHES = 10;

    /** The namespace of the sweep's lease, which no consumed adapter can have: it has a space. */
    static final String LEASE_NAMESPACE = "ikanos engine";

    /** The name of the sweep's lease. */
    static final String LEASE_NAME = "retention-sweep";

    /** The least time an execution is kept once it ended, whatever {@code retention} says. */
    static final Duration MIN_AGE = Duration.ofMinutes(1);

    /** How long a sweep holds its lease, should its replica stop before releasing it. */
    static final Duration LEASE_FOR = Duration.ofMinutes(5);

    private static final Logger LOGGER = Logger.getLogger(RetentionSweeper.class.getName());

    /** What a sweep did. */
    record Sweep(boolean ran, int executions, int clientEntries) {
    }

    private final Stores stores;
    private final Duration retention;
    private final String owner;
    private ScheduledExecutorService scheduler;

    /**
     * @param retention how long an ended execution is kept, or {@code null} to keep it for ever
     * @param owner who holds the sweep's lease: this replica
     */
    RetentionSweeper(Stores stores, Duration retention, String owner) {
        this.stores = stores;
        this.retention = retention == null || retention.compareTo(MIN_AGE) >= 0 ? retention
                : MIN_AGE;
        this.owner = owner;
    }

    /**
     * How often to sweep: a tenth of the retention, between 1 second and 1 minute (6 seconds at
     * least in practice, since the retention is raised to {@link #MIN_AGE}), so an execution is
     * deleted soon after its retention ends; every minute without one.
     */
    static Duration interval(Duration retention) {
        if (retention == null) {
            return Duration.ofMinutes(1);
        }
        Duration tenth = retention.dividedBy(10);
        return tenth.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1)
                : tenth.compareTo(Duration.ofMinutes(1)) > 0 ? Duration.ofMinutes(1) : tenth;
    }

    /** Starts sweeping every {@link #interval}, on a daemon thread. */
    synchronized void start() {
        if (scheduler != null) {
            return;
        }
        long every = interval(retention).toMillis();
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ikanos-retention-sweeper");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::sweepQuietly, every, every, TimeUnit.MILLISECONDS);
    }

    private void sweepQuietly() {
        try {
            sweep();
        } catch (RuntimeException e) {
            // The class only: a store message may quote its URL. The next sweep tries again.
            TelemetryBootstrap.get().getMetrics().recordDurabilitySweep("error", 0, 0);
            LOGGER.log(Level.WARNING, "The retention sweep failed ("
                    + e.getClass().getSimpleName() + "); the next one tries again");
        }
    }

    /** Sweeps once, unless another replica holds the sweep's lease. */
    Sweep sweep() {
        Optional<ClientLease> lease =
                stores.clients().lease(LEASE_NAMESPACE, LEASE_NAME, owner, LEASE_FOR);
        if (lease.isEmpty()) {
            TelemetryBootstrap.get().getMetrics().recordDurabilitySweep("skipped", 0, 0);
            LOGGER.fine("Retention sweep skipped: another replica is sweeping");
            return new Sweep(false, 0, 0);
        }
        try {
            int executions = retention == null ? 0 : sweepExecutions();
            int entries = sweepClientEntries();
            TelemetryBootstrap.get().getMetrics().recordDurabilitySweep("ok", executions,
                    entries);
            LOGGER.fine("Retention sweep deleted " + executions + " executions and " + entries
                    + " expired client state entries");
            return new Sweep(true, executions, entries);
        } finally {
            stores.clients().release(lease.get());
        }
    }

    private int sweepExecutions() {
        int deleted = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            List<ExecutionId> ended = stores.index().listEnded(retention, BATCH);
            for (ExecutionId root : ended) {
                if (purge(root)) {
                    deleted++;
                }
            }
            if (ended.size() < BATCH) {
                break;
            }
        }
        return deleted;
    }

    /**
     * Deletes an ended root execution and the executions nested in it: their journal, inbox,
     * blobs, queue entry and lease first, each delete harmless to repeat, then their index records
     * under the condition that the root still ended before the cutoff.
     *
     * @return whether this sweep deleted the root's record, not another replica's
     */
    boolean purge(ExecutionId root) {
        List<ExecutionId> executions = new ArrayList<>();
        for (ExecutionStatus status : ExecutionStatus.values()) {
            stores.index().listUnder(root.value() + "/", status)
                    .forEach(record -> executions.add(record.executionId()));
        }
        executions.add(root);
        for (ExecutionId execution : executions) {
            stores.journal().truncate(execution);
            stores.inbox().deleteAll(execution);
            stores.blobs().deleteAll(execution);
            stores.queue().forget(execution);
        }
        return stores.index().deleteEnded(root, retention);
    }

    private int sweepClientEntries() {
        int deleted = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            int count = stores.clients().deleteExpired(BATCH);
            deleted += count;
            if (count < BATCH) {
                break;
            }
        }
        return deleted;
    }

    /**
     * Stops sweeping. A sweep in progress gets a few seconds to finish, before the store closes;
     * one cut short is finished by the next start's sweeps.
     */
    @Override
    public synchronized void close() {
        if (scheduler == null) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        scheduler = null;
    }
}
