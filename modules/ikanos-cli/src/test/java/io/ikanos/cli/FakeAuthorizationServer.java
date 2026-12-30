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
package io.ikanos.cli;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.oauth2.AuthorizationCodeFlow;
import io.ikanos.spec.util.IkanosMappers;

/**
 * An authorization server on the loopback interface that signs its user in without asking, and an
 * MCP endpoint ({@code /mcp}) that wants its tokens. Its fields choose what it does wrong.
 */
final class FakeAuthorizationServer implements AutoCloseable {

    final HttpServer server;
    final String origin;
    final List<String> registrations = new CopyOnWriteArrayList<>();
    final List<Map<String, List<String>>> authorizations = new CopyOnWriteArrayList<>();
    final List<Map<String, List<String>>> tokenRequests = new CopyOnWriteArrayList<>();

    /** The {@code authorization_servers} of the MCP endpoint's metadata. */
    volatile String listedIssuer;
    /** The {@code iss} of an answer, {@code null} for none. */
    volatile String answeredIssuer;
    volatile boolean advertisesIssuer = true;
    volatile boolean registers = true;
    /** The error of a refused registration, or {@code null}. */
    volatile String registrationError;
    /** The {@code state} of an answer, or {@code null} for the one of the request. */
    volatile String answeredState;
    volatile boolean issuesRefreshTokens = true;
    volatile String challengeMethods = "[\"S256\"]";
    /** The {@code iss} of the ID token it answers a sign-in with a {@code nonce} with. */
    volatile String idTokenIssuer;
    /** The {@code nonce} of that ID token, or {@code null} for the one of the request. */
    volatile String idTokenNonce;

    FakeAuthorizationServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0),
                0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        listedIssuer = origin;
        answeredIssuer = origin;
        idTokenIssuer = origin;
        server.createContext("/", this::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        switch (exchange.getRequestURI().getPath()) {
            case "/.well-known/oauth-protected-resource/mcp" -> answer(exchange, 200,
                    "{\"resource\":\"" + origin + "/mcp\",\"authorization_servers\":[\""
                            + listedIssuer + "\"],\"scopes_supported\":[\"crm.read\"]}");
            case "/.well-known/oauth-authorization-server" -> answer(exchange, 200,
                    "{\"issuer\":\"" + origin + "\",\"authorization_endpoint\":\"" + origin
                            + "/authorize\",\"token_endpoint\":\"" + origin + "/token\","
                            + (registers ? "\"registration_endpoint\":\"" + origin
                                    + "/register\"," : "")
                            + "\"code_challenge_methods_supported\":" + challengeMethods
                            + ",\"token_endpoint_auth_methods_supported\":"
                            + "[\"none\",\"client_secret_basic\"],"
                            + "\"authorization_response_iss_parameter_supported\":"
                            + advertisesIssuer + "}");
            case "/register" -> {
                registrations.add(body);
                if (registrationError != null) {
                    answer(exchange, 400, "{\"error\":\"" + registrationError + "\"}");
                } else {
                    answer(exchange, 201, "{\"client_id\":\"registered-" + registrations.size()
                            + "\",\"token_endpoint_auth_method\":\"none\"}");
                }
            }
            case "/authorize" -> {
                Map<String, List<String>> query = AuthorizationCodeFlow.parameters(
                        exchange.getRequestURI().getRawQuery());
                authorizations.add(query);
                exchange.getResponseHeaders().set("Location", query.get("redirect_uri").getFirst()
                        + "?code=c0de-" + authorizations.size() + "&state="
                        + (answeredState != null ? answeredState : query.get("state").getFirst())
                        + (answeredIssuer == null ? "" : "&iss=" + answeredIssuer));
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            }
            case "/token" -> {
                tokenRequests.add(AuthorizationCodeFlow.parameters(body));
                answer(exchange, 200, "{\"access_token\":\"acc3ss\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":3600"
                        + (authorizations.getLast().containsKey("nonce")
                                ? ",\"id_token\":\"" + idToken() + "\"" : "")
                        + (issuesRefreshTokens ? ",\"refresh_token\":\"r3fresh-"
                                + tokenRequests.size() + "\"" : "") + "}");
            }
            case "/mcp" -> {
                exchange.getResponseHeaders().set("WWW-Authenticate",
                        "Bearer resource_metadata=\"" + origin
                                + "/.well-known/oauth-protected-resource/mcp\"");
                answer(exchange, 401, "{}");
            }
            default -> answer(exchange, 404, "{}");
        }
    }

    private String idToken() {
        Map<String, List<String>> asked = authorizations.getLast();
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),
                    new JWTClaimsSet.Builder().issuer(idTokenIssuer).subject("user-1")
                            .audience(asked.get("client_id").getFirst())
                            .claim("nonce", idTokenNonce != null ? idTokenNonce
                                    : asked.get("nonce").getFirst())
                            .expirationTime(new Date(System.currentTimeMillis() + 600_000))
                            .build());
            jwt.sign(new MACSigner(new byte[32]));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        IkanosMappers.json().readTree(body);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
