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

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.Lease;
import io.ikanos.durable.store.WorkQueue;

/**
 * The durable timers of MCP Events (phase 3): the end of a window, the quiet period of a debounce
 * or a session, the deadline of a correlation. Each timer is an entry of the durability store's
 * {@link WorkQueue}, named {@code timer:<kind>:<name>}, due at its time; so it outlives the
 * process under {@code local}, and one replica fires it under {@code distributed}.
 *
 * <p>A thread claims the due timers every {@link #TICK} and fires each through the handler of its
 * kind. A claim leaves the timer queued, due again when the claim's lease expires, so a timer
 * whose replica stops while firing it fires again later: handlers are idempotent. Once fired, it
 * is dequeued, unless something queued it again meanwhile, or the handler asks to fire it again
 * later (a debounce whose key had a new event). A handler that fails leaves it for the lease's
 * expiry, which retries it.</p>
 *
 * <p>Timers are not {@code StartTimer} entries of the journal: a timer must be found when it is
 * due without replaying any journal, which the queue's due time gives.</p>
 */
final class DurableTimers {

    /** The prefix of every timer's entry in the work queue. */
    static final String PREFIX = "timer:";

    /** How often the due timers are claimed. */
    static final Duration TICK = Duration.ofMillis(250);

    /** How long a claimed timer is held: a handler that fails or stops is retried after it. */
    static final Duration LEASE = Duration.ofSeconds(10);

    private static final Logger LOGGER = Logger.getLogger(DurableTimers.class.getName());

    /** Fires the timers of one kind. */
    @FunctionalInterface
    interface Handler {

        /**
         * Fires the timer {@code name}, idempotently: it may fire again after a crash.
         *
         * @return when to fire it again, or empty when it is done
         */
        Optional<Instant> fire(String name) throws Exception;
    }

    private final WorkQueue queue;
    private final String owner;
    private final Map<String, Handler> handlers;
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private volatile boolean stopping;
    private volatile boolean failing;

    /**
     * @param owner the name of this replica's claims
     * @param handlers the handler of each kind of timer
     */
    DurableTimers(WorkQueue queue, String owner, Map<String, Handler> handlers) {
        this.queue = Objects.requireNonNull(queue, "queue");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.handlers = Map.copyOf(handlers);
    }

    /** The work queue entry of the timer {@code name} of {@code kind}. */
    static ExecutionId entry(String kind, String name) {
        return new ExecutionId(PREFIX + kind + ":" + name);
    }

    /**
     * Sets the timer {@code name} of {@code kind} to fire at {@code due}, replacing the time it
     * had. A time in the past fires at the next tick.
     */
    void schedule(String kind, String name, Instant due) {
        // Millisecond precision: what every store keeps, so a dequeue compares what it reads
        queue.enqueue(entry(kind, name), due.truncatedTo(ChronoUnit.MILLIS));
    }

    /** Starts claiming the due timers, on a virtual thread. */
    void start() {
        Thread started = Thread.ofVirtual().name("ikanos-events-timers").unstarted(this::loop);
        if (thread.compareAndSet(null, started)) {
            started.start();
        }
    }

    /** Stops claiming timers; a timer being fired finishes first. */
    void stop() {
        stopping = true;
        Thread running = thread.get();
        if (running != null) {
            running.interrupt();
            try {
                running.join(LEASE.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void loop() {
        while (!stopping) {
            try {
                fireDue();
                failing = false;
            } catch (RuntimeException e) {
                if (!failing) {
                    failing = true;
                    LOGGER.log(Level.WARNING, "Claiming the due timers of MCP Events failed;"
                            + " retrying every " + TICK.toMillis() + " ms", e);
                }
            }
            try {
                Thread.sleep(TICK);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Fires every timer due now, one at a time.
     *
     * @return the number fired
     */
    int fireDue() {
        return fireDue(Integer.MAX_VALUE);
    }

    /**
     * Fires at most {@code limit} timers due now, those due first before the others: some may
     * be due again before the last one fired.
     *
     * @return the number fired
     */
    int fireDue(int limit) {
        int fired = 0;
        while (!stopping && fired < limit) {
            Optional<Lease> claimed = queue.claim(owner, LEASE);
            if (claimed.isEmpty()) {
                return fired;
            }
            fire(claimed.get());
            fired++;
        }
        return fired;
    }

    private void fire(Lease lease) {
        String id = lease.executionId().value();
        try {
            Handler handler = null;
            String name = null;
            if (id.startsWith(PREFIX)) {
                int split = id.indexOf(':', PREFIX.length());
                if (split > 0) {
                    handler = handlers.get(id.substring(PREFIX.length(), split));
                    name = id.substring(split + 1);
                }
            }
            if (handler == null) {
                // Not a timer of this runtime, such as one of a kind a later version added:
                // left queued, claimed again once the lease expires
                LOGGER.log(Level.FINE, () -> "No handler for queued entry '" + id + "'");
                return;
            }
            Optional<Instant> again;
            try {
                again = handler.fire(name);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Timer '" + id + "' failed; it fires again in "
                        + LEASE.toSeconds() + " s", e);
                return;
            }
            if (again.isPresent()) {
                queue.enqueue(lease.executionId(), again.get().truncatedTo(ChronoUnit.MILLIS));
            } else {
                // Unless queued again meanwhile, such as by a new event of a debounced key
                queue.dequeue(lease.executionId(), lease.expiresAt());
            }
        } finally {
            try {
                queue.release(lease);
            } catch (RuntimeException e) {
                // Unreleased, the lease expires on its own
            }
        }
    }
}
