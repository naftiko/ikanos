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
package io.ikanos.toolsearch.lucene;

import static io.ikanos.toolsearch.lucene.McpTestServer.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The response cache ({@code cache.ttl}) behind the call meta-tool, over real HTTP with OAuth 2.1
 * tokens: a call through {@code call-tool} and the same direct call share one entry, and both are
 * authorized before a kept answer is served.
 *
 * <p>The upstream numbers its answers, so a cached one repeats a number. Each test calls as its
 * own subject, which has its own entries. {@code stock-level} requires the {@code nonce} claim
 * {@code "current"}: the cache key leaves that claim out, as it changes with each token, so two
 * tokens of one subject share an entry although only one of them may call the tool.</p>
 */
class McpToolSearchResponseCacheIntegrationTest {

    private static final AtomicInteger HITS = new AtomicInteger();
    /** The base64 data of the picture {@code stock-report} answers with. */
    private static final String PICTURE = "cGljdHVyZQ==";
    private static RSAKey signingKey;
    /** The authorization server, and at {@code /stock} the API the tool calls. */
    private static Server backend;
    private static String backendUrl;
    private static McpServerAdapter adapter;
    private static String baseUrl;

    @BeforeAll
    static void start() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("response-cache-key").generate();
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        int backendPort = freePort();
        backendUrl = "http://127.0.0.1:" + backendPort;
        String metadata = JSON.createObjectNode().put("issuer", backendUrl)
                .put("jwks_uri", backendUrl + "/jwks").toString();
        backend = new Server(Protocol.HTTP, "127.0.0.1", backendPort);
        backend.setNext(new Restlet() {

            @Override
            public void handle(Request request, Response response) {
                switch (request.getResourceRef().getPath()) {
                    case "/.well-known/oauth-authorization-server" ->
                        response.setEntity(metadata, MediaType.APPLICATION_JSON);
                    case "/jwks" -> response.setEntity(jwks, MediaType.APPLICATION_JSON);
                    case "/stock" -> response.setEntity("{\"n\":" + HITS.incrementAndGet() + "}",
                            MediaType.APPLICATION_JSON);
                    default -> response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            }
        });
        backend.start();

        int port = freePort();
        baseUrl = "http://127.0.0.1:" + port + "/";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Tool search response cache"
                  description: "call-tool in front of a cached tool"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "shop"
                      description: "A cached tool behind OAuth 2.1"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "%smcp"
                      toolSearch:
                        mode: "deferred"
                      tools:
                        stock-level:
                          description: "Stock level of an item"
                          hints:
                            readOnly: true
                          authorization:
                            claims:
                              nonce: ["current"]
                          inputParameters:
                            item:
                              type: "string"
                              description: "The item"
                          call: "stock.level"
                          cache:
                            ttl: "PT5M"
                        stock-report:
                          description: "Stock level of an item, with a picture"
                          hints:
                            readOnly: true
                          inputParameters:
                            item:
                              type: "string"
                              description: "The item"
                          call: "stock.level"
                          outputParameters:
                            - type: "object"
                              mapping: "$"
                              properties:
                                n:
                                  type: "number"
                                  mapping: "$.n"
                          content:
                            - image:
                                data: "%s"
                                mimeType: "image/png"
                          cache:
                            ttl: "PT5M"
                  consumes:
                    - type: "http"
                      namespace: "stock"
                      baseUri: "%s"
                      resources:
                        stock:
                          path: "/stock"
                          operations:
                            level:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), port, backendUrl, baseUrl,
                        PICTURE, backendUrl);
        adapter = McpTestServer.adapterOf(new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class)));
        adapter.start();
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (adapter != null) {
                adapter.stop();
            }
        } finally {
            backend.stop();
        }
    }

    @BeforeEach
    void resetHits() {
        HITS.set(0);
    }

    @Test
    void callToolShouldBeAnsweredFromTheCacheTheSecondTime() throws Exception {
        String token = token("ann", "current");

        assertEquals(1, answerOf(callThroughCallTool("bolt", token)));
        assertEquals(1, answerOf(callThroughCallTool("bolt", token)));
        assertEquals(1, HITS.get());
    }

    @Test
    void callToolShouldRunTheToolWhenTheArgumentsDiffer() throws Exception {
        String token = token("bob", "current");

        assertEquals(1, answerOf(callThroughCallTool("bolt", token)));
        assertEquals(2, answerOf(callThroughCallTool("nut", token)));
    }

    @Test
    void callToolShouldServeTheAnswerADirectCallKept() throws Exception {
        String token = token("cleo", "current");

        assertEquals(1, answerOf(callDirectly("bolt", token)));
        assertEquals(1, answerOf(callThroughCallTool("bolt", token)));
        assertEquals(1, HITS.get());
    }

    @Test
    void directCallShouldServeTheAnswerCallToolKept() throws Exception {
        String token = token("dan", "current");

        assertEquals(1, answerOf(callThroughCallTool("bolt", token)));
        assertEquals(1, answerOf(callDirectly("bolt", token)));
        assertEquals(1, HITS.get());
    }

    /**
     * {@code call-tool} moves the data of a picture out of the result it nests: the answer it
     * keeps for direct calls must still have it.
     */
    @Test
    void directCallShouldGetTheWholeAnswerWhenCallToolKeptIt() throws Exception {
        String token = token("fay", "current");
        ObjectNode arguments = JSON.createObjectNode().put("item", "bolt");

        JsonNode nested = resultOf(callThroughCallTool("stock-report", "bolt", token))
                .path("structuredContent").path("results").path(0).path("result");
        JsonNode shown = nested.path("content").path(0);
        assertEquals("image", shown.path("type").asString(""), nested.toString());
        assertFalse(shown.has("data"), nested.toString());

        JsonNode direct = resultOf(send("stock-report", arguments, token));
        assertEquals(1, HITS.get());
        assertEquals(1, direct.path("structuredContent").path("n").asInt(), direct.toString());
        assertEquals(PICTURE, direct.path("content").path(0).path("data").asString(""),
                direct.toString());
    }

    @Test
    void callToolShouldRefuseATokenNotAllowedToCallTheToolEvenWhenItsAnswerIsKept()
            throws Exception {
        assertEquals(1, answerOf(callThroughCallTool("bolt", token("eve", "current"))));
        // Same key: another nonce of the same subject is served that answer when it may call
        String refused = token("eve", "stale");

        HttpResponse<String> meta = callThroughCallTool("bolt", refused);
        HttpResponse<String> direct = callDirectly("bolt", refused);

        assertEquals(403, meta.statusCode(), meta.body());
        assertEquals(403, direct.statusCode(), direct.body());
    }

    /** The number the upstream gave the answer, read from a direct or a meta-tool result. */
    private static int answerOf(HttpResponse<String> response) {
        JsonNode result = resultOf(response);
        JsonNode nested = result.path("structuredContent").path("results").path(0).path("result");
        JsonNode called = nested.isMissingNode() ? result : nested;
        String text = called.path("content").path(0).path("text").asString("");
        assertTrue(text.startsWith("{\"n\":"), response.body());
        return JSON.readTree(text).path("n").asInt();
    }

    private static JsonNode resultOf(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("result");
    }

    private static HttpResponse<String> callDirectly(String item, String token) throws Exception {
        return send("stock-level", JSON.createObjectNode().put("item", item), token);
    }

    private static HttpResponse<String> callThroughCallTool(String item, String token)
            throws Exception {
        return callThroughCallTool("stock-level", item, token);
    }

    private static HttpResponse<String> callThroughCallTool(String tool, String item,
            String token) throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("calls").addObject().put("name", tool)
                .putObject("arguments").put("item", item);
        return send("call-tool", arguments, token);
    }

    private static HttpResponse<String> send(String name, ObjectNode arguments, String token)
            throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", "tools/call");
        ObjectNode params = body.putObject("params");
        params.put("name", name);
        params.set("arguments", arguments);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrl))
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", name)
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String token(String subject, String nonce) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject(subject).claim("nonce", nonce)
                        .issuer(backendUrl).audience(baseUrl + "mcp")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
