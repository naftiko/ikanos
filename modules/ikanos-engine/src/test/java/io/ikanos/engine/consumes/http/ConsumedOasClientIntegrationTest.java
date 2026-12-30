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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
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
 * Integration test: a {@code consumes: type: oas} adapter is expanded from its local OpenAPI
 * document when the capability loads, and its operations are called as HTTP operations (#1417).
 */
public class ConsumedOasClientIntegrationTest {

    private static final ObjectMapper MAPPER = IkanosMappers.lenientJson();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String CONTRACT = """
            openapi: 3.0.3
            info: { title: Pet store, version: 1.0.0 }
            servers:
              - url: https://api.example.com/v1
            paths:
              /pets:
                parameters:
                  - { name: X-Api-Version, in: header, schema: { type: string } }
                get:
                  operationId: listPets
                  parameters:
                    - { name: status, in: query, schema: { type: string } }
                    - { name: limit, in: query, schema: { type: integer } }
                  responses: { '200': { description: ok } }
                post:
                  operationId: createPet
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [name]
                          properties:
                            name: { type: string }
                            owner:
                              type: object
                              properties:
                                email: { type: string }
                  responses: { '201': { description: created } }
              /invoices:
                put:
                  operationId: updateInvoice
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [invoice]
                          properties:
                            invoice:
                              type: object
                              properties:
                                payment_status: { type: string }
                                note: { type: string }
                  responses: { '200': { description: ok } }
              /pets/{petId}:
                get:
                  operationId: getPetById
                  parameters:
                    - { name: petId, in: path, required: true, schema: { type: integer } }
                  responses: { '200': { description: ok } }
            """;

    /** One request the upstream received. */
    record Received(String method, String path, String query, String apiVersion, String body,
            String traceId, String contentType) {
    }

    @TempDir
    Path dir;

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private Server upstream;
    private int port;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Server(Protocol.HTTP, "127.0.0.1", port);
        upstream.setNext(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String body = null;
                try {
                    body = request.getEntity() != null && request.getEntity().isAvailable()
                            ? request.getEntity().getText() : null;
                } catch (IOException e) {
                    body = "unreadable";
                }
                received.add(new Received(request.getMethod().getName(),
                        request.getResourceRef().getPath(),
                        request.getResourceRef().getQuery(),
                        request.getHeaders().getFirstValue("X-Api-Version", true), body,
                        request.getHeaders().getFirstValue("X-Trace-Id", true),
                        request.getEntity() != null && request.getEntity().getMediaType() != null
                                ? request.getEntity().getMediaType().getName() : null));
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity("{\"name\":\"Rex\"}", MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
        Files.writeString(dir.resolve("petstore.yaml"), CONTRACT);
    }

    @AfterEach
    void stopUpstream() throws Exception {
        upstream.stop();
    }

    @Test
    void toolCallShouldSendPathParameterFromContract() throws Exception {
        ObjectNode arguments = MAPPER.createObjectNode().put("pet-id", 7);

        JsonNode result = callTool("get-pet", arguments);

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals("GET /v1/pets/7", received.get(0).method() + " " + received.get(0).path());
    }

    @Test
    void toolCallShouldApplyLocalDefaultToRenamedQueryParameter() throws Exception {
        callTool("list-pets", MAPPER.createObjectNode().put("status", "sold"));

        assertEquals("status=sold&limit=50", received.get(0).query());
    }

    @Test
    void toolCallShouldSendFixedHeaderValue() throws Exception {
        callTool("list-pets", MAPPER.createObjectNode());

        assertEquals("2026-01", received.get(0).apiVersion());
    }

    @Test
    void toolCallShouldBuildJsonBodyWithDottedWireName() throws Exception {
        ObjectNode arguments = MAPPER.createObjectNode().put("name", "Rex")
                .put("owner-email", "ann@example.com");

        callTool("create-pet", arguments);

        assertEquals(MAPPER.readTree("{\"name\":\"Rex\",\"owner\":{\"email\":\"ann@example.com\"}}"),
                MAPPER.readTree(received.get(0).body()));
    }

    @Test
    void toolCallShouldWriteInputsInsideTheWrappingObjectOfTheBody() throws Exception {
        callTool(wrappedYaml(), "update-invoice",
                MAPPER.createObjectNode().put("payment_status", "succeeded"));

        assertEquals(MAPPER.readTree("{\"invoice\":{\"payment_status\":\"succeeded\"}}"),
                MAPPER.readTree(received.get(0).body()));
    }

    @Test
    void toolCallShouldSendRequiredWrappingObjectEmptyWhenNoFieldIsGiven() throws Exception {
        callTool(wrappedYaml(), "update-invoice", MAPPER.createObjectNode());

        assertEquals(MAPPER.readTree("{\"invoice\":{}}"), MAPPER.readTree(received.get(0).body()));
    }

    /** The capability, with an updateInvoice whose body wraps its fields, as Lago's (#1511). */
    private String wrappedYaml() {
        return capabilityYaml().replace("""
                        createPet:
                """, """
                        updateInvoice: {}
                        createPet:
                """) + """
                        update-invoice:
                          description: "Update an invoice"
                          call: petstore.updateInvoice
                          inputParameters:
                            payment_status: { type: string, description: "Payment status" }
                            note: { type: string, description: "Note" }
                """;
    }

    @Test
    void toolCallShouldFailBeforeSendingWhenRequiredInputIsMissing() throws Exception {
        JsonNode result = callTool("create-pet", MAPPER.createObjectNode());

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertTrue(result.toString().contains("Missing required input 'name'"),
                result.toString());
        assertEquals(List.of(), received);
    }

    @Test
    void capabilityShouldFailToLoadWhenOperationIdIsNotInContract() throws Exception {
        String yaml = capabilityYaml().replace("getPetById:", "getPet:");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(yaml));

        assertTrue(error.getMessage().contains("operationId 'getPet' is not in"),
                error.getMessage());
    }

    @Test
    void capabilityShouldNotSendUndeclaredOptionalInput() throws Exception {
        callTool("list-pets", MAPPER.createObjectNode());

        assertEquals("limit=50", received.get(0).query());
        assertNull(received.get(0).body());
    }

    @Test
    void toolCallShouldTakeRequiredInputFromAdapterEnvironment() throws Exception {
        Files.writeString(dir.resolve("petstore.yaml"), CONTRACT.replace(
                "- { name: status, in: query, schema: { type: string } }",
                "- { name: PATH, in: query, required: true, schema: { type: string } }"));
        String yaml = capabilityYaml().replace("spec: ./petstore.yaml\n", """
                spec: ./petstore.yaml
                      inputParameters:
                        PATH: { in: environment }
                """);

        JsonNode result = callTool(yaml, "list-pets", MAPPER.createObjectNode());

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertTrue(received.get(0).query().contains("PATH="), received.get(0).query());
    }

    @Test
    void toolCallShouldReachUpstreamThroughBoundRootFollowedByPath() throws Exception {
        Path env = dir.resolve("env.yaml");
        Files.writeString(env, "PETS_URL: \"http://127.0.0.1:" + port + "/\"\n");
        String yaml = capabilityYaml()
                .replace("baseUri: \"http://127.0.0.1:" + port + "/v1\"",
                        "baseUri: \"{{PETS_URL}}/v1\"")
                .replace("capability:\n  consumes:\n", """
                        capability:
                          binds:
                            - namespace: pets-env
                              location: "%s"
                              keys:
                                PETS_URL: PETS_URL
                          consumes:
                        """.formatted(env.toUri()));

        JsonNode result = callTool(yaml, "get-pet", MAPPER.createObjectNode().put("pet-id", 7));

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals("/v1/pets/7", received.get(0).path());
    }

    @Test
    void toolCallShouldSendInputsTheContractDoesNotDeclare() throws Exception {
        String yaml = capabilityYaml()
                .replace("              value: \"2026-01\"\n", "              value: \"2026-01\"\n"
                        + "            page: { in: query, default: 2 }\n"
                        + "            trace-id: { wireName: X-Trace-Id, in: header, value: t-1 }\n")
                .replace("              wireName: owner.email\n", "              wireName: owner.email\n"
                        + "            nickname: { wireName: owner.nickname, in: body }\n")
                .replace("owner-email: { type: string, description: \"Owner email\" }\n",
                        "owner-email: { type: string, description: \"Owner email\" }\n"
                        + "            nickname: { type: string, description: \"Nickname\" }\n");

        callTool(yaml, "list-pets", MAPPER.createObjectNode().put("status", "sold"));
        callTool(yaml, "create-pet", MAPPER.createObjectNode().put("name", "Rex")
                .put("owner-email", "ann@example.com").put("nickname", "Annie"));

        assertEquals("status=sold&limit=50&page=2", received.get(0).query());
        assertEquals("t-1", received.get(0).traceId());
        assertEquals(MAPPER.readTree("{\"name\":\"Rex\",\"owner\":{\"email\":"
                + "\"ann@example.com\",\"nickname\":\"Annie\"}}"),
                MAPPER.readTree(received.get(1).body()));
    }

    @Test
    void toolCallShouldSendShapedBodyInPlaceOfContractBody() throws Exception {
        String yaml = capabilityYaml().replace("          inputParameters:\n"
                + "            owner-email:\n              wireName: owner.email\n",
                "          body:\n            type: json\n            data:\n"
                + "              pet: { name: \"{{name}}\", owner: \"{{owner-email}}\" }\n");

        JsonNode result = callTool(yaml, "create-pet", MAPPER.createObjectNode()
                .put("name", "Rex").put("owner-email", "ann@example.com"));

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals("POST /v1/pets", received.get(0).method() + " " + received.get(0).path());
        assertEquals(MAPPER.readTree("{\"pet\":{\"name\":\"Rex\",\"owner\":"
                + "\"ann@example.com\"}}"), MAPPER.readTree(received.get(0).body()));
        assertEquals("application/json", received.get(0).contentType());
    }

    @Test
    void toolCallShouldSendShapedTextBodyWithItsContentType() throws Exception {
        String yaml = capabilityYaml().replace("          inputParameters:\n"
                + "            owner-email:\n              wireName: owner.email\n",
                "          contentType: text/plain\n"
                + "          body: { type: text, data: \"Pet {{name}}\" }\n");

        JsonNode result = callTool(yaml, "create-pet", MAPPER.createObjectNode()
                .put("name", "Rex"));

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals("Pet Rex", received.get(0).body());
        assertEquals("text/plain", received.get(0).contentType());
    }

    private JsonNode callTool(String tool, ObjectNode arguments) throws Exception {
        return callTool(capabilityYaml(), tool, arguments);
    }

    private JsonNode callTool(String yaml, String tool, ObjectNode arguments) throws Exception {
        Capability capability = capability(yaml);
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.set("arguments", arguments);
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        return dispatcher.dispatch(request).responseBody().path("result");
    }

    private Capability capability(String yaml) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        return new Capability(spec, dir.toString());
    }

    private String capabilityYaml() {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: oas
                      namespace: petstore
                      baseUri: "http://127.0.0.1:%d/v1"
                      spec: ./petstore.yaml
                      operations:
                        getPetById: {}
                        list-pets:
                          operationId: listPets
                          inputParameters:
                            page-size:
                              wireName: limit
                              default: 50
                            api-version:
                              wireName: X-Api-Version
                              value: "2026-01"
                        createPet:
                          inputParameters:
                            owner-email:
                              wireName: owner.email
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: pets
                      tools:
                        get-pet:
                          description: "One pet"
                          call: petstore.getPetById
                          inputParameters:
                            pet-id: { type: integer, required: true, description: "Pet id" }
                          with:
                            petId: "{{pet-id}}"
                        list-pets:
                          description: "Pets by status"
                          call: petstore.list-pets
                          inputParameters:
                            status: { type: string, description: "Status" }
                        create-pet:
                          description: "Add a pet"
                          call: petstore.createPet
                          inputParameters:
                            name: { type: string, description: "Name" }
                            owner-email: { type: string, description: "Owner email" }
                """.formatted(IKANOS, port);
    }
}
