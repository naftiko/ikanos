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
package io.ikanos.toolsearch.lucene;

import org.junit.jupiter.api.TestInstance;

/**
 * The per-tool authorization of {@code call-tool}, on the Restlet MCP server (#838): the same
 * tests as on the default server, over real HTTP with OAuth 2.1 tokens. A token gets the same
 * decision, and the same {@code insufficient_scope} challenge, whether it calls a tool directly
 * or through {@code call-tool}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestletToolSearchAuthorizationIntegrationTest
        extends McpToolSearchAuthorizationIntegrationTest {

    @Override
    protected boolean onRestlet() {
        return true;
    }
}
