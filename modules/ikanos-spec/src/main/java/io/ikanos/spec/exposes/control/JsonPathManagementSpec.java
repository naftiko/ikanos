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
package io.ikanos.spec.exposes.control;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Limits on JSONPath evaluations ({@code mapping} of an output, {@code $.step.path} values, a
 * REST input's {@code value} over the request body, the JSONPaths a flow's {@code upload} reads
 * from its presign and verify answers), configured on the control adapter (#1462).
 *
 * <p>A mapping is evaluated over values upstreams or callers send: a deep scan ({@code ..}) or a filter
 * walks the whole document, however large. One evaluation may read at most {@code maxNodes}
 * nodes and return at most {@code maxResults} values; past either, the call fails. Flows that
 * agents submit through code mode ({@code run-flow}) run under the lower limits of the MCP
 * adapter's {@code codeMode}, never above these.</p>
 */
public class JsonPathManagementSpec {

    /** Default for {@link #getMaxNodes()}. */
    public static final int DEFAULT_MAX_NODES = 1_000_000;

    /** Default for {@link #getMaxResults()}. */
    public static final int DEFAULT_MAX_RESULTS = 100_000;

    @JsonProperty("maxNodes")
    private volatile int maxNodes = DEFAULT_MAX_NODES;

    @JsonProperty("maxResults")
    private volatile int maxResults = DEFAULT_MAX_RESULTS;

    /** @return the most nodes one evaluation may read */
    public int getMaxNodes() {
        return maxNodes;
    }

    public void setMaxNodes(int maxNodes) {
        this.maxNodes = maxNodes;
    }

    /** @return the most values one evaluation may return */
    public int getMaxResults() {
        return maxResults;
    }

    public void setMaxResults(int maxResults) {
        this.maxResults = maxResults;
    }
}
