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
package io.ikanos.engine.consumes.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Durable execution never journals the credential of a consumed {@code oauth2} adapter (#260,
 * acceptance criterion 11): a flow that calls the API with the fetched token, and is journaled
 * in the {@code local} store when it asks a question, leaves neither the access token nor the
 * client secret nor the {@code Authorization} header in the store.
 */
class ConsumedOAuth2JournalIntegrationTest {

    private static final String SECRET = "journal-client-secret";
    private static final String TOKEN = "journal-access-token";
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String BOOK =
            "{\"name\":\"book-then-confirm\",\"arguments\":{\"voyageId\":\"VOY-2026-045\"}}";

    private final ObjectMapper json = IkanosMappers.json();
    private final AtomicInteger tokenRequests = new AtomicInteger();
    private final AtomicInteger bookings = new AtomicInteger();

    @TempDir
    Path directory;

    private Component upstream;
    private int port;
    private Capability capability;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/token", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        tokenRequests.incrementAndGet();
                        response.setEntity("{\"access_token\":\"" + TOKEN
                                + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String authorization =
                                request.getHeaders().getFirstValue("Authorization", true);
                        if (!("Bearer " + TOKEN).equals(authorization)) {
                            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            return;
                        }
                        response.setEntity("{\"slotId\":\"slot-" + bookings.incrementAndGet()
                                + "\"}", MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.getDurability().close();
        }
        upstream.stop();
    }

    private Capability load(Path store) throws Exception {
        Path secrets = directory.resolve("secrets.yaml");
        Files.writeString(secrets, "client-id: \"journal-client\"\nclient-secret: \"" + SECRET
                + "\"\n");
        String yaml = """
                ikanos: "%s"
                capability:
                  binds:
                  - namespace: "secrets"
                    location: "%s"
                    keys:
                      CLIENT_ID: "client-id"
                      CLIENT_SECRET: "client-secret"
                  consumes:
                  - type: http
                    namespace: port
                    baseUri: "http://localhost:%d"
                    authentication:
                      type: oauth2
                      grant: clientCredentials
                      tokenEndpoint: "http://localhost:%d/token"
                      clientId: "{{CLIENT_ID}}"
                      clientAuthentication: clientSecretPost
                      clientSecret: "{{CLIENT_SECRET}}"
                    resources:
                      slots:
                        path: /slots
                        operations:
                          book-slot:
                            method: POST
                  aggregates:
                  - namespace: departure
                    flows:
                      book-then-confirm:
                        description: Book a slot, then ask the duty officer to confirm.
                        inputParameters:
                          voyageId:
                            type: string
                            description: Voyage to book
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: confirm
                            type: elicit
                            message: Keep the booked slot?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the duty officer keeps it
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: shipyard-ops
                    description: Shipyard operations.
                    tools:
                      book-then-confirm:
                        description: Book a slot, then confirm it.
                        ref: departure.book-then-confirm
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: local
                      store:
                        path: "%s"
                      sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), port, port,
                store.toString().replace('\\', '/'), SEALING_KEY);
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private ObjectNode send(McpServerAdapter adapter, String method, String paramsJson)
            throws Exception {
        ObjectNode request = json.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        ObjectNode params = (ObjectNode) json.readTree(paramsJson);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    @Test
    void theStoreShouldHoldNeitherTheTokenNorTheSecretNorTheAuthorizationHeader()
            throws Exception {
        Path store = directory.resolve("durable");
        capability = load(store);
        McpServerAdapter adapter = null;
        for (ServerAdapter candidate : capability.getServerAdapters()) {
            if (candidate instanceof McpServerAdapter mcp) {
                adapter = mcp;
            }
        }

        JsonNode asked = send(adapter, "tools/call", BOOK).path("result");
        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals(1, bookings.get(), "The call made with the token ran before the question");
        assertEquals(1, tokenRequests.get());
        capability.getDurability().close();

        StringBuilder journal = new StringBuilder();
        // The store path may name a directory or the prefix of its files: read every file the
        // run left beside it, bar the secrets file the binds read
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(file -> !file.getFileName().toString().equals("secrets.yaml"))
                    .toList()) {
                journal.append(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
            }
        }
        // The scan reads the store, whose payloads the declared sealingKey seals (#1506): the
        // result of the call that ran with the token is journaled, but not in plain text
        assertTrue(journal.length() > 0, "The scan should read the store");
        assertFalse(journal.toString().contains("slot-1"),
                "The journaled result of the call is sealed under the declared sealingKey");
        assertFalse(journal.toString().contains(TOKEN), "The access token is never journaled");
        assertFalse(journal.toString().contains(SECRET), "The client secret is never journaled");
        // The header value is "Bearer <token>": no bearer credential, and no header line either
        assertFalse(journal.toString().toLowerCase().contains("bearer "),
                "The Authorization header is never journaled");
        assertFalse(journal.toString().toLowerCase().contains("authorization:"),
                "The Authorization header is never journaled");
        assertFalse(asked.toString().contains(TOKEN), "Nor does the state handed to the client");
    }
}
