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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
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
 * A consumed {@code oauth2} adapter with the {@code refreshToken} grant (#1219), against an
 * in-process authorization server that rotates the refresh token on every use, as NetSuite can:
 * the rotated one is the one sent next, and a revoked access token is renewed with it.
 */
class ConsumedOAuth2RefreshTokenIntegrationTest {

    @TempDir
    Path tempDir;

    private final List<String> refreshTokensSent = new CopyOnWriteArrayList<>();
    private final List<String> apiTokens = new CopyOnWriteArrayList<>();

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
                        Form form = new Form(request.getEntity());
                        String sent = form.getFirstValue("refresh_token");
                        refreshTokensSent.add(sent);
                        // Each refresh token works once and is rotated: rt-1 -> rt-2 -> rt-3
                        if (!("rt-" + refreshTokensSent.size()).equals(sent)
                                || !"refresh_token".equals(form.getFirstValue("grant_type"))) {
                            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                            response.setEntity("{\"error\":\"invalid_grant\"}",
                                    MediaType.APPLICATION_JSON);
                            return;
                        }
                        int n = refreshTokensSent.size();
                        response.setEntity("{\"access_token\":\"tok-" + n + "\",\"token_type\":"
                                + "\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"rt-"
                                + (n + 1) + "\"}", MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/api", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String authorization =
                                request.getHeaders().getFirstValue("Authorization", true);
                        apiTokens.add(String.valueOf(authorization));
                        if (!"Bearer tok-2".equals(authorization)) {
                            // tok-1 has been revoked
                            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            return;
                        }
                        response.setEntity("{\"ok\":true}", MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();

        restPort = freePort();
        Path secrets = tempDir.resolve("secrets.yaml");
        Files.writeString(secrets, "ns-client-secret: \"secret\"\nns-refresh-token: \"rt-1\"\n");
        String yaml = """
                ikanos: "%s"
                capability:
                  binds:
                    - namespace: "secrets"
                      location: "%s"
                      keys:
                        NS_CLIENT_SECRET: "ns-client-secret"
                        NS_REFRESH_TOKEN: "ns-refresh-token"
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: %d
                      namespace: "api"
                      resources:
                        - path: "/records"
                          operations:
                            - method: "GET"
                              name: "list-records"
                              call: "netsuite.list-records"
                  consumes:
                    - type: "http"
                      namespace: "netsuite"
                      baseUri: "http://localhost:%d/api"
                      authentication:
                        type: "oauth2"
                        grant: "refreshToken"
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: "ns-client"
                        clientAuthentication: "clientSecretBasic"
                        clientSecret: "{{NS_CLIENT_SECRET}}"
                        refreshToken: "{{NS_REFRESH_TOKEN}}"
                      resources:
                        records:
                          path: "/record"
                          operations:
                            list-records:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), restPort,
                upstreamPort, upstreamPort);
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        capability.stop();
        upstream.stop();
    }

    @Test
    void renewalShouldUseTheRotatedRefreshToken() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + restPort + "/records")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("rt-1", "rt-2"), refreshTokensSent,
                "The rotated refresh token is sent next, never the bound one again");
        assertEquals(List.of("Bearer tok-1", "Bearer tok-2"), apiTokens);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
