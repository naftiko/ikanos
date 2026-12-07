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
package io.ikanos.engine.exposes.mcp;

/**
 * Runs every {@link McpAnonymousAccessIntegrationTest} test on the Restlet MCP server
 * ({@link McpServerAdapter#SERVER_PROPERTY}, #838), so the anonymous access coverage survives the
 * removal of the default server.
 */
class McpAnonymousAccessRestletIntegrationTest extends McpAnonymousAccessIntegrationTest {

    @Override
    boolean onRestlet() {
        return true;
    }
}
