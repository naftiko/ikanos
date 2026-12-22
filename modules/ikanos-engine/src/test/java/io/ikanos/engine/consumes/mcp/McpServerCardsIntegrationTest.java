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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.utils.TestUtils;

/**
 * Server cards ({@code discovery.card}) read when a consumed MCP adapter is built, from a stub
 * that serves them on the loopback interface: the endpoint they give, and the ones refused.
 */
class McpServerCardsIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.yaml();

    private Component server;
    private int port;
    private volatile Status status = Status.SUCCESS_OK;
    private volatile String card;

    @BeforeEach
    void startServer() throws Exception {
        port = TestUtils.freePorts(1)[0];
        server = new Component();
        server.getServers().add(Protocol.HTTP, port);
        server.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                response.setStatus(status);
                if (card != null) {
                    response.setEntity(new StringRepresentation(card,
                            MediaType.APPLICATION_JSON));
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        server.stop();
    }

    private McpClientAdapter adapter(String authentication) throws Exception {
        return new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: carded
                discovery:
                  mode: "off"
                  card: http://localhost:%d/.well-known/mcp/server-card.json
                %s
                tools:
                  t: { description: T }
                """.formatted(port, authentication), ClientSpec.class));
    }

    private String remote(String url) {
        return """
                {"remotes":[{"type":"streamable-http","url":"%s",\
                "supportedProtocolVersions":["2025-11-25"]}]}""".formatted(url);
    }

    @Test
    void constructorShouldTakeTheEndpointAndEraOfTheCard() throws Exception {
        card = remote("http://localhost:" + port + "/mcp");

        McpClientAdapter adapter = adapter("");
        try {
            assertEquals("http://localhost:" + port + "/mcp", adapter.getEndpoint());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void constructorShouldStopTheClientOnceTheCardIsReadAndStartShouldStartItAgain()
            throws Exception {
        card = remote("http://localhost:" + port + "/mcp");
        Client client = new Client(Protocol.HTTP);

        McpClientAdapter adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: carded
                discovery:
                  mode: "off"
                  card: http://localhost:%d/.well-known/mcp/server-card.json
                tools:
                  t: { description: T }
                """.formatted(port), ClientSpec.class), client);
        try {
            // A capability rejected later in its load never stops its adapters
            assertTrue(client.isStopped(), "the client should be stopped once the card is read");
            adapter.start();
            assertFalse(client.isStopped(), "start() should start the client again");
        } finally {
            adapter.stop();
        }
    }

    @Test
    void constructorShouldRefuseACardEndpointOfAnotherOriginWhenACredentialIsDeclared() {
        card = remote("https://elsewhere.example.com/mcp");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter("authentication: { type: bearer, token: secret }"));

        assertTrue(error.getMessage().contains("another origin"), error.getMessage());
    }

    @Test
    void constructorShouldFailWhenTheCardIsNotServed() {
        status = Status.CLIENT_ERROR_NOT_FOUND;

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> adapter(""));

        assertTrue(error.getMessage().contains("cannot read its server card"),
                error.getMessage());
    }

    @Test
    void constructorShouldRefuseACardLargerThanTheLimit() {
        card = "{\"pad\":\"" + "x".repeat(McpServerCards.MAX_CARD_BYTES) + "\"}";

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> adapter(""));

        assertTrue(error.getMessage().contains("larger than"), error.getMessage());
    }
}
