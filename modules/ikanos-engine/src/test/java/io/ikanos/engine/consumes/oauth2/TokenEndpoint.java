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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;

/**
 * An OAuth 2.0 token endpoint on the loopback interface: the n-th token request gets
 * {@code tok-n}, valid for an hour, or the {@link #status} it is told to answer.
 *
 * <p>Shared by the consumed adapters' oauth2 tests through the ikanos-engine test-jar.</p>
 */
public final class TokenEndpoint implements AutoCloseable {

    /** The token requests received. */
    public final AtomicInteger requests = new AtomicInteger();

    /** The status of the next answers: {@code 200} gives a token, anything else none. */
    public final AtomicInteger status = new AtomicInteger(200);

    private final HttpServer server;

    public TokenEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = requests.incrementAndGet();
            int code = status.get();
            byte[] body = code == 200
                    ? ("{\"access_token\":\"tok-" + n + "\",\"token_type\":\"Bearer\","
                            + "\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8)
                    : new byte[0];
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    /** @return the port the endpoint listens on */
    public int port() {
        return server.getAddress().getPort();
    }

    /** @return the token endpoint's URI */
    public String uri() {
        return "http://localhost:" + port() + "/token";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
