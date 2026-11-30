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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Ikanos-to-Ikanos composition tests of {@link McpClientAdapterIntegrationTest}, run on the
 * Restlet MCP client ({@code -Dikanos.mcp.client=restlet}, #1256): the same publisher, the same
 * consumer, the same assertions, so a difference between the two clients fails here.
 */
class RestletMcpClientAdapterIntegrationTest extends McpClientAdapterIntegrationTest {

    private String previous;

    @BeforeEach
    void selectTheRestletClient() {
        previous = System.getProperty(McpClientAdapter.CLIENT_PROPERTY);
        System.setProperty(McpClientAdapter.CLIENT_PROPERTY, McpClientAdapter.RESTLET_CLIENT);
    }

    /** The flag selects the Restlet transport, and without it the default one stays. */
    @Test
    void theFlagSelectsTheRestletTransport() throws Exception {
        assertInstanceOf(RestletUpstreamTransport.class, adapterOf().transport());
        System.clearProperty(McpClientAdapter.CLIENT_PROPERTY);
        assertInstanceOf(McpStreamableHttpTransport.class, adapterOf().transport());
    }

    private static McpClientAdapter adapterOf() throws Exception {
        io.ikanos.spec.consumes.mcp.McpClientSpec spec =
                new io.ikanos.spec.consumes.mcp.McpClientSpec();
        spec.setNamespace("upstream");
        spec.setEndpoint("http://localhost:1/mcp");
        return new McpClientAdapter(null, spec);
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
