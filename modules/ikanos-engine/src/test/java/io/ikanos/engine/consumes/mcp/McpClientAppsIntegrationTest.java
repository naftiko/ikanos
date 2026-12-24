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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An MCP Apps view of an upstream MCP server, re-exposed: an Ikanos publisher serves a
 * {@code ui://} view with its CSP; an Ikanos consumer declares it as a consumed resource and
 * re-exposes it under its own {@code ui://} URI, which its tool's {@code ui.resourceUri} names.
 * The view's HTML and its {@code _meta.ui} pass through. Everything runs in-process on free
 * ports.
 */
class McpClientAppsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String VIEW = "<!doctype html><title>Forecast</title>";

    @TempDir
    Path views;

    private final HttpClient http = HttpClient.newHttpClient();
    private Capability publisher;
    private Capability consumer;
    private int publisherPort;
    private int consumerPort;
    private int nextId = 1;

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(2);
        publisherPort = ports[0];
        consumerPort = ports[1];
        Path forecast = views.resolve("forecast");
        Files.createDirectories(forecast);
        Files.writeString(forecast.resolve("index.html"), VIEW);
        publisher = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: weather
                      resources:
                        forecast-view:
                          uri: ui://weather/forecast
                          description: The forecast view
                          location: "%s"
                          mimeType: text/html;profile=mcp-app
                          ui:
                            csp:
                              resourceDomains: ["https://cdn.example.com"]
                            prefersBorder: true
                """.formatted(IKANOS, publisherPort, forecast.toUri()), IkanosSpec.class));
        publisher.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        publisher.stop();
        http.close();
    }

    private static String consumerYaml(int publisherPort, int consumerPort, String view) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: weather
                      endpoint: http://localhost:%d/
                      discovery: off
                      resources:
                        view:
                          uri: ui://weather/forecast/index.html
                      tools:
                        get-forecast:
                          description: The forecast of a city
                          hints: { readOnly: true }
                          inputParameters:
                            city: { type: string, description: The city }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: front-desk
                      resources:
                        forecast-view:
                          uri: ui://front-desk/forecast
                          description: The forecast view of the weather server
                          mimeType: text/html;profile=mcp-app
                %s
                      tools:
                        forecast:
                          description: The forecast of a city
                          hints: { readOnly: true }
                          inputParameters:
                            city: { type: string, description: The city, required: true }
                          call: weather.get-forecast
                          with:
                            city: "{{city}}"
                          ui:
                            resourceUri: ui://front-desk/forecast
                """.formatted(IKANOS, publisherPort, consumerPort, view);
    }

    private void startConsumer(String view) throws Exception {
        consumer = new Capability(YAML.readValue(
                consumerYaml(publisherPort, consumerPort, view), IkanosSpec.class));
        consumer.start();
    }

    /** Sends one 2026-07-28 request to the consumer, and returns its JSON-RPC answer. */
    private JsonNode send(String method, String name, ObjectNode params) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", method);
        body.set("params", params);
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + consumerPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        return JSON.readTree(http.send(request.build(), HttpResponse.BodyHandlers.ofString())
                .body());
    }

    @Test
    void readShouldPassTheUpstreamViewAndItsUiMetadataThrough() throws Exception {
        startConsumer("""
                          call: weather.view
                """);
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", "ui://front-desk/forecast");

        JsonNode read = send("resources/read", "ui://front-desk/forecast", params);

        JsonNode content = read.path("result").path("contents").path(0);
        assertEquals(VIEW, content.path("text").asString(), read.toString());
        assertEquals("ui://front-desk/forecast", content.path("uri").asString());
        assertEquals("text/html;profile=mcp-app", content.path("mimeType").asString());
        JsonNode ui = content.path("_meta").path("ui");
        assertEquals("https://cdn.example.com",
                ui.path("csp").path("resourceDomains").path(0).asString(), read.toString());
        assertTrue(ui.path("prefersBorder").asBoolean(), read.toString());
    }

    @Test
    void readShouldUseTheResourcesOwnUiMetadataOverTheUpstreams() throws Exception {
        startConsumer("""
                          call: weather.view
                          ui:
                            prefersBorder: false
                """);
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", "ui://front-desk/forecast");

        JsonNode read = send("resources/read", "ui://front-desk/forecast", params);

        JsonNode ui = read.path("result").path("contents").path(0).path("_meta").path("ui");
        assertEquals("false", ui.path("prefersBorder").asString(), read.toString());
        assertTrue(ui.path("csp").isMissingNode(), "The upstream's CSP is replaced: " + read);
    }

    @Test
    void toolsListShouldLinkTheToolToTheReExposedView() throws Exception {
        startConsumer("""
                          call: weather.view
                """);

        JsonNode listed = send("tools/list", null, JSON.createObjectNode());

        JsonNode tool = listed.path("result").path("tools").path(0);
        assertEquals("ui://front-desk/forecast",
                tool.path("_meta").path("ui").path("resourceUri").asString(), listed.toString());
    }

    @Test
    void loadShouldRefuseAUiViewThatMapsTheUpstreamsContents() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> startConsumer("""
                                  call: weather.view
                                  outputParameters:
                                    - type: string
                                      mapping: $.text
                        """));

        assertTrue(error.getMessage().contains("forecast-view"), error.getMessage());
    }

    @Test
    void loadShouldRefuseAUiTemplateThatCallsAConsumedResource() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> startConsumer("""
                          call: weather.view
                        forecast-city:
                          uri: ui://front-desk/forecast/{city}
                          description: The forecast view of one city
                          mimeType: text/html;profile=mcp-app
                          call: weather.view
                """));

        assertTrue(error.getMessage().contains("forecast-city"), error.getMessage());
    }

    @Test
    void loadShouldRefuseAUiViewWhoseConsumedResourceMapsItsContents() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> {
            consumer = new Capability(YAML.readValue(consumerYaml(publisherPort, consumerPort, """
                              call: weather.view
                    """).replace("""
                          uri: ui://weather/forecast/index.html
                """, """
                          uri: ui://weather/forecast/index.html
                          outputParameters:
                            text: { type: string, value: $.text }
                """), IkanosSpec.class));
            consumer.start();
        });

        assertTrue(error.getMessage().contains("forecast-view"), error.getMessage());
    }
}
