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
package io.ikanos.approval;

import java.util.Collection;
import java.util.List;

/**
 * The text approval gates return to the model or throw at startup, shared so that a denied tool
 * reads the same whichever framework runs it.
 */
public final class ToolApprovalMessages {

    /** Starts the tool result a model receives when a call is denied. */
    public static final String DENIED_PREFIX = "Denied: ";

    /** The reason given when a reviewer denies a call without saying why. */
    public static final String NO_REASON = "the tool call was not approved";

    /** The reason given for every call to a gated tool when destructive tools are disabled. */
    public static final String DENY_DESTRUCTIVE_REASON =
            "destructive tools are disabled in this deployment";

    private ToolApprovalMessages() {
    }

    /**
     * The tool result a model receives for a denied call, so it can explain or try another path.
     *
     * @param reason why the call was denied; {@code null} or blank for no reason
     * @return {@code "Denied: <reason>"}, with {@link #NO_REASON} when no reason is given
     */
    public static String denied(String reason) {
        return DENIED_PREFIX + (reason == null || reason.isBlank() ? NO_REASON : reason);
    }

    /**
     * The startup error of a gate that must review some tools but was given no reviewer.
     *
     * @param toolNames the names of the tools that need approval, as shown to the model
     * @return the message naming those tools and the MCP rule that gates them
     */
    public static String missingHandler(Collection<String> toolNames) {
        return "No tool approval handler for tools that may be destructive: " + List.copyOf(toolNames)
                + ". MCP treats a tool as destructive unless it is annotated readOnlyHint=true or "
                + "destructiveHint=false.";
    }
}
