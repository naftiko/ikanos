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
package io.ikanos.embedded;

import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;

/**
 * The limits of embedded code mode: what a submitted flow may declare, and what one run may
 * spend. They are the limits of {@code codeMode} on an MCP adapter, with the same defaults.
 * Immutable: each {@code with} method returns a copy.
 */
public final class CodeModeLimits {

    private final int maxFlowSize;
    private final int maxSteps;
    private final int maxDepth;
    private final int maxParallelTracks;
    private final int maxLoopItems;
    private final int maxToolCalls;
    private final int timeoutMs;
    private final int maxToolResultSize;
    private final int maxResultSize;
    private final int maxRunsInProgress;
    private final int maxRunsPerHour;

    private CodeModeLimits(int maxFlowSize, int maxSteps, int maxDepth, int maxParallelTracks,
            int maxLoopItems, int maxToolCalls, int timeoutMs, int maxToolResultSize,
            int maxResultSize, int maxRunsInProgress, int maxRunsPerHour) {
        this.maxFlowSize = positive("maxFlowSize", maxFlowSize);
        this.maxSteps = positive("maxSteps", maxSteps);
        this.maxDepth = positive("maxDepth", maxDepth);
        this.maxParallelTracks = positive("maxParallelTracks", maxParallelTracks);
        this.maxLoopItems = positive("maxLoopItems", maxLoopItems);
        this.maxToolCalls = positive("maxToolCalls", maxToolCalls);
        this.timeoutMs = positive("timeoutMs", timeoutMs);
        this.maxToolResultSize = positive("maxToolResultSize", maxToolResultSize);
        this.maxResultSize = positive("maxResultSize", maxResultSize);
        this.maxRunsInProgress = positive("maxRunsInProgress", maxRunsInProgress);
        this.maxRunsPerHour = positive("maxRunsPerHour", maxRunsPerHour);
    }

    /** @return the defaults of {@code codeMode} on an MCP adapter */
    public static CodeModeLimits defaults() {
        return new CodeModeLimits(McpCodeModeSpec.DEFAULT_MAX_FLOW_SIZE,
                McpCodeModeSpec.DEFAULT_MAX_STEPS, McpCodeModeSpec.DEFAULT_MAX_DEPTH,
                McpCodeModeSpec.DEFAULT_MAX_PARALLEL_TRACKS, McpCodeModeSpec.DEFAULT_MAX_LOOP_ITEMS,
                McpCodeModeSpec.DEFAULT_MAX_TOOL_CALLS, McpCodeModeSpec.DEFAULT_TIMEOUT_MS,
                McpCodeModeSpec.DEFAULT_MAX_TOOL_RESULT_SIZE,
                McpCodeModeSpec.DEFAULT_MAX_RESULT_SIZE,
                McpCodeModeSpec.DEFAULT_MAX_RUNS_IN_PROGRESS,
                McpCodeModeSpec.DEFAULT_MAX_RUNS_PER_HOUR);
    }

    /**
     * @param value the longest flow an agent may submit, in characters
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxFlowSize(int value) {
        return new CodeModeLimits(value, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the longest flow an agent may submit, in characters */
    public int maxFlowSize() {
        return maxFlowSize;
    }

    /**
     * @param value the most steps a flow may declare
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxSteps(int value) {
        return new CodeModeLimits(maxFlowSize, value, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the most steps a flow may declare */
    public int maxSteps() {
        return maxSteps;
    }

    /**
     * @param value the deepest a flow may nest steps
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxDepth(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, value, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the deepest a flow may nest steps */
    public int maxDepth() {
        return maxDepth;
    }

    /**
     * @param value the most tracks of one parallel step
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxParallelTracks(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, value, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the most tracks of one parallel step */
    public int maxParallelTracks() {
        return maxParallelTracks;
    }

    /**
     * @param value the most items one forEach step runs
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxLoopItems(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, value,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the most items one forEach step runs */
    public int maxLoopItems() {
        return maxLoopItems;
    }

    /**
     * @param value the most tool calls one run makes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxToolCalls(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                value, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the most tool calls one run makes */
    public int maxToolCalls() {
        return maxToolCalls;
    }

    /**
     * @param value how long one run may take, in milliseconds
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withTimeoutMs(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, value, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return how long one run may take, in milliseconds */
    public int timeoutMs() {
        return timeoutMs;
    }

    /**
     * @param value the largest result of one tool call, in bytes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxToolResultSize(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, value, maxResultSize, maxRunsInProgress, maxRunsPerHour);
    }

    /** @return the largest result of one tool call, in bytes */
    public int maxToolResultSize() {
        return maxToolResultSize;
    }

    /**
     * @param value the largest result of a run, in bytes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxResultSize(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, value, maxRunsInProgress,
                maxRunsPerHour);
    }

    /** @return the largest result of a run, in bytes */
    public int maxResultSize() {
        return maxResultSize;
    }

    /**
     * @param value the most runs in progress at once
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxRunsInProgress(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, value, maxRunsPerHour);
    }

    /** @return the most runs in progress at once */
    public int maxRunsInProgress() {
        return maxRunsInProgress;
    }

    /**
     * @param value the most flows submitted in one hour
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is not positive
     */
    public CodeModeLimits withMaxRunsPerHour(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                value);
    }

    /** @return the most flows submitted in one hour */
    public int maxRunsPerHour() {
        return maxRunsPerHour;
    }

    /** @return these limits as the {@code codeMode} declaration of an adapter in code-only mode */
    McpCodeModeSpec toSpec() {
        McpCodeModeSpec spec = new McpCodeModeSpec();
        spec.setMode(McpCodeModeSpec.MODE_CODE);
        spec.setMaxFlowSize(maxFlowSize);
        spec.setMaxSteps(maxSteps);
        spec.setMaxDepth(maxDepth);
        spec.setMaxParallelTracks(maxParallelTracks);
        spec.setMaxLoopItems(maxLoopItems);
        spec.setMaxToolCalls(maxToolCalls);
        spec.setTimeoutMs(timeoutMs);
        spec.setMaxToolResultSize(maxToolResultSize);
        spec.setMaxResultSize(maxResultSize);
        spec.setMaxRunsInProgress(maxRunsInProgress);
        spec.setMaxRunsPerHour(maxRunsPerHour);
        return spec;
    }

    private static int positive(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be positive, not " + value);
        }
        return value;
    }
}
