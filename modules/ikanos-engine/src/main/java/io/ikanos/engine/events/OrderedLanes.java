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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * Runs tasks one at a time per lane, in the order they were handed over, on a shared executor
 * (plan item 33, {@code on.ordered}): a lane is the flow and the ordering key of an event, and
 * its next task starts once the one before has ended, whether it succeeded or failed. Lanes do
 * not wait on each other, and a lane with no task left takes no room.
 */
final class OrderedLanes {

    private final Executor workers;
    /** The tasks waiting in each busy lane, behind the one that runs. */
    private final Map<String, ArrayDeque<Runnable>> waiting = new HashMap<>();

    OrderedLanes(Executor workers) {
        this.workers = workers;
    }

    /**
     * Runs the task once the tasks handed over before it in the same lane have ended.
     *
     * @throws RejectedExecutionException when the executor takes no task, the lane being idle
     */
    void execute(String lane, Runnable task) {
        synchronized (waiting) {
            ArrayDeque<Runnable> queue = waiting.get(lane);
            if (queue != null) {
                queue.add(task);
                return;
            }
            waiting.put(lane, new ArrayDeque<>());
        }
        try {
            run(lane, task);
        } catch (RejectedExecutionException e) {
            abandon(lane);
            throw e;
        }
    }

    /**
     * Takes out the tasks waiting in a lane, which never run here then; the one that runs keeps
     * the lane until it ends.
     *
     * @return the tasks taken out, in their order
     */
    List<Runnable> drop(String lane) {
        synchronized (waiting) {
            ArrayDeque<Runnable> queue = waiting.get(lane);
            if (queue == null) {
                return List.of();
            }
            List<Runnable> dropped = new ArrayList<>(queue);
            queue.clear();
            return dropped;
        }
    }

    /** The tasks waiting behind a running one, in every lane. */
    int waitingCount() {
        synchronized (waiting) {
            return waiting.values().stream().mapToInt(ArrayDeque::size).sum();
        }
    }

    private void run(String lane, Runnable task) {
        workers.execute(() -> {
            try {
                task.run();
            } finally {
                next(lane);
            }
        });
    }

    /** Starts the lane's next task, or frees the lane when none waits. */
    private void next(String lane) {
        Runnable task;
        synchronized (waiting) {
            ArrayDeque<Runnable> queue = waiting.get(lane);
            task = queue == null ? null : queue.poll();
            if (task == null) {
                waiting.remove(lane);
                return;
            }
        }
        try {
            run(lane, task);
        } catch (RejectedExecutionException e) {
            // The executor is shut down: the task and those behind it never run
            cancel(task);
            abandon(lane);
        }
    }

    /** Frees the lane, cancelling what still waits in it. */
    private void abandon(String lane) {
        ArrayDeque<Runnable> queue;
        synchronized (waiting) {
            queue = waiting.remove(lane);
        }
        if (queue != null) {
            queue.forEach(OrderedLanes::cancel);
        }
    }

    private static void cancel(Runnable task) {
        if (task instanceof Future<?> future) {
            future.cancel(false);
        }
    }
}
