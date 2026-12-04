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
package io.ikanos.tutorial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

import io.ikanos.spec.IkanosSpec;

/**
 * End-to-end integration test for {@code step-12-shipyard-manifest-view.yml} from an MCP client
 * perspective.
 *
 * <p>Step 12 links the voyage manifest tool to an MCP Apps view ({@code ui://}) and adds an
 * app-only tool the view calls. A client that renders views lists both; any other
 * client's listing holds only the tool meant for the model.</p>
 */
public class Step12ShipyardManifestViewIntegrationTest
        extends AbstractShipyardMcpClientIntegrationTest {

    private static final String CAPABILITY_FILE =
            "src/test/resources/tutorial/step-12-shipyard-manifest-view.yml";
    private static final String SECRETS_FILE =
            "src/test/resources/tutorial/shared/secrets.yaml";
    private static final String VIEW_URI = "ui://shipyard/manifest/index.html";

    /** The per-request capabilities of a host that renders MCP Apps views. */
    private static final String UI_CLIENT = """
            "_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{
              "io.modelcontextprotocol/ui":{"mimeTypes":["text/html;profile=mcp-app"]}}}}""";

    @BeforeEach
    public void startServer() throws Exception {
        IkanosSpec spec = loadSpec(CAPABILITY_FILE);
        useMcpServerToken(SECRETS_FILE);
        startServerFromSpec(spec);
    }

    @Test
    public void toolsListShouldOnlyListTheManifestToolToAClientThatRendersNoViews()
            throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode tools = callToolsList(http);

            assertEquals(1, tools.size(), "Only the model's tool is listed: " + tools);
            assertEquals("get-voyage-manifest", tools.get(0).path("name").asString());
            assertEquals(VIEW_URI,
                    tools.get(0).path("_meta").path("ui").path("resourceUri").asString());
        }
    }

    @Test
    public void toolsListShouldListTheAppOnlyToolToAClientThatRendersViews() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode tools = json.readTree(http.send(buildPost("""
                    {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{%s}}
                    """.formatted(UI_CLIENT)), string()).body()).path("result").path("tools");

            assertEquals(2, tools.size(), "Both tools are listed: " + tools);
            assertEquals("get-ship-details", tools.get(1).path("name").asString());
            assertEquals("app", tools.get(1).path("_meta").path("ui").path("visibility").get(0)
                    .asString());
        }
    }

    @Test
    public void resourcesReadShouldServeTheViewAsAnMcpAppsPage() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode content = json.readTree(http.send(buildPost("""
                    {"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"%s"}}
                    """.formatted(VIEW_URI)), string()).body())
                    .path("result").path("contents").get(0);

            assertEquals("text/html;profile=mcp-app", content.path("mimeType").asString());
            assertTrue(content.path("text").asString().contains("ui/initialize"),
                    "The view initializes with its host");
        }
    }

    @Test
    public void getVoyageManifestShouldReturnTheShipImoTheViewOpens() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode manifest = callTool(http, """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call",
                     "params":{"name":"get-voyage-manifest","arguments":{"voyageId":"VOY-2026-042"}}}
                    """);

            assertFalse(manifest.path("ship").path("imo").asString("").isEmpty(),
                    "The manifest names the ship's IMO: " + manifest);
        }
    }

    @Test
    public void getShipDetailsShouldAnswerTheViewOfAClientThatRendersViews() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode ship = callTool(http, """
                    {"jsonrpc":"2.0","id":5,"method":"tools/call",
                     "params":{"name":"get-ship-details","arguments":{"imo":"IMO-9321483"},%s}}
                    """.formatted(UI_CLIENT));

            assertEquals("IMO-9321483", ship.path("imo").asString());
            assertTrue(ship.path("crew").isArray(), "The ship's crew is resolved: " + ship);
        }
    }

    @Test
    public void getShipDetailsShouldStayCallableByNameForAClientThatRendersNoViews()
            throws Exception {
        // The listing hides the app-only tool from such a client; tools/call stays unfiltered,
        // as the server cannot tell an app from another caller (SEP-1865 leaves that to hosts).
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode ship = callTool(http, """
                    {"jsonrpc":"2.0","id":6,"method":"tools/call",
                     "params":{"name":"get-ship-details","arguments":{"imo":"IMO-9321483"}}}
                    """);

            assertEquals("IMO-9321483", ship.path("imo").asString());
        }
    }
}
