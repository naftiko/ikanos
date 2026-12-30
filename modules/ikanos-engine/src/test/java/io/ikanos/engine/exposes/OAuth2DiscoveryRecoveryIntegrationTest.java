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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * End to end: a REST adapter with {@code authentication: oauth2} whose authorization server is down
 * on the first request accepts valid tokens once that server is back, without a restart (#1600).
 */
class OAuth2DiscoveryRecoveryIntegrationTest {

    private RSAKey signingKey;
    private HttpServer authorizationServer;
    private volatile boolean authorizationServerDown;
    private String issuer;
    private String resource;
    private ServerAdapter adapter;

    @BeforeEach
    void startCapability() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("recovery").generate();
        startAuthorizationServer(new InetSocketAddress("127.0.0.1", 0));

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        resource = "http://127.0.0.1:" + port;
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "status-api"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "%s"
                      resources:
                        health:
                          path: "/health"
                          operations:
                            ping:
                              method: "GET"
                              outputParameters:
                                - type: "string"
                                  value: "ok"
                """.formatted(VersionHelper.getSchemaVersion(), port, issuer, resource);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        adapter = new Capability(spec).getServerAdapters().get(0);
        // A loaded machine must not turn a lookup that works into a 503
        oauth2().lookupWaitMillis = 60_000L;
        adapter.start();
    }

    private void startAuthorizationServer(InetSocketAddress address) throws Exception {
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        authorizationServer = HttpServer.create(address, 0);
        issuer = "http://127.0.0.1:" + authorizationServer.getAddress().getPort();
        authorizationServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (authorizationServerDown) {
                respond(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
            } else if ("/.well-known/oauth-authorization-server".equals(path)) {
                respond(exchange, 200, "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"" + issuer
                        + "/jwks\"}");
            } else if ("/jwks".equals(path)) {
                respond(exchange, 200, jwks);
            } else {
                respond(exchange, 404, "{}");
            }
        });
        authorizationServer.start();
    }

    @AfterEach
    void stopCapability() throws Exception {
        adapter.stop();
        authorizationServer.stop(0);
    }

    @Test
    void validTokenShouldBeAcceptedOnceTheAuthorizationServerIsBack() throws Exception {
        authorizationServerDown = true;
        get(validToken());

        authorizationServerDown = false;
        skipTheRetryInterval();

        assertEquals(200, get(validToken()).statusCode());
    }

    @Test
    void validTokenShouldBeAcceptedOnceTheAuthorizationServerListens() throws Exception {
        InetSocketAddress address = authorizationServer.getAddress();
        authorizationServer.stop(0);
        assertEquals(503, get(validToken()).statusCode());

        startAuthorizationServer(address);
        skipTheRetryInterval();

        assertEquals(200, get(validToken()).statusCode());
    }

    @Test
    void validTokenShouldGet503WithRetryAfterWhileTheAuthorizationServerIsDown()
            throws Exception {
        authorizationServerDown = true;

        HttpResponse<String> response = get(validToken());

        assertEquals(503, response.statusCode());
        assertTrue(response.headers().firstValue("Retry-After").isPresent());
        assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
    }

    @Test
    void requestWithoutATokenShouldGet401WhileTheAuthorizationServerIsDown() throws Exception {
        authorizationServerDown = true;

        assertEquals(401, get(null).statusCode());
    }

    /** Moves the adapter's clock past the retry interval, rather than waiting for it. */
    private void skipTheRetryInterval() {
        oauth2().clock = () -> System.currentTimeMillis()
                + OAuth2AuthenticationRestlet.DISCOVERY_RETRY_AFTER_SECONDS * 1000L;
    }

    private OAuth2AuthenticationRestlet oauth2() {
        return assertInstanceOf(OAuth2AuthenticationRestlet.class, adapter.getHandler());
    }

    private HttpResponse<String> get(String token) throws Exception {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(resource + "/health")).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String validToken() throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(issuer).audience(resource)
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
