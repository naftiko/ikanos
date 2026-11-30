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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The default client of a consumed MCP adapter runs on {@link IkanosHttpClientHelper} (#260): a
 * request flagged {@link IkanosHttpClientHelper#NO_REDIRECTS}, as the token request is, gets the
 * redirect back instead of following it to another origin.
 */
class McpClientRedirectTest {

    @Test
    void defaultClientShouldReturnAFlaggedRedirectInsteadOfFollowingIt() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        AtomicInteger hits = new AtomicInteger();
        Component upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach("/start", new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                hits.incrementAndGet();
                response.setStatus(Status.valueOf(307));
                response.setLocationRef(new Reference("http://127.0.0.1:" + port + "/elsewhere"));
            }
        });
        upstream.getDefaultHost().attach("/elsewhere", new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                hits.addAndGet(100);
            }
        });
        upstream.start();
        try {
            McpClientSpec spec = (McpClientSpec) IkanosMappers.yaml().readValue("""
                    type: mcp
                    namespace: billing
                    endpoint: https://billing.example.com/mcp
                    discovery: off
                    tools:
                      get-invoice:
                        description: Retrieve one invoice
                        hints: { readOnly: true }
                    """, McpClientSpec.class);
            Client client = McpClientAdapter.newClient(spec);
            client.start();
            Request request = new Request(Method.POST, "http://localhost:" + port + "/start");
            request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);

            Response response = client.handle(request);

            assertEquals(307, response.getStatus().getCode());
            assertEquals(1, hits.get(), "The redirect is not followed");
            assertTrue(response.getLocationRef().toString().endsWith("/elsewhere"));
            client.stop();
        } finally {
            upstream.stop();
        }
    }
}
