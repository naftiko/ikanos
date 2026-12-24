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

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How a flow submitted through code mode may use one MCP tool: whether it may call it at all,
 * what the tool does with data (for the source-to-sink check) and whether a call needs the
 * caller's approval.
 */
public class McpToolCodeModeSpec {

    public static final String DATA_FLOW_SOURCE = "source";
    public static final String DATA_FLOW_SINK = "sink";
    public static final String DATA_FLOW_BOTH = "both";
    public static final String DATA_FLOW_NONE = "none";
    public static final String APPROVAL_AUTO = "auto";
    public static final String APPROVAL_ALWAYS = "always";
    public static final String APPROVAL_NEVER = "never";

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Boolean callable;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String dataFlow;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String approval;

    public Boolean getCallable() {
        return callable;
    }

    public void setCallable(Boolean callable) {
        this.callable = callable;
    }

    public String getDataFlow() {
        return dataFlow;
    }

    public void setDataFlow(String dataFlow) {
        this.dataFlow = dataFlow;
    }

    public String getApproval() {
        return approval;
    }

    public void setApproval(String approval) {
        this.approval = approval;
    }

    /** @return whether a tool with {@code spec} may be called from a submitted flow */
    public static boolean callable(McpToolCodeModeSpec spec) {
        return spec == null || spec.callable == null || spec.callable;
    }

    /** @return the tool's data flow, {@link #DATA_FLOW_BOTH} when it declares none */
    public static String dataFlow(McpToolCodeModeSpec spec) {
        return spec != null && spec.dataFlow != null ? spec.dataFlow : DATA_FLOW_BOTH;
    }

    /** @return the tool's approval rule, {@link #APPROVAL_AUTO} when it declares none */
    public static String approval(McpToolCodeModeSpec spec) {
        return spec != null && spec.approval != null ? spec.approval : APPROVAL_AUTO;
    }
}
