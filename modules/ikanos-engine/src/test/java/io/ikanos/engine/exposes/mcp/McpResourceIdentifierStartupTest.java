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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * An MCP adapter's {@code authentication.resource} must be its endpoint or a parent of it, or
 * clients that follow MCP authorization bind their tokens to another audience (#1153).
 */
class McpResourceIdentifierStartupTest {

    @Test
    void startingAnAdapterWithAMisboundResourceShouldLogTheWarning() throws Exception {
        String warning = startupWarningOf("https://mcp.example.org/api");

        assertNotNull(warning, "The adapter warns when it starts");
        assertTrue(warning.contains("authentication.resource")
                && warning.contains("Invalid audience"), warning);
        assertNull(startupWarningOf("https://mcp.example.org"),
                "A resource that is a parent of the endpoint is not warned about");
    }

    /** The warning the one MCP adapter of a capability logged while the capability loaded. */
    private static String startupWarningOf(String resource) throws Exception {
        for (io.ikanos.engine.exposes.ServerAdapter server
                : new Capability(TestUtils.parseYaml(yamlWithResource(resource)))
                        .getServerAdapters()) {
            if (server instanceof McpServerAdapter mcp) {
                return mcp.startupWarning();
            }
        }
        throw new AssertionError("No MCP adapter");
    }

    private static String yamlWithResource(String resource) {
        return """
                ikanos: "%s"
                info:
                  title: Resource identifier
                  description: One OAuth2 MCP adapter
                capability:
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 9203
                    path: /mcp
                    namespace: startup
                    authentication:
                      type: oauth2
                      authorizationServerUri: https://idp.example.org
                      resource: %s
                    tools:
                      ping:
                        description: Ping.
                        outputParameters:
                        - type: string
                          value: ok
                """.formatted(VersionHelper.getSchemaVersion(), resource);
    }
}
