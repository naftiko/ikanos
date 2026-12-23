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
package io.ikanos.engine.consumes.file;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.ByteArrayRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The file adapter end to end (#74): one capability exposes a CSV, an HTML page, an XML file and
 * a PDF from one directory through MCP tools and REST operations, once read with
 * {@code consumes: type: file} and once fetched with {@code consumes: type: http} from a server
 * that serves the same directory. Each pair of answers must be the same.
 */
class FileClientAdapterIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** Each file, with the format both adapters declare and the media type served. */
    private static final Map<String, String[]> FILES = Map.of(
            "users.csv", new String[] {"csv", "text/csv"},
            "products.html", new String[] {"html", "text/html"},
            "users.xml", new String[] {"xml", "application/xml"},
            "sheet.pdf", new String[] {"binary", "application/pdf"});

    private static final byte[] PDF = {'%', 'P', 'D', 'F', '-', '1', '.', '7', '\n', 0, 1,
            (byte) 0xE2, (byte) 0xE3, '\n', '%', '%', 'E', 'O', 'F'};

    @TempDir
    Path dir;

    private Server upstream;
    private Capability capability;
    private int restPort;

    @BeforeEach
    void setUp() throws Exception {
        copyFixture("schemas/sample-users.csv", "users.csv");
        copyFixture("schemas/sample-products.html", "products.html");
        copyFixture("schemas/sample-users.xml", "users.xml");
        Files.write(dir.resolve("sheet.pdf"), PDF);

        int upstreamPort = freePort();
        upstream = new Server(Protocol.HTTP, "127.0.0.1", upstreamPort);
        upstream.setNext(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String name = request.getResourceRef().getLastSegment();
                String[] file = FILES.get(name);
                try {
                    response.setEntity(new ByteArrayRepresentation(
                            Files.readAllBytes(dir.resolve(name)), MediaType.valueOf(file[1])));
                    response.setStatus(Status.SUCCESS_OK);
                } catch (Exception e) {
                    response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            }
        });
        upstream.start();
        restPort = freePort();
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml(upstreamPort, restPort),
                IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        if (upstream != null) {
            upstream.stop();
        }
    }

    private void copyFixture(String resource, String name) throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            Files.write(dir.resolve(name), in.readAllBytes());
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Operation name of a file: {@code users-csv}. */
    private static String operation(String file) {
        return file.replace('.', '-');
    }

    private String yaml(int upstreamPort, int port) {
        StringBuilder httpResources = new StringBuilder();
        StringBuilder fileResources = new StringBuilder();
        StringBuilder tools = new StringBuilder();
        StringBuilder rest = new StringBuilder();
        for (Map.Entry<String, String[]> entry : FILES.entrySet()) {
            String file = entry.getKey();
            String op = operation(file);
            String format = entry.getValue()[0];
            httpResources.append("""
                    %s:
                      path: "/%s"
                      operations:
                        %s:
                          method: GET
                          outputRawFormat: %s
                    """.formatted(op, file, op, format));
            fileResources.append("""
                    %s:
                      path: "%s"
                      operations:
                        %s:
                          outputRawFormat: %s
                    """.formatted(op, file, op, format));
            for (String source : new String[] {"web", "disk"}) {
                tools.append("""
                        %s-%s:
                          description: "The %s file, from %s"
                          call: %s.%s
                        """.formatted(source, op, file, source, source, op));
                rest.append("""
                        %s-%s:
                          path: "/%s/%s"
                          description: "The %s file, from %s"
                          operations:
                            get-%s-%s:
                              method: GET
                              call: %s.%s
                        """.formatted(source, op, source, file, file, source, source, op,
                        source, op));
            }
        }
        return """
                ikanos: "%s"
                info:
                  title: File client integration
                  description: Serves the same files read from disk and fetched over HTTP.
                capability:
                  consumes:
                    - type: http
                      namespace: web
                      description: The files, served over HTTP.
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                %s
                    - type: file
                      namespace: disk
                      description: The files, read from the directory.
                      location: "%s"
                      resources:
                %s
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: files-mcp
                      tools:
                %s
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: files-rest
                      resources:
                %s
                """.formatted(IKANOS, upstreamPort, block(httpResources), dir.toUri(),
                block(fileResources), block(tools), port, block(rest));
    }

    /** A map nested under a key at column 6: its entries at column 8. */
    private static String block(StringBuilder entries) {
        return entries.toString().indent(8).stripTrailing();
    }

    private JsonNode callTool(String tool) {
        McpServerAdapter mcp = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.putObject("arguments");
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        return new ProtocolDispatcher(mcp).dispatch(request).responseBody().path("result");
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + restPort + path)).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    /** The media type of an answer, without its parameters. */
    private static String mediaType(HttpResponse<byte[]> response) {
        return response.headers().firstValue("Content-Type").orElse("").split(";")[0].trim();
    }

    @Test
    void capabilityShouldRegisterTheFileAdapterForTypeFile() {
        assertInstanceOf(FileClientAdapter.class, capability.getClientAdapters().get(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"users.csv", "products.html", "users.xml", "sheet.pdf"})
    void mcpToolShouldAnswerTheSameFromAFileAsOverHttp(String file) {
        JsonNode overHttp = callTool("web-" + operation(file));
        JsonNode fromFile = callTool("disk-" + operation(file));

        assertFalse(overHttp.path("isError").asBoolean(), overHttp.toString());
        assertEquals(withoutResourceUris(overHttp), withoutResourceUris(fromFile));
    }

    /**
     * A result without the {@code uri} of its embedded resources, which names the tool and a
     * random id: the only part of a binary answer that differs from one tool to another.
     */
    private static JsonNode withoutResourceUris(JsonNode result) {
        JsonNode copy = result.deepCopy();
        for (JsonNode content : copy.path("content")) {
            if (content.path("resource") instanceof ObjectNode resource) {
                resource.remove("uri");
            }
        }
        return copy;
    }

    @ParameterizedTest
    @ValueSource(strings = {"users.csv", "products.html", "users.xml", "sheet.pdf"})
    void restOperationShouldAnswerTheSameFromAFileAsOverHttp(String file) throws Exception {
        HttpResponse<byte[]> overHttp = get("/web/" + file);
        HttpResponse<byte[]> fromFile = get("/disk/" + file);

        assertEquals(200, overHttp.statusCode(), new String(overHttp.body()));
        assertEquals(200, fromFile.statusCode(), new String(fromFile.body()));
        // The file adapter names the charset it decoded the text with; the upstream named none
        assertEquals(mediaType(overHttp), mediaType(fromFile));
        assertArrayEquals(overHttp.body(), fromFile.body());
    }
}
