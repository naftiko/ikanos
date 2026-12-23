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
package io.ikanos.spec.exposes.mcp;

import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.exposes.AuthorizationSpec;

/**
 * Declarative code mode of an MCP adapter (experimental): the three meta-tools, who may use
 * them and the limits of every run. Absent fields keep their schema default, read through the
 * {@code ...OrDefault} accessors.
 */
public class McpCodeModeSpec {

    public static final String MODE_OFF = "off";
    public static final String MODE_CODE = "code";
    public static final String MODE_HYBRID = "hybrid";
    public static final String DEFAULT_SEARCH_TOOL_NAME = "search-tools";
    public static final String DEFAULT_SCHEMA_TOOL_NAME = "get-schema";
    public static final String DEFAULT_RUN_TOOL_NAME = "run-flow";
    public static final int DEFAULT_MAX_FLOW_SIZE = 16384;
    public static final int DEFAULT_MAX_STEPS = 50;
    public static final int DEFAULT_MAX_DEPTH = 4;
    public static final int DEFAULT_MAX_PARALLEL_TRACKS = 4;
    public static final int DEFAULT_MAX_LOOP_ITEMS = 100;
    public static final int DEFAULT_MAX_TOOL_CALLS = 50;
    public static final int DEFAULT_TIMEOUT_MS = 60000;
    public static final int DEFAULT_MAX_TOOL_RESULT_SIZE = 262144;
    public static final int DEFAULT_MAX_RESULT_SIZE = 1048576;
    public static final int DEFAULT_MAX_RUNS_IN_PROGRESS = 4;
    public static final int DEFAULT_MAX_RUNS_PER_HOUR = 600;

    /**
     * Default of {@code maxJsonPathNodes}: a tenth of the engine's default
     * ({@code management.jsonPath.maxNodes}), as a submitted flow reads results it was written
     * for, not whole upstream documents.
     */
    public static final int DEFAULT_MAX_JSON_PATH_NODES = 100_000;

    /** Default of {@code maxJsonPathResults}: a tenth of the engine's default. */
    public static final int DEFAULT_MAX_JSON_PATH_RESULTS = 10_000;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String mode;

    private final AtomicReference<AuthorizationSpec> authorization = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String searchToolName;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String schemaToolName;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String runToolName;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxFlowSize;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxSteps;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxDepth;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxParallelTracks;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxLoopItems;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxToolCalls;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer timeoutMs;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxToolResultSize;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxResultSize;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxRunsInProgress;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxRunsPerHour;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxJsonPathNodes;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxJsonPathResults;

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    /** @return the mode, {@link #MODE_OFF} when omitted */
    public String modeOrDefault() {
        return mode != null ? mode : MODE_OFF;
    }

    /** @return whether the mode is {@code code} or {@code hybrid} */
    @JsonIgnore
    public boolean isOn() {
        return MODE_CODE.equals(mode) || MODE_HYBRID.equals(mode);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthorizationSpec getAuthorization() {
        return authorization.get();
    }

    public void setAuthorization(AuthorizationSpec authorization) {
        this.authorization.set(authorization);
    }

    public String getSearchToolName() {
        return searchToolName;
    }

    public void setSearchToolName(String searchToolName) {
        this.searchToolName = searchToolName;
    }

    public String searchToolNameOrDefault() {
        return searchToolName != null ? searchToolName : DEFAULT_SEARCH_TOOL_NAME;
    }

    public String getSchemaToolName() {
        return schemaToolName;
    }

    public void setSchemaToolName(String schemaToolName) {
        this.schemaToolName = schemaToolName;
    }

    public String schemaToolNameOrDefault() {
        return schemaToolName != null ? schemaToolName : DEFAULT_SCHEMA_TOOL_NAME;
    }

    public String getRunToolName() {
        return runToolName;
    }

    public void setRunToolName(String runToolName) {
        this.runToolName = runToolName;
    }

    public String runToolNameOrDefault() {
        return runToolName != null ? runToolName : DEFAULT_RUN_TOOL_NAME;
    }

    public Integer getMaxFlowSize() {
        return maxFlowSize;
    }

    public void setMaxFlowSize(Integer maxFlowSize) {
        this.maxFlowSize = maxFlowSize;
    }

    /** @return {@code maxFlowSize}, or its default */
    public int maxFlowSizeOrDefault() {
        return maxFlowSize != null ? maxFlowSize : DEFAULT_MAX_FLOW_SIZE;
    }

    public Integer getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(Integer maxSteps) {
        this.maxSteps = maxSteps;
    }

    /** @return {@code maxSteps}, or its default */
    public int maxStepsOrDefault() {
        return maxSteps != null ? maxSteps : DEFAULT_MAX_STEPS;
    }

    public Integer getMaxDepth() {
        return maxDepth;
    }

    public void setMaxDepth(Integer maxDepth) {
        this.maxDepth = maxDepth;
    }

    /** @return {@code maxDepth}, or its default */
    public int maxDepthOrDefault() {
        return maxDepth != null ? maxDepth : DEFAULT_MAX_DEPTH;
    }

    public Integer getMaxParallelTracks() {
        return maxParallelTracks;
    }

    public void setMaxParallelTracks(Integer maxParallelTracks) {
        this.maxParallelTracks = maxParallelTracks;
    }

    /** @return {@code maxParallelTracks}, or its default */
    public int maxParallelTracksOrDefault() {
        return maxParallelTracks != null ? maxParallelTracks : DEFAULT_MAX_PARALLEL_TRACKS;
    }

    public Integer getMaxLoopItems() {
        return maxLoopItems;
    }

    public void setMaxLoopItems(Integer maxLoopItems) {
        this.maxLoopItems = maxLoopItems;
    }

    /** @return {@code maxLoopItems}, or its default */
    public int maxLoopItemsOrDefault() {
        return maxLoopItems != null ? maxLoopItems : DEFAULT_MAX_LOOP_ITEMS;
    }

    public Integer getMaxToolCalls() {
        return maxToolCalls;
    }

    public void setMaxToolCalls(Integer maxToolCalls) {
        this.maxToolCalls = maxToolCalls;
    }

    /** @return {@code maxToolCalls}, or its default */
    public int maxToolCallsOrDefault() {
        return maxToolCalls != null ? maxToolCalls : DEFAULT_MAX_TOOL_CALLS;
    }

    public Integer getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(Integer timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /** @return {@code timeoutMs}, or its default */
    public int timeoutMsOrDefault() {
        return timeoutMs != null ? timeoutMs : DEFAULT_TIMEOUT_MS;
    }

    public Integer getMaxToolResultSize() {
        return maxToolResultSize;
    }

    public void setMaxToolResultSize(Integer maxToolResultSize) {
        this.maxToolResultSize = maxToolResultSize;
    }

    /** @return {@code maxToolResultSize}, or its default */
    public int maxToolResultSizeOrDefault() {
        return maxToolResultSize != null ? maxToolResultSize : DEFAULT_MAX_TOOL_RESULT_SIZE;
    }

    public Integer getMaxResultSize() {
        return maxResultSize;
    }

    public void setMaxResultSize(Integer maxResultSize) {
        this.maxResultSize = maxResultSize;
    }

    /** @return {@code maxResultSize}, or its default */
    public int maxResultSizeOrDefault() {
        return maxResultSize != null ? maxResultSize : DEFAULT_MAX_RESULT_SIZE;
    }

    public Integer getMaxRunsInProgress() {
        return maxRunsInProgress;
    }

    public void setMaxRunsInProgress(Integer maxRunsInProgress) {
        this.maxRunsInProgress = maxRunsInProgress;
    }

    /** @return {@code maxRunsInProgress}, or its default */
    public int maxRunsInProgressOrDefault() {
        return maxRunsInProgress != null ? maxRunsInProgress : DEFAULT_MAX_RUNS_IN_PROGRESS;
    }

    public Integer getMaxRunsPerHour() {
        return maxRunsPerHour;
    }

    public void setMaxRunsPerHour(Integer maxRunsPerHour) {
        this.maxRunsPerHour = maxRunsPerHour;
    }

    /** @return {@code maxRunsPerHour}, or its default */
    public int maxRunsPerHourOrDefault() {
        return maxRunsPerHour != null ? maxRunsPerHour : DEFAULT_MAX_RUNS_PER_HOUR;
    }

    public Integer getMaxJsonPathNodes() {
        return maxJsonPathNodes;
    }

    public void setMaxJsonPathNodes(Integer maxJsonPathNodes) {
        this.maxJsonPathNodes = maxJsonPathNodes;
    }

    /**
     * @return {@code maxJsonPathNodes}, or its default: the most nodes one JSONPath evaluation
     *         of a submitted flow may read, never more than the engine allows
     */
    public int maxJsonPathNodesOrDefault() {
        return maxJsonPathNodes != null ? maxJsonPathNodes : DEFAULT_MAX_JSON_PATH_NODES;
    }

    public Integer getMaxJsonPathResults() {
        return maxJsonPathResults;
    }

    public void setMaxJsonPathResults(Integer maxJsonPathResults) {
        this.maxJsonPathResults = maxJsonPathResults;
    }

    /**
     * @return {@code maxJsonPathResults}, or its default: the most values one JSONPath
     *         evaluation of a submitted flow may return, never more than the engine allows
     */
    public int maxJsonPathResultsOrDefault() {
        return maxJsonPathResults != null ? maxJsonPathResults : DEFAULT_MAX_JSON_PATH_RESULTS;
    }
}
