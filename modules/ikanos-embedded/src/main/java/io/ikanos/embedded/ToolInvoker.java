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

import java.util.Map;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Calls a tool of a capability in the current JVM. The catalog binds each tool to its MCP
 * adapter's tool handler; tests bind a stub.
 */
@FunctionalInterface
public interface ToolInvoker {

    /**
     * Calls a tool by the name its capability declares.
     *
     * @param toolName the tool's name in the capability, never a name mapped for a model
     * @param arguments the tool's arguments, never {@code null}
     * @return the MCP result of the call
     * @throws Exception any engine failure
     */
    McpSchema.CallToolResult invoke(String toolName, Map<String, Object> arguments)
            throws Exception;
}
