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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.CacheDirective;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import org.restlet.routing.Template;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A consumed {@code oauth2} adapter whose API refuses a token that is not expired yet, as after a
 * revocation (#1218): declared calls and forward mode renew the token once and send the call once
 * more; a second refusal, or a body streamed from the caller, is answered as an upstream error.
 */
class ConsumedOAuth2RetryIntegrationTest {

    private final AtomicInteger tokenRequests = new AtomicInteger();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();
    private final List<String> apiTokens = new CopyOnWriteArrayList<>();
    private final List<String> apiBodies = new CopyOnWriteArrayList<>();
    private final List<String> apiContentLengths = new CopyOnWriteArrayList<>();

    private Component upstream;
    private int upstreamPort;
    private int restPort;
    private Capability capability;

    @BeforeEach
    void start() throws Exception {
        upstreamPort = freePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.setDefaultMatchingMode(Template.MODE_STARTS_WITH);
                router.attach("/oauth2/token", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = tokenRequests.incrementAndGet();
                        response.setEntity("{\"access_token\":\"tok-" + n
                                + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/api", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String authorization =
                                request.getHeaders().getFirstValue("Authorization", true);
                        String token = authorization == null ? ""
                                : authorization.substring("Bearer ".length());
                        apiTokens.add(token);
                        String length = request.getHeaders().getFirstValue("Content-Length", true);
                        if (length != null) {
                            apiContentLengths.add(length);
                        }
                        if (request.getEntity() != null && request.getEntity().isAvailable()) {
                            try {
                                apiBodies.add(request.getEntity().getText());
                            } catch (java.io.IOException e) {
                                apiBodies.add("unreadable");
                            }
                        }
                        if (revoked.contains(token) || revoked.contains("*")) {
                            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            response.getCacheDirectives().add(CacheDirective.noStore());
                            return;
                        }
                        response.getCacheDirectives().add(CacheDirective.maxAge(60));
                        response.setEntity("{\"ok\":true}", MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();

        restPort = freePort();
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: %d
                      namespace: "api"
                      resources:
                        - path: "/items"
                          operations:
                            - method: "GET"
                              name: "list-items"
                              call: "crm.list-items"
                            - method: "POST"
                              name: "create-item"
                              call: "crm.create-item"
                        - path: "/uploads"
                          operations:
                            - method: "POST"
                              name: "upload"
                              call: "crm.upload"
                        - path: "/raw/{{path}}"
                          forward:
                            targetNamespace: "crm"
                  consumes:
                    - type: "http"
                      namespace: "crm"
                      baseUri: "http://localhost:%d/api"
                      authentication:
                        type: "oauth2"
                        grant: "clientCredentials"
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: "crm-client"
                        clientSecret: "crm-secret"
                      resources:
                        items:
                          path: "/items"
                          operations:
                            list-items:
                              method: "GET"
                            create-item:
                              method: "POST"
                              body:
                                type: "json"
                                data:
                                  note: "kept for the retry"
                        uploads:
                          path: "/uploads"
                          operations:
                            upload:
                              method: "POST"
                              body:
                                type: "multipartForm"
                                data:
                                  - name: "note"
                                    value: "multipart kept for the retry"
                """.formatted(VersionHelper.getSchemaVersion(), restPort, upstreamPort,
                upstreamPort);
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        capability.stop();
        upstream.stop();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newHttpClient().send(request.build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder at(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + restPort + path));
    }

    @Test
    void declaredCallShouldRenewARefusedTokenAndRetryOnce() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/items").GET());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("tok-1", "tok-2"), apiTokens);
        assertEquals(2, tokenRequests.get());
    }

    @Test
    void declaredCallShouldAnswer502WhenTheRenewedTokenIsRefusedToo() throws Exception {
        revoked.add("*");

        HttpResponse<String> response = send(at("/items").GET());

        assertEquals(502, response.statusCode(), response.body());
        assertEquals(List.of("tok-1", "tok-2"), apiTokens, "One retry, not more");
    }

    @Test
    void forwardModeShouldRenewARefusedTokenAndRetryOnce() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/raw/items").GET());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("tok-1", "tok-2"), apiTokens);
    }

    @Test
    void forwardModeShouldNotRetryABodyStreamedFromTheCaller() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/raw/items")
                .POST(HttpRequest.BodyPublishers.ofString("{\"a\":1}"))
                .header("Content-Type", "application/json"));

        assertEquals(502, response.statusCode(), response.body());
        assertEquals(List.of("tok-1"), apiTokens);
    }

    @Test
    void declaredCallShouldSendTheSameBodyAgainOnItsRetry() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/items")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("tok-1", "tok-2"), apiTokens);
        assertEquals(2, apiBodies.size(), apiBodies.toString());
        assertEquals(apiBodies.get(0), apiBodies.get(1), "The retry sends the same body");
        assertTrue(apiBodies.get(1).contains("kept for the retry"), apiBodies.get(1));
        assertEquals(2, apiContentLengths.size(), "Sent with Content-Length both times, never "
                + "chunked: " + apiContentLengths);
        assertEquals(apiContentLengths.get(0), apiContentLengths.get(1));
    }

    @Test
    void declaredMultipartCallShouldBeRetriedWithTheSameBody() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/uploads")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("tok-1", "tok-2"), apiTokens);
        assertEquals(2, apiBodies.size(), apiBodies.toString());
        assertEquals(apiBodies.get(0), apiBodies.get(1), "The retry sends the same multipart");
        assertTrue(apiBodies.get(0).contains("multipart kept for the retry"), apiBodies.get(0));
    }

    @Test
    void forwardModeShouldRelayOnlyTheHeadersOfTheRetriedAnswer() throws Exception {
        revoked.add("tok-1");

        HttpResponse<String> response = send(at("/raw/items").GET());

        assertEquals(200, response.statusCode(), response.body());
        String cacheControl = String.join(",", response.headers().allValues("Cache-Control"));
        assertFalse(cacheControl.contains("no-store"),
                "Nothing of the refused 401 reaches the caller: " + cacheControl);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
