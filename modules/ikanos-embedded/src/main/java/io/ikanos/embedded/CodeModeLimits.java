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
    private final int maxJsonPathNodes;
    private final int maxJsonPathResults;

    private CodeModeLimits(int maxFlowSize, int maxSteps, int maxDepth, int maxParallelTracks,
            int maxLoopItems, int maxToolCalls, int timeoutMs, int maxToolResultSize,
            int maxResultSize, int maxRunsInProgress, int maxRunsPerHour, int maxJsonPathNodes,
            int maxJsonPathResults) {
        this.maxFlowSize = within("maxFlowSize", maxFlowSize, 256, 65536);
        this.maxSteps = within("maxSteps", maxSteps, 1, 200);
        this.maxDepth = within("maxDepth", maxDepth, 1, 10);
        this.maxParallelTracks = within("maxParallelTracks", maxParallelTracks, 2, 16);
        this.maxLoopItems = within("maxLoopItems", maxLoopItems, 1, 1000);
        this.maxToolCalls = within("maxToolCalls", maxToolCalls, 1, 1000);
        this.timeoutMs = within("timeoutMs", timeoutMs, 1000, 600000);
        this.maxToolResultSize = within("maxToolResultSize", maxToolResultSize, 1024, 10485760);
        this.maxResultSize = within("maxResultSize", maxResultSize, 1024, 10485760);
        this.maxRunsInProgress = within("maxRunsInProgress", maxRunsInProgress, 1, 64);
        this.maxRunsPerHour = within("maxRunsPerHour", maxRunsPerHour, 1, 100000);
        this.maxJsonPathNodes = within("maxJsonPathNodes", maxJsonPathNodes, 1, 1000000);
        this.maxJsonPathResults = within("maxJsonPathResults", maxJsonPathResults, 1, 100000);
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
                McpCodeModeSpec.DEFAULT_MAX_RUNS_PER_HOUR,
                McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES,
                McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_RESULTS);
    }

    /**
     * @param value the longest flow an agent may submit, in characters
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxFlowSize(int value) {
        return new CodeModeLimits(value, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the longest flow an agent may submit, in characters */
    public int maxFlowSize() {
        return maxFlowSize;
    }

    /**
     * @param value the most steps a flow may declare
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxSteps(int value) {
        return new CodeModeLimits(maxFlowSize, value, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most steps a flow may declare */
    public int maxSteps() {
        return maxSteps;
    }

    /**
     * @param value the deepest a flow may nest steps
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxDepth(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, value, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the deepest a flow may nest steps */
    public int maxDepth() {
        return maxDepth;
    }

    /**
     * @param value the most tracks of one parallel step
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxParallelTracks(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, value, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most tracks of one parallel step */
    public int maxParallelTracks() {
        return maxParallelTracks;
    }

    /**
     * @param value the most items one forEach step runs
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxLoopItems(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, value,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most items one forEach step runs */
    public int maxLoopItems() {
        return maxLoopItems;
    }

    /**
     * @param value the most tool calls one run makes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxToolCalls(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                value, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most tool calls one run makes */
    public int maxToolCalls() {
        return maxToolCalls;
    }

    /**
     * @param value how long one run may take, in milliseconds
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withTimeoutMs(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, value, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return how long one run may take, in milliseconds */
    public int timeoutMs() {
        return timeoutMs;
    }

    /**
     * @param value the largest result of one tool call, in bytes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxToolResultSize(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, value, maxResultSize, maxRunsInProgress, maxRunsPerHour,
                maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the largest result of one tool call, in bytes */
    public int maxToolResultSize() {
        return maxToolResultSize;
    }

    /**
     * @param value the largest result of a run, in bytes
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxResultSize(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, value, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the largest result of a run, in bytes */
    public int maxResultSize() {
        return maxResultSize;
    }

    /**
     * @param value the most runs in progress at once
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxRunsInProgress(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, value, maxRunsPerHour,
                maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most runs in progress at once */
    public int maxRunsInProgress() {
        return maxRunsInProgress;
    }

    /**
     * @param value the most flows submitted in one hour
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxRunsPerHour(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                value, maxJsonPathNodes, maxJsonPathResults);
    }

    /** @return the most flows submitted in one hour */
    public int maxRunsPerHour() {
        return maxRunsPerHour;
    }

    /**
     * @param value the most nodes one JSONPath evaluation of a flow may read; lowered to the
     *        lowest {@code management.jsonPath.maxNodes} of the catalog's capabilities when above
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxJsonPathNodes(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, value, maxJsonPathResults);
    }

    /** @return the most nodes one JSONPath evaluation of a flow may read */
    public int maxJsonPathNodes() {
        return maxJsonPathNodes;
    }

    /**
     * @param value the most values one JSONPath evaluation of a flow may return; lowered to the
     *        lowest {@code management.jsonPath.maxResults} of the catalog's capabilities when
     *        above
     * @return a copy with this limit
     * @throws IllegalArgumentException when {@code value} is outside the range of the spec
     */
    public CodeModeLimits withMaxJsonPathResults(int value) {
        return new CodeModeLimits(maxFlowSize, maxSteps, maxDepth, maxParallelTracks, maxLoopItems,
                maxToolCalls, timeoutMs, maxToolResultSize, maxResultSize, maxRunsInProgress,
                maxRunsPerHour, maxJsonPathNodes, value);
    }

    /** @return the most values one JSONPath evaluation of a flow may return */
    public int maxJsonPathResults() {
        return maxJsonPathResults;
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
        // Left to their defaults unless set: a limit the harness never set is not said to pass
        // the engine's when code mode lowers it to the capabilities' management.jsonPath
        if (maxJsonPathNodes != McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES) {
            spec.setMaxJsonPathNodes(maxJsonPathNodes);
        }
        if (maxJsonPathResults != McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_RESULTS) {
            spec.setMaxJsonPathResults(maxJsonPathResults);
        }
        return spec;
    }

    /** A limit within the range the {@code codeMode} schema allows it. */
    private static int within(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max
                    + ", not " + value);
        }
        return value;
    }
}
