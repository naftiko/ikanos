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

import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The only way out of a submitted flow: a call of one exposed tool, through the same entry point
 * a direct call of that tool takes. The MCP server's invoker calls the adapter's tool handler, as
 * {@code tools/call} does; an embedded harness passes its own. An invoker holds no reference to
 * consumed operations or aggregate flows.
 */
@FunctionalInterface
public interface SubmittedFlowToolInvoker {

    /**
     * Calls one tool.
     *
     * @param toolName the tool, which the flow's validation found callable by the caller
     * @param arguments the tool's arguments, as the step's {@code with} resolved them
     * @return the tool result as {@code tools/call} returns it: {@code content},
     *         {@code structuredContent} and {@code isError}
     * @throws IllegalArgumentException when the tool refuses its arguments
     * @throws Exception when the call fails
     */
    JsonNode call(String toolName, Map<String, Object> arguments) throws Exception;
}
