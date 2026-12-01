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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import io.github.microcks.testcontainers.MicrocksContainer;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import org.junit.jupiter.api.AfterEach;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ImportedConsumesHttpSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSkillSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.util.BindingSpec;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.utility.DockerImageName;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Shared infrastructure for Shipyard tutorial MCP client integration tests.
 *
 * <p>Each concrete subclass loads one tutorial YAML file, optionally mutates the spec
 * (e.g. bind location, baseUri), then calls {@link #startServerFromSpec(IkanosSpec)} to
 * start a Jetty-backed MCP server on an ephemeral localhost port. The full MCP Streamable
 * HTTP handshake helpers ({@code initialize}, {@code tools/list}, {@code tools/call}) and
 * all HTTP plumbing are provided here so concrete classes contain only their
 * scenario-specific tests and a {@code @BeforeEach startServer()}.</p>
 *
 * <p>The Microcks mock of the upstream APIs is started by the first tutorial class that runs
 * and reused by the next ones, on the fixed port 8080 that the tutorial capabilities target.
 * Tutorial classes must therefore not run in parallel.</p>
 */
abstract class AbstractShipyardMcpClientIntegrationTest {

    private static final String DEFAULT_TUTORIAL_SECRETS_FILE =
            "src/test/resources/tutorial/shared/secrets.yaml";
    private static final String SHARED_RELATIVE_PREFIX = "./shared/";
    private static final String SHARED_FILE_URI_PREFIX = "file:///./shared/";
    private static final Path TUTORIAL_SHARED_DIR =
            Paths.get("src", "test", "resources", "tutorial", "shared").toAbsolutePath().normalize();

    protected McpServerAdapter adapter;
    protected String serverUrl;
    protected final ObjectMapper json = IkanosMappers.lenientJson();
    protected String mcpServerToken;
    /**
     * One Microcks container shared by every tutorial test class of the JVM. It is never
     * closed explicitly: Testcontainers' Ryuk removes it when the JVM exits.
     */
    @SuppressWarnings("resource")
    private static final MicrocksContainer microcks = new MicrocksContainer(DockerImageName.parse(System.getProperty("microcks.image")))
            .withMainArtifacts("openapi/naftiko-shipyard-legacy-dockyard-api.yaml", "openapi/naftiko-shipyard-maritime-registry-api.yaml");

    @BeforeAll
    static void startMicrocksOnce() {
        if (!microcks.isRunning()) {
            microcks.setPortBindings(List.of("8080:8080"));
            microcks.start();
        }
    }

    @AfterEach
    public void stopServer() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
    }

    /**
     * Loads and deserializes a tutorial capability YAML file.
     */
    protected IkanosSpec loadSpec(String capabilityFile) throws Exception {
        File file = new File(capabilityFile);
        assertTrue(file.exists(), "Tutorial capability file must exist at " + capabilityFile);

        ObjectMapper yaml = IkanosMappers.lenientYaml();
        IkanosSpec spec = yaml.readValue(file, IkanosSpec.class);
        normalizeTutorialSharedLocations(spec);
        return spec;
    }

    protected void useMcpServerToken(String secretsFile) throws Exception {
        ObjectMapper yaml = IkanosMappers.lenientYaml();
        Map<?, ?> secrets = yaml.readValue(new File(secretsFile), Map.class);
        Object token = secrets.get("mcp-server-token");
        assertTrue(token instanceof String && !((String) token).isBlank(),
                "shared tutorial secrets must define a non-blank mcp-server-token");
        mcpServerToken = (String) token;
    }

    /**
     * Applies an ephemeral localhost port override, builds the {@link Capability}, starts the
     * {@link McpServerAdapter}, and sets {@link #serverUrl}.
     */
    protected void startServerFromSpec(IkanosSpec spec) throws Exception {
        disableMcpAuthentication(spec);

        int port = findFreePort();
        ServerSpec exposesSpec = spec.getCapability().getExposes().get(0);
        exposesSpec.setAddress("localhost");
        exposesSpec.setPort(port);

        Capability capability = new Capability(spec);
        adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        adapter.start();

        serverUrl = "http://localhost:" + port + "/";
        waitForServerReady();
    }

    /**
     * Like {@link #startServerFromSpec(IkanosSpec)} but keeps MCP authentication enabled.
     * Use this when the test explicitly exercises the authentication pipeline.
     */
    protected void startServerFromSpecWithAuth(IkanosSpec spec) throws Exception {
        int port = findFreePort();
        ServerSpec exposesSpec = spec.getCapability().getExposes().get(0);
        exposesSpec.setAddress("localhost");
        exposesSpec.setPort(port);

        Capability capability = new Capability(spec);
        adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        adapter.start();

        serverUrl = "http://localhost:" + port + "/";
        waitForServerReady();
    }

    protected void disableMcpAuthentication(IkanosSpec spec) {
        spec.getCapability().getExposes().stream()
                .filter(McpServerSpec.class::isInstance)
                .map(McpServerSpec.class::cast)
                .forEach(expose -> expose.setAuthentication(null));
    }

    /**
     * Sends {@code tools/list} and returns the {@code result.tools} array.
     */
    protected JsonNode callToolsList(HttpClient http) throws Exception {
        HttpResponse<String> response = http.send(
                buildPost("""
                        {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                        """),
                string());
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("result").path("tools");
    }

    /**
     * Sends {@code skills/list} and returns the {@code result.skills} array.
     */
    protected JsonNode callSkillsList(HttpClient http) throws Exception {
        HttpResponse<String> response = http.send(
                buildPost("""
                        {"jsonrpc":"2.0","id":5,"method":"skills/list","params":{}}
                        """),
                string());
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("result").path("skills");
    }

    /**
     * Sends {@code skills/get} for the given {@code SKILL.md} URI and returns
     * {@code result.skill}.
     */
    protected JsonNode callSkillsGet(HttpClient http, String skillUri) throws Exception {
        HttpResponse<String> response = http.send(
                buildPost("""
                        {"jsonrpc":"2.0","id":6,"method":"skills/get","params":{"uri":"%s"}}
                        """.formatted(skillUri)),
                string());
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("result").path("skill");
    }

    protected String callResourcesReadText(HttpClient http, String uri) throws Exception {
        HttpResponse<String> response = http.send(
                buildPost("""
                        {"jsonrpc":"2.0","id":7,"method":"resources/read","params":{"uri":"%s"}}
                        """.formatted(uri)),
                string());
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("result").path("contents").get(0)
                .path("text").asString();
    }

    /**
     * Sends {@code tools/call}, asserts {@code isError} is false, and returns the parsed
     * JSON payload from {@code result.content[0].text}.
     */
    protected JsonNode callTool(HttpClient http, String body) throws Exception {
        return doCallTool(http, body, true).orElseThrow();
    }

    protected Optional<JsonNode> callTool(HttpClient http, String body, boolean contentExpected) throws Exception {
        return doCallTool(http, body, contentExpected);
    }

    private Optional<JsonNode> doCallTool(HttpClient http, String body, boolean contentExpected) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(buildPost(body), string());
        assertEquals(200, response.statusCode());

        JsonNode envelope = json.readTree(response.body());
        JsonNode callResult = envelope.path("result");

        assertFalse(callResult.path("isError").asBoolean(false),
                "Tool must not return an error. Raw response: " + envelope.toPrettyString());

        JsonNode content = callResult.path("content");
        assertThat(content.isArray()).overridingErrorMessage(() -> "Expecting result.content to be an array").isTrue();
        assertThat(content.isEmpty()).overridingErrorMessage(() -> "Expecting result.content to be %s, actual content: %s".formatted(contentExpected ?
                "non-empty" : "empty", content.toPrettyString())).isEqualTo(!contentExpected);

        return contentExpected ? Optional.of(json.readTree(content.get(0).path("text").asString())) : Optional.empty();
    }

    protected HttpRequest buildPost(String body) {
        if (mcpServerToken == null) {
            File defaultSecretsFile = new File(DEFAULT_TUTORIAL_SECRETS_FILE);
            if (defaultSecretsFile.exists()) {
                try {
                    useMcpServerToken(DEFAULT_TUTORIAL_SECRETS_FILE);
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to load default tutorial MCP token", e);
                }
            }
        }

        String enrichedBody = withProtocolVersionMeta(body.strip());
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(serverUrl))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(enrichedBody));
        if (mcpServerToken != null) {
            builder.header("Authorization", "Bearer " + mcpServerToken);
        }

        try {
            JsonNode request = json.readTree(enrichedBody);
            String rpcMethod = request.path("method").asString("");
            if (!rpcMethod.isEmpty()) {
                builder.header("Mcp-Method", rpcMethod);
            }
            String toolOrPromptName = request.path("params").path("name").asString(null);
            String resourceUri = request.path("params").path("uri").asString(null);
            if (toolOrPromptName != null) {
                builder.header("Mcp-Name", toolOrPromptName);
            } else if (resourceUri != null) {
                builder.header("Mcp-Name", resourceUri);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse JSON-RPC request body for header injection", e);
        }

        return builder.build();
    }

    /**
     * Injects {@code params._meta["io.modelcontextprotocol/protocolVersion"]} into a raw
     * JSON-RPC request body, creating {@code params} if it is absent.
     */
    private String withProtocolVersionMeta(String requestJson) {
        try {
            tools.jackson.databind.node.ObjectNode request =
                    (tools.jackson.databind.node.ObjectNode) json.readTree(requestJson);
            tools.jackson.databind.node.ObjectNode params =
                    request.has("params") && request.get("params").isObject()
                            ? (tools.jackson.databind.node.ObjectNode) request.get("params")
                            : request.putObject("params");
            // Keep the _meta a test sets (e.g. clientCapabilities), and add the protocol version
            tools.jackson.databind.node.ObjectNode meta = params.has("_meta")
                    && params.get("_meta").isObject()
                            ? (tools.jackson.databind.node.ObjectNode) params.get("_meta")
                            : params.putObject("_meta");
            meta.putIfAbsent("io.modelcontextprotocol/clientCapabilities", meta.objectNode());
            meta.put("io.modelcontextprotocol/protocolVersion", ProtocolDispatcher.MCP_PROTOCOL_VERSION);
            if (!meta.has("io.modelcontextprotocol/clientCapabilities")) {
                meta.putObject("io.modelcontextprotocol/clientCapabilities");
            }
            return json.writeValueAsString(request);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to inject protocolVersion into request body", e);
        }
    }

    protected static HttpResponse.BodyHandler<String> string() {
        return HttpResponse.BodyHandlers.ofString();
    }

    protected static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * Polls the server until it accepts a TCP connection, retrying up to 50 times
     * with 100 ms between attempts (≈ 5 s ceiling). Guards against the race condition
     * where {@code adapter.start()} returns before Jetty is fully listening.
     */
    private void waitForServerReady() throws Exception {
        URI uri = URI.create(serverUrl);
        for (int i = 0; i < 50; i++) {
            try (var socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(uri.getHost(), uri.getPort()), 200);
                return; // server is accepting connections
            } catch (IOException ignored) {
                Thread.sleep(100);
            }
        }
        throw new AssertionError("Server did not become ready within 5 seconds at " + serverUrl);
    }

    private void normalizeTutorialSharedLocations(IkanosSpec spec) {
        if (spec.getCapability() == null) {
            return;
        }

        normalizeBindLocations(spec.getCapability().getBinds());
        normalizeConsumesImports(spec.getCapability().getConsumes());
        normalizeSkillLocations(spec.getCapability().getExposes());
        normalizeResourceLocations(spec.getCapability().getExposes());
    }

    private void normalizeResourceLocations(List<ServerSpec> exposes) {
        for (ServerSpec server : exposes) {
            if (!(server instanceof McpServerSpec mcp)) {
                continue;
            }
            for (McpServerResourceSpec resource : mcp.getResources().values()) {
                String location = resource.getLocation();
                if (location != null && location.startsWith(SHARED_FILE_URI_PREFIX)) {
                    resource.setLocation(resolveSharedPath(
                            location.substring(SHARED_FILE_URI_PREFIX.length())).toUri().toString());
                }
            }
        }
    }

    private void normalizeSkillLocations(List<ServerSpec> exposes) {
        for (ServerSpec server : exposes) {
            if (!(server instanceof McpServerSpec mcp)) {
                continue;
            }
            for (McpServerSkillSpec skill : mcp.getSkills().values()) {
                String location = skill.getLocation();
                if (location != null && location.startsWith(SHARED_FILE_URI_PREFIX)) {
                    skill.setLocation(resolveSharedPath(location.substring(SHARED_FILE_URI_PREFIX.length())).toUri().toString());
                }
            }
        }
    }

    private void normalizeBindLocations(List<BindingSpec> binds) {
        for (BindingSpec bind : binds) {
            String location = bind.getLocation();
            if (location != null && location.startsWith(SHARED_FILE_URI_PREFIX)) {
                bind.setLocation(resolveSharedPath(location.substring(SHARED_FILE_URI_PREFIX.length())).toUri().toString());
            }
        }
    }

    private void normalizeConsumesImports(List<ClientSpec> consumes) {
        for (ClientSpec client : consumes) {
            if (!(client instanceof ImportedConsumesHttpSpec importSpec)) {
                continue;
            }

            String from = importSpec.getFrom();
            if (from != null && from.startsWith(SHARED_RELATIVE_PREFIX)) {
                importSpec.setFrom(resolveSharedPath(from.substring(SHARED_RELATIVE_PREFIX.length())).toString());
            }
        }
    }

    private Path resolveSharedPath(String relativeLocation) {
        return TUTORIAL_SHARED_DIR.resolve(relativeLocation).normalize();
    }
}
