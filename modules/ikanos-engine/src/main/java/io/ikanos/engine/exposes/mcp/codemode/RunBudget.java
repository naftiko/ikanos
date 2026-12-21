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
package io.ikanos.engine.exposes.mcp.codemode;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The budget of one run of a submitted flow, shared by every step of its tree, the tracks of a
 * {@code parallel} step and the items of a {@code forEach} included. Each check stops the run with
 * a {@link RunStoppedException} that names the limit; nothing in the budget comes from the flow or
 * its caller.
 *
 * <p>Validation already bounds the worst case of a flow (its steps, its depth and its tool calls,
 * every loop at its limit), so these checks are the second line: they hold even if a step the
 * validator did not foresee runs more than it planned.</p>
 */
public final class RunBudget {

    /** The most bytes of tool results one run may hold, as a multiple of one result's cap. */
    static final int HELD_RESULTS_FACTOR = 16;

    private final int maxSteps;
    private final int maxToolCalls;
    private final long maxToolResultBytes;
    private final long maxHeldBytes;
    private final long deadlineNanos;
    private final LongSupplier clock;
    private final CodeModeFlag flag;
    private final long generation;
    private final AtomicInteger steps = new AtomicInteger();
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicLong heldBytes = new AtomicLong();

    /**
     * @param maxSteps the most steps the run may execute, loop items and tracks included
     * @param maxToolCalls the most tool calls the run may make
     * @param maxToolResultBytes the largest tool result, serialized, a step may receive
     * @param timeoutMs the wall-clock time the run may take
     * @param flag the code mode flag, whose kill switch stops the run
     */
    RunBudget(int maxSteps, int maxToolCalls, long maxToolResultBytes, long timeoutMs,
            CodeModeFlag flag) {
        this(maxSteps, maxToolCalls, maxToolResultBytes, timeoutMs, flag, System::nanoTime);
    }

    RunBudget(int maxSteps, int maxToolCalls, long maxToolResultBytes, long timeoutMs,
            CodeModeFlag flag, LongSupplier clock) {
        this.maxSteps = maxSteps;
        this.maxToolCalls = maxToolCalls;
        this.maxToolResultBytes = maxToolResultBytes;
        this.maxHeldBytes = maxToolResultBytes * HELD_RESULTS_FACTOR;
        this.clock = clock;
        this.deadlineNanos = clock.getAsLong() + timeoutMs * 1_000_000L;
        this.flag = flag;
        this.generation = flag.generation();
    }

    /**
     * Checked before each step: the kill switch, the time and the step count.
     *
     * @throws RunStoppedException when one of them stops the run
     */
    void beforeStep(String stepName) {
        checkStillAllowed();
        if (steps.incrementAndGet() > maxSteps) {
            throw new RunStoppedException(RunStoppedException.TOO_MANY_STEPS,
                    "The flow ran more than " + maxSteps + " steps; it stopped before step '"
                            + stepName + "'.");
        }
    }

    /**
     * Checked before each tool call: the kill switch, the time and the tool call count.
     *
     * @throws RunStoppedException when one of them stops the run
     */
    void beforeToolCall(String stepName, String toolName) {
        checkStillAllowed();
        if (toolCalls.incrementAndGet() > maxToolCalls) {
            throw new RunStoppedException(RunStoppedException.TOO_MANY_TOOL_CALLS,
                    "The flow made more than " + maxToolCalls + " tool calls; step '" + stepName
                            + "' did not call '" + toolName + "'.");
        }
    }

    /**
     * Charges one tool result, by the size of its serialized form.
     *
     * @throws RunStoppedException when the result, or all the results held, are too large
     */
    void chargeToolResult(String stepName, String toolName, long bytes) {
        if (bytes > maxToolResultBytes) {
            throw new RunStoppedException(RunStoppedException.TOOL_RESULT_TOO_LARGE,
                    "Tool '" + toolName + "', called by step '" + stepName + "', returned "
                            + bytes + " bytes; a flow takes at most " + maxToolResultBytes
                            + " bytes per tool result.");
        }
        if (heldBytes.addAndGet(bytes) > maxHeldBytes) {
            throw new RunStoppedException(RunStoppedException.TOO_MUCH_DATA,
                    "The tool results of the flow exceed " + maxHeldBytes + " bytes.");
        }
    }

    private void checkStillAllowed() {
        if (!flag.allows(generation)) {
            throw new RunStoppedException(RunStoppedException.DISABLED,
                    "Code mode was turned off while the flow ran.");
        }
        if (clock.getAsLong() - deadlineNanos > 0) {
            throw new RunStoppedException(RunStoppedException.TIMEOUT,
                    "The flow ran out of time.");
        }
    }

    /** @return the tool calls made so far */
    int toolCalls() {
        return toolCalls.get();
    }

    /** @return the steps executed so far */
    int steps() {
        return steps.get();
    }
}
