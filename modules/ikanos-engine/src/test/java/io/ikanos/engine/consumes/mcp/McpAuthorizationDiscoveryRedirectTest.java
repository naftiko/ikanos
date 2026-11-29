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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.data.Protocol;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.DiscoveryException;

/**
 * Discovery with the client an MCP adapter really builds: a redirect of the metadata URL is not
 * followed (#1220), whatever it points to.
 */
class McpAuthorizationDiscoveryRedirectTest {

    private final AtomicInteger followed = new AtomicInteger();
    private HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        server.createContext("/mcp", exchange -> {
            exchange.getResponseHeaders().set("WWW-Authenticate",
                    "Bearer resource_metadata=\"" + base + "/prm\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.createContext("/prm", exchange -> {
            exchange.getResponseHeaders().set("Location", base + "/elsewhere");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/elsewhere", exchange -> {
            followed.incrementAndGet();
            byte[] body = ("{\"resource\":\"" + base + "/mcp\","
                    + "\"authorization_servers\":[\"" + base + "\"]}").getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void aRedirectedMetadataUrlShouldNotBeFollowed() {
        IkanosHttpClientHelper.ensureRegistered();
        Client client = new Client(new Context(), List.of(Protocol.HTTP),
                HttpClientAdapter.HTTP_CLIENT_HELPER_CLASS_NAME);
        String endpoint = "http://localhost:" + server.getAddress().getPort() + "/mcp";

        assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(client, endpoint).discover());

        assertEquals(0, followed.get(), "The redirect target was never requested");
    }
}
