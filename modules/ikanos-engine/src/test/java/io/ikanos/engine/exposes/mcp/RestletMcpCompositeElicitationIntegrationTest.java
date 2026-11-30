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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.mcp.McpClientAdapter;

/**
 * The tests of {@link McpCompositeElicitationIntegrationTest} run on the Restlet MCP client
 * ({@code -Dikanos.mcp.client=restlet}, #1256): the same upstream, the same consumer, the same
 * assertions, so a difference between the two clients fails here.
 */
class RestletMcpCompositeElicitationIntegrationTest extends McpCompositeElicitationIntegrationTest {

    private String previous;

    @BeforeEach
    void selectTheRestletClient() {
        previous = System.getProperty(McpClientAdapter.CLIENT_PROPERTY);
        System.setProperty(McpClientAdapter.CLIENT_PROPERTY, McpClientAdapter.RESTLET_CLIENT);
    }

    /** Waiting on an upstream task is not served by the Restlet client yet: slice 3 of #1256. */
    @Override
    @Test
    @Disabled("Upstream tasks are not served by the Restlet MCP client yet (#1256, slice 3)")
    void cancellingATaskWaitingOnAnUpstreamQuestionShouldCancelTheUpstreamTask() {
        // Disabled, see above
    }

    @AfterEach
    void restoreTheClient() {
        if (previous == null) {
            System.clearProperty(McpClientAdapter.CLIENT_PROPERTY);
        } else {
            System.setProperty(McpClientAdapter.CLIENT_PROPERTY, previous);
        }
    }
}
