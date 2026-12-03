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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Guards the bytes of {@code tools/list}, as the MCP endpoint answers it over HTTP. Clients cache
 * the prompt prefix that holds tool definitions, so any change in these bytes, between restarts,
 * after a refactor or after a Restlet upgrade, costs every client a cache miss.
 *
 * <p>Each fixture's {@code tools} array, cut from the response body as it came on the wire, is
 * compared byte for byte with a golden file under {@code src/test/resources/mcp/golden/}. When an
 * intended change alters the output, regenerate the files with
 * {@code -Dikanos.golden.update=true} and review the diff.</p>
 */
class ToolsListGoldenTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String CATALOG = "src/test/resources/mcp/mcp-tool-catalog-capability.yaml";
    private static final Path GOLDEN_DIR = Path.of("src/test/resources/mcp/golden");
    private static final Path VIEWS_DIR = Path.of("src/test/resources/mcp/views");
    private static final String TOOLS_KEY = "\"tools\":";

    @ParameterizedTest
    @ValueSource(strings = {
        CATALOG,
        "src/test/resources/mcp/mcp-capability.yaml",
        "src/test/resources/mcp/mcp-hints-capability.yaml",
        "src/test/resources/aggregates/aggregate-hints-override.yaml",
        "src/test/resources/mcp/mcp-output-schema-ui-capability.yaml"
    })
    void toolsListShouldMatchGoldenBytes(String fixture) throws Exception {
        String actual = toolsArrayJson(fixture);
        Path golden = GOLDEN_DIR.resolve(Path.of(fixture).getFileName().toString()
                .replaceAll("\\.ya?ml$", "") + ".tools.json");

        if (Boolean.getBoolean("ikanos.golden.update")) {
            Files.createDirectories(GOLDEN_DIR);
            Files.writeString(golden, actual + "\n", StandardCharsets.UTF_8);
        }

        assertEquals(Files.readString(golden, StandardCharsets.UTF_8).stripTrailing(), actual,
                "tools/list bytes changed for " + fixture);
    }

    @Test
    @DisplayName("Two engines built from the same capability answer tools/list with the same bytes")
    void toolsListShouldBeByteIdenticalAcrossEngineStarts() throws Exception {
        assertEquals(toolsArrayJson(CATALOG), toolsArrayJson(CATALOG));
    }

    @Test
    void toolsListShouldKeepAuthoredToolOrder() throws Exception {
        McpServerSpec serverSpec = (McpServerSpec) YAML.readValue(new File(CATALOG),
                IkanosSpec.class).getCapability().getExposes().getFirst();
        List<String> listed = new ArrayList<>();
        JSON.readTree(toolsArrayJson(CATALOG))
                .forEach(tool -> listed.add(tool.path("name").asString()));

        assertEquals(List.copyOf(serverSpec.getTools().keySet()), listed);
    }

    /**
     * The {@code tools} array of the endpoint's {@code tools/list}, as its bytes came on the wire:
     * parsing and writing it again would hide a change in key order or number format.
     */
    static String toolsArrayJson(String fixture) throws Exception {
        String body = toolsListBody(fixture);
        int start = body.indexOf(TOOLS_KEY);
        if (start < 0) {
            throw new IllegalStateException("No tools in the answer: " + body);
        }
        String fromArray = body.substring(start + TOOLS_KEY.length());
        String raw = fromArray.substring(0, valueEnd(fromArray));
        assertEquals(JSON.readTree(body).path("result").path("tools"), JSON.readTree(raw),
                "the cut must be the result's tools array: " + body);
        return raw;
    }

    /** The index just past the JSON array or object that starts the text. */
    private static int valueEnd(String text) {
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if ((c == ']' || c == '}') && --depth == 0) {
                return i + 1;
            }
        }
        throw new IllegalArgumentException("No complete JSON value: " + text);
    }

    /** The body of the endpoint's answer to {@code tools/list}, for a client that renders views. */
    private static String toolsListBody(String fixture) throws Exception {
        // MCP Apps views need an absolute file URI; tools/list never shows it, so the bytes hold.
        String yaml = Files.readString(Path.of(fixture), StandardCharsets.UTF_8)
                .replace("file:///@VIEWS_DIR@/", VIEWS_DIR.toAbsolutePath().toUri().toString());
        IkanosSpec spec = YAML.readValue(yaml, IkanosSpec.class);
        McpServerSpec serverSpec = spec.getCapability().getExposes().stream()
                .filter(McpServerSpec.class::isInstance).map(McpServerSpec.class::cast)
                .findFirst().orElseThrow();
        serverSpec.setAddress("127.0.0.1");
        serverSpec.setPort(freePort());
        McpServerAdapter adapter = (McpServerAdapter) new Capability(spec).getServerAdapters()
                .stream().filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
        adapter.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            // A client that renders MCP Apps views, so app-only tools are listed too (#922)
            String request = """
                    {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{
                      "io.modelcontextprotocol/protocolVersion":"%s",
                      "io.modelcontextprotocol/clientCapabilities":{"extensions":{
                        "io.modelcontextprotocol/ui":{"mimeTypes":["text/html;profile=mcp-app"]}}}}}}
                    """.formatted(ProtocolDispatcher.MCP_PROTOCOL_VERSION);
            HttpResponse<String> response = client.send(HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + serverSpec.getPort() + "/"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/list")
                    .POST(HttpRequest.BodyPublishers.ofString(request)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode(), response.body());
            return response.body();
        } finally {
            adapter.stop();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
