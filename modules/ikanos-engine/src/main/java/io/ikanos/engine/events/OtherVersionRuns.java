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
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.Failure;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.UnleasedQuery;
import tools.jackson.databind.JsonNode;

/**
 * The unfinished runs another version of the capability started (#1629), which this one cannot
 * go on with: their steps may be others now. Left as they are, they would hold their flow's
 * schedule ({@code overlap}) and their lane for good, so they are failed with
 * {@value TriggeredExecutions#SPEC_CHANGED}, each leaving one dead letter to replay
 * ({@link DeadLetters#ofRun}), their open waits ended.
 *
 * <p>On a store of one process, no other process can run them: they are failed at the start. On
 * a shared store, a rolling deployment has replicas of both versions, so a run is left alone, and
 * an event that arrives for it waits in the store, until this replica has seen it for
 * {@link #GRACE} without any replica running it. That time is counted in memory, from when the
 * run was first seen: the time a run parked at may be days ago. It starts again when the run
 * changed meanwhile, or this process did. A parked run that something arrived for by the end of
 * it is left for {@link #WAKE_SWEEPS} sweeps more, for a replica of its version to wake it.</p>
 *
 * <p>The runs of an ordered lane go one at a time, so only the oldest of a lane is waited for:
 * the ones behind it do not run whatever their replicas do. Once the runs of other versions have
 * been the ones holding a lane for {@link #GRACE}, with no sign that a replica runs them, they
 * are failed one after the other.</p>
 */
final class OtherVersionRuns {

    /** How long a run of another version is left to the replicas of its version. */
    static final Duration GRACE = StatefulTriggers.UNKNOWN_GRACE;

    /** How many lease periods, one per sweep, a run is left to be woken by what arrived for it. */
    static final int WAKE_SWEEPS = 2;

    /** The most runs of each status a sweep of a shared store looks at; the next one goes on. */
    static final int PAGE = 500;

    /** The most runs watched at once; the others are once some of these are done with. */
    static final int MAX_WATCHED = 100_000;

    /** Why such a run failed, which its dead letter says too. */
    static final Failure CHANGED = new Failure(TriggeredExecutions.SPEC_CHANGED,
            "The capability changed before this run of the flow ended, and no process of its"
                    + " version was left to go on with it. A replay starts the flow again from"
                    + " its first step, and repeats the calls this run already made");

    private static final Failure INCOMPLETE = new Failure(TriggeredExecutions.INCOMPLETE,
            "The execution was not fully recorded before the process stopped");

    private static final Logger LOGGER = Logger.getLogger(OtherVersionRuns.class.getName());

    /** A run seen without a replica running it, and its last change as it was then. */
    private static final class Sight {
        final Instant since;
        final Optional<Instant> updatedAt;
        /** When something was first found to have arrived for it, once its time was over. */
        Instant arrived;
        long turn;

        Sight(Instant since, Optional<Instant> updatedAt) {
            this.since = since;
            this.updatedAt = updatedAt;
        }
    }

    /** What is known of a lane that has runs of other versions. */
    private static final class Lane {
        /** Its oldest run when it was last looked at, if another version's. */
        ExecutionId head;
        /** Since when the runs of other versions hold it with none running, or {@code null}. */
        Instant since;
        long turn;
    }

    /** The runs of one status, read a page per sweep, over and over. */
    private static final class Watch {
        final ExecutionStatus status;
        final Map<ExecutionId, Sight> seen = new HashMap<>();
        ExecutionRecord after;
        long turn;

        Watch(ExecutionStatus status) {
            this.status = status;
        }
    }

    private final JournaledRunner runner;
    private final Clock clock;
    private final DeadLetters deadLetters;
    private final BooleanSupplier stopping;
    private final List<Watch> watches = List.of(new Watch(ExecutionStatus.RUNNING),
            new Watch(ExecutionStatus.SUSPENDED));
    private final Map<String, Lane> lanes = new HashMap<>();
    private volatile Consumer<String> onFailed = flow -> {
    };
    private volatile Consumer<ExecutionId> onEnded = run -> {
    };
    private volatile boolean failing;

    /** @param stopping whether the process is stopping, which leaves the runs to the next one */
    OtherVersionRuns(JournaledRunner runner, Clock clock, DeadLetters deadLetters,
            BooleanSupplier stopping) {
        this.runner = runner;
        this.clock = clock;
        this.deadLetters = deadLetters;
        this.stopping = stopping;
    }

    /** Sets what is told the flow of each run failed. */
    void onFailed(Consumer<String> listener) {
        this.onFailed = listener;
    }

    /** Sets what ends the open waits of a run that failed. */
    void onEnded(Consumer<ExecutionId> listener) {
        this.onEnded = listener;
    }

    /** Whether another version of the capability started a run. */
    boolean isOther(ExecutionRecord run) {
        return !run.specDigest().equals(runner.specDigest());
    }

    /**
     * Fails the runs of other versions that no process can go on with: every one on a store of
     * one process; on a shared store, those of the next page that were left alone long enough.
     *
     * @return how many were failed
     */
    synchronized int sweep() {
        int failed = 0;
        RuntimeException first = null;
        for (Watch watch : watches) {
            if (!runner.isShared()) {
                // Every page each time: a sweep that broke off never leaves the first ones out
                watch.after = null;
            }
            boolean more = true;
            while (more && !stopping.getAsBoolean()) {
                List<ExecutionRecord> page = runner.listUnowned(UnleasedQuery
                        .of(watch.status, TriggeredExecutions.TRIGGER)
                        .ofOtherSpecs(runner.specDigest()).following(watch.after), PAGE);
                Map<String, Deque<ExecutionId>> lanesDue = new HashMap<>();
                for (ExecutionRecord run : page) {
                    if (stopping.getAsBoolean()) {
                        return failed;
                    }
                    try {
                        if (runner.isShared() ? failWhenDue(watch, run, lanesDue)
                                : fail(run)) {
                            failed++;
                        }
                    } catch (RuntimeException e) {
                        // One that cannot be read or failed never keeps the others from it
                        first = first == null ? e : first;
                    }
                }
                boolean full = page.size() == PAGE;
                if (full) {
                    watch.after = page.get(PAGE - 1);
                } else {
                    turnOver(watch);
                }
                more = full && !runner.isShared();
            }
        }
        report(failed, first);
        return failed;
    }

    /**
     * Sweeps again when a run could not be failed last time. On a store of one process only the
     * start sweeps, so such a run would hold its flow until the next one.
     */
    void retry() {
        if (failing) {
            sweep();
        }
    }

    private void report(int failed, RuntimeException error) {
        if (failed > 0) {
            LOGGER.log(Level.WARNING, () -> failed + " unfinished run(s) of another version of"
                    + " the capability failed (" + TriggeredExecutions.SPEC_CHANGED + "), each"
                    + " kept as a dead letter to replay");
        }
        if (error != null && !failing) {
            LOGGER.log(Level.WARNING, "A run of another version of the capability could not be"
                    + " failed; it is tried again within a minute", error);
        }
        failing = error != null;
    }

    /** Every run of the status was looked at: forgets those that ended, or that one runs. */
    private void turnOver(Watch watch) {
        long turn = watch.turn;
        watch.seen.values().removeIf(sight -> sight.turn != turn);
        if (watch.status == ExecutionStatus.RUNNING) {
            lanes.values().removeIf(lane -> lane.turn != turn);
        }
        watch.turn++;
        watch.after = null;
    }

    /**
     * Fails a run of a shared store once it was left alone long enough.
     *
     * @param lanesDue for each lane looked at in this page, the runs it may fail now, in order
     */
    private boolean failWhenDue(Watch watch, ExecutionRecord run,
            Map<String, Deque<ExecutionId>> lanesDue) {
        ExecutionId id = run.executionId();
        Instant now = clock.instant();
        Sight sight = watch.seen.get(id);
        if (sight == null) {
            if (runner.input(id).isEmpty() || runner.result(id).isPresent()) {
                // Cut short while it was recorded, or as it ended: no version has to run it
                settle(run);
                return false;
            }
            if (watch.seen.size() >= MAX_WATCHED) {
                return false;
            }
            sight = new Sight(now, runner.updatedAt(id));
            watch.seen.put(id, sight);
        }
        sight.turn = watch.turn;
        // Only running ones go in their lane: an ordered flow never parks
        String lane = watch.status == ExecutionStatus.RUNNING
                ? run.labels().get(TriggeredExecutions.LANE) : null;
        // Looked at whatever the run's own time: the lane's is counted from it
        boolean next = lane == null || id.equals(lanesDue.computeIfAbsent(lane,
                l -> due(l, now, watch.turn)).peek());
        if (!next || !isOver(sight.since, now) || isWaking(run, sight, now)) {
            return false;
        }
        boolean arrivedBefore = sight.arrived != null;
        boolean failed = fail(run, sight);
        if (failed || arrivedBefore || sight.arrived == null) {
            // Failed, or run by a replica since: then its time starts again
            watch.seen.remove(id);
        }
        if (lane != null) {
            Deque<ExecutionId> due = lanesDue.get(lane);
            if (!failed) {
                // Those behind it wait for it
                due.clear();
                return false;
            }
            lanes.get(lane).head = null;
            due.poll();
            if (due.isEmpty()) {
                // Read again for the next one, if the lane is longer than what was read
                lanesDue.remove(lane);
            }
        }
        return failed;
    }

    /**
     * Whether a parked run has what it waits for, and a replica of its version may still wake
     * it: such a replica looks once per lease period. Delivering leaves {@code updatedAt} as it
     * was, so this is told from the inbox.
     */
    private boolean isWaking(ExecutionRecord run, Sight sight, Instant now) {
        if (run.status() != ExecutionStatus.SUSPENDED) {
            return false;
        }
        if (sight.arrived == null && runner.hasPendingUpdates(run.executionId())) {
            sight.arrived = now;
        }
        return sight.arrived != null && sight.arrived
                .plus(runner.leaseFor().multipliedBy(WAKE_SWEEPS)).isAfter(now);
    }

    private static boolean isOver(Instant since, Instant now) {
        return !since.plus(GRACE).isAfter(now);
    }

    /**
     * The oldest runs of a lane up to the first one of this version, when runs of other versions
     * have held the lane long enough with none running, else none. A lane that moves on without this version is one
     * that a replica of the other still runs, so its time starts again; one that waits for a run
     * of this version waits for no other, and its time is not counted.
     */
    private Deque<ExecutionId> due(String label, Instant now, long turn) {
        List<ExecutionRecord> runs = runner.listLabelled(ExecutionStatus.RUNNING,
                TriggeredExecutions.LANE, label, null, TriggeredExecutions.LANE_SCAN + 1);
        Set<ExecutionId> unowned = new HashSet<>();
        runner.listUnowned(UnleasedQuery.of(ExecutionStatus.RUNNING, TriggeredExecutions.LANE)
                .labelled(label), TriggeredExecutions.LANE_SCAN + 1)
                .forEach(run -> unowned.add(run.executionId()));
        Lane lane = lanes.computeIfAbsent(label, l -> new Lane());
        lane.turn = turn;
        Deque<ExecutionId> due = new ArrayDeque<>();
        if (runs.isEmpty()) {
            return due;
        }
        List<ExecutionRecord> owned = runs.stream()
                .filter(run -> !unowned.contains(run.executionId())).toList();
        ExecutionRecord head = runs.get(0);
        boolean movedOn = lane.head != null && !lane.head.equals(head.executionId());
        lane.head = isOther(head) ? head.executionId() : null;
        if (movedOn || owned.stream().anyMatch(this::isOther)) {
            lane.since = null;
        }
        if (!owned.isEmpty() || !isOther(head)) {
            if (lane.since != null && !isOver(lane.since, now)) {
                lane.since = null;
            }
            return due;
        }
        if (lane.since == null) {
            lane.since = now;
        }
        if (isOver(lane.since, now)) {
            runs.stream().takeWhile(this::isOther)
                    .forEach(run -> due.add(run.executionId()));
        }
        return due;
    }

    /**
     * Fails a run of a store of one process, unless it ended or was woken since it was listed.
     *
     * @return whether it was failed, with a dead letter
     */
    boolean fail(ExecutionRecord run) {
        return fail(run, null);
    }

    /**
     * Fails a run, decided again under its lock and lease: not one that a replica took over,
     * woke, parked or ended since {@code sight}, or since it was listed. Its dead letter is
     * recorded first, and shows once the run failed for this reason only, so a process that
     * stops in between leaves neither a run without one, nor one for a run that went on.
     *
     * @param sight what it was when first seen, or {@code null} to go by its status alone
     */
    private boolean fail(ExecutionRecord run, Sight sight) {
        if (settle(run)) {
            return false;
        }
        ExecutionId id = run.executionId();
        JsonNode input = (JsonNode) runner.input(id).orElseThrow();
        boolean failed = runner.failIf(id, run.status(), view -> {
            if (sight != null && (!runner.updatedAt(id).equals(sight.updatedAt)
                    || isWaking(run, sight, clock.instant()))) {
                return false;
            }
            deadLetters.ofRun(run, input, CHANGED);
            // A parked run is taken from whoever would wake it, which no lease keeps from it
            return run.status() != ExecutionStatus.SUSPENDED || runner.compareAndSetStatus(id,
                    ExecutionStatus.SUSPENDED, ExecutionStatus.RUNNING);
        }, CHANGED);
        if (failed) {
            String flow = run.labels().get(TriggeredExecutions.TRIGGER);
            onFailed.accept(flow);
            deadLetters.kept(flow);
            endWaits(id);
        }
        return failed;
    }

    /**
     * Ends a run whose process stopped as it was recorded, or once its end was journaled.
     *
     * @return whether it was one of these, with nothing left to fail
     */
    private boolean settle(ExecutionRecord run) {
        ExecutionId id = run.executionId();
        if (runner.input(id).isEmpty()) {
            // Its start was never acknowledged, so its event comes again: nothing to replay.
            // Decided again under its lock, as that start may only be slow
            runner.failIf(id, run.status(), view -> runner.input(id).isEmpty(), INCOMPLETE);
            return true;
        }
        Optional<ExecutionResult> ended = runner.result(id);
        if (ended.isEmpty()) {
            return false;
        }
        // Only its status is behind
        runner.compareAndSetStatus(id, run.status(),
                ended.get() instanceof ExecutionResult.Completed ? ExecutionStatus.COMPLETED
                        : ExecutionStatus.FAILED);
        endWaits(id);
        return true;
    }

    private void endWaits(ExecutionId run) {
        try {
            onEnded.accept(run);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "The open waits of run '" + run.value() + "', which ended,"
                    + " could not be ended; each ends at its timeout", e);
        }
    }
}
