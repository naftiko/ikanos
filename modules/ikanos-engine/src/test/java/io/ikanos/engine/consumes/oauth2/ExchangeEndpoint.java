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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;

/**
 * An authorization server on the loopback interface that exchanges tokens (RFC 8693, or the
 * on-behalf-of flow of Microsoft Entra ID): each request gets another token, and
 * {@link #subjectOf} says which caller token it was issued for. Requests run side by side.
 *
 * <p>Shared by the consumed adapters' tests through the ikanos-engine test-jar.</p>
 */
public final class ExchangeEndpoint implements AutoCloseable {

    /** The form of each request, in order of arrival. */
    public final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();

    /** Error codes answered, with a 400, instead of a token, by caller token. */
    public final Map<String, String> refusals = new ConcurrentHashMap<>();

    private final Map<String, String> subjects = new ConcurrentHashMap<>();
    private final AtomicInteger issued = new AtomicInteger();
    private final HttpServer server;

    public ExchangeEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 1000);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/token", exchange -> {
            Map<String, String> form = form(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            requests.add(form);
            String subject = form.getOrDefault("subject_token", form.get("assertion"));
            String error = subject == null ? "invalid_request" : refusals.get(subject);
            String body;
            if (error != null) {
                body = "{\"error\":\"" + error + "\",\"error_description\":\"" + subject + "\"}";
            } else {
                String token = "api-" + issued.incrementAndGet();
                subjects.put(token, subject);
                body = "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\","
                        + "\"issued_token_type\":"
                        + "\"urn:ietf:params:oauth:token-type:access_token\","
                        + "\"expires_in\":600}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(error == null ? 200 : 400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    /** @return the caller token {@code token} was issued for, or {@code null} for no such token */
    public String subjectOf(String token) {
        return token == null ? null : subjects.get(token);
    }

    /** @return the caller token the value of an {@code Authorization} header was issued for */
    public String subjectOfHeader(String authorization) {
        return authorization == null || !authorization.startsWith("Bearer ") ? null
                : subjectOf(authorization.substring("Bearer ".length()));
    }

    /** @return the token endpoint's URI */
    public String uri() {
        return "http://localhost:" + server.getAddress().getPort() + "/token";
    }

    static Map<String, String> form(String body) {
        Map<String, String> form = new HashMap<>();
        for (String pair : body.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
