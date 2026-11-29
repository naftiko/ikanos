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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Integration test: the MCP Java SDK client, which speaks the handshake-based revisions (up to
 * 2025-11-25), against an Ikanos MCP endpoint (#747). The server answers {@code initialize}
 * without a session and serves the client's later requests statelessly.
 */
class McpLegacySdkClientIntegrationTest {

    /** One server for the class: restarting it per test races for the port on a busy machine. */
    private static McpServerAdapter adapter;
    private static int port;
    private McpSyncClient client;

    @BeforeAll
    static void startServer() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(capability(port),
                IkanosSpec.class);
        for (ServerAdapter candidate : new Capability(spec).getServerAdapters()) {
            if (candidate instanceof McpServerAdapter mcp) {
                adapter = mcp;
            }
        }
        adapter.start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
    }

    /** A new client, and so a new handshake, per test: the server keeps nothing between them. */
    @BeforeEach
    void connect() {
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
                .builder("http://127.0.0.1:" + port).endpoint("/").build();
        client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(30)).build();
    }

    @AfterEach
    void disconnect() {
        if (client != null) {
            client.closeGracefully();
        }
    }

    @Test
    void initializeShouldNegotiateALegacyVersionAndTheDeclaredCapabilities() {
        McpSchema.InitializeResult result = client.initialize();

        assertThat(result.protocolVersion()).isEqualTo("2025-11-25");
        assertThat(result.serverInfo().name()).isEqualTo("crm-tools");
        assertThat(result.capabilities().tools()).isNotNull();
        assertThat(result.capabilities().resources()).isNotNull();
        assertThat(result.capabilities().prompts()).isNotNull();
    }

    @Test
    void listToolsShouldListTheDeclaredTools() {
        client.initialize();

        assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                .containsExactlyInAnyOrder("get-customer", "confirm");
    }

    @Test
    void callToolShouldReturnTheToolResult() {
        client.initialize();

        McpSchema.CallToolResult result = client.callTool(
                new McpSchema.CallToolRequest("get-customer", Map.of("customerId", "c-1")));

        assertThat(result.isError()).as("got %s", result).isNotEqualTo(Boolean.TRUE);
        assertThat(((McpSchema.TextContent) result.content().getFirst()).text())
                .contains("Ada");
    }

    @Test
    void readResourceShouldReadATemplatedResource() {
        client.initialize();

        McpSchema.ReadResourceResult result = client.readResource(
                new McpSchema.ReadResourceRequest("data://customers/c-1"));

        assertThat(((McpSchema.TextResourceContents) result.contents().getFirst()).text())
                .contains("c-1");
    }

    @Test
    void getPromptShouldRenderThePrompt() {
        client.initialize();

        McpSchema.GetPromptResult result = client.getPrompt(
                new McpSchema.GetPromptRequest("greet", Map.of("name", "Ada")));

        assertThat(((McpSchema.TextContent) result.messages().getFirst().content()).text())
                .isEqualTo("Say hello to Ada.");
    }

    @Test
    void callToolShouldNameTheMissingCapabilityForAToolThatAsksForInput() {
        client.initialize();

        // A legacy client's capabilities are not kept between requests, so it cannot be asked
        assertThatThrownBy(() -> client.callTool(new McpSchema.CallToolRequest("confirm",
                Map.of()))).hasMessageContaining("elicitation");
    }

    private static String capability(int port) {
        return """
                ikanos: "%s"
                info:
                  display: "Legacy SDK client"
                  description: "A capability served to an MCP client of the handshake era"
                capability:
                  consumes:
                    - type: fake
                      namespace: crm
                      operations:
                        get-customer:
                          outputParameters: []
                      responses:
                        get-customer: '{"id":"{{customerId}}","name":"Ada"}'
                  exposes:
                  - type: mcp
                    address: 127.0.0.1
                    port: %d
                    namespace: crm-tools
                    description: Customer tools.
                    tools:
                      get-customer:
                        description: Get one customer by id.
                        inputParameters:
                          customerId:
                            type: string
                            description: Customer id
                            required: true
                        call: crm.get-customer
                        with:
                          customerId: '{{customerId}}'
                      confirm:
                        description: Ask the user to confirm.
                        steps:
                          approve:
                            type: elicit
                            message: "Go ahead?"
                            fields:
                              confirm:
                                type: string
                                enum: [YES]
                                description: Choose YES to go ahead
                    resources:
                      customer:
                        uri: data://customers/{customerId}
                        description: One customer
                        mimeType: application/json
                        call: crm.get-customer
                        with:
                          customerId: '{{customerId}}'
                    prompts:
                      greet:
                        description: Greet someone
                        arguments:
                          name:
                            description: Who to greet
                            required: true
                        template:
                        - role: user
                          content: Say hello to {{name}}.
                """.formatted(VersionHelper.getSchemaVersion(), port);
    }
}
