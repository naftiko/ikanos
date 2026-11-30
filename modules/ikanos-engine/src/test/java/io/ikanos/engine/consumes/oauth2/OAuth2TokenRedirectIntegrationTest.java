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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Component;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Protocol;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/**
 * A token endpoint that answers a redirect gets no second request (#260): the token request is
 * never followed, so a {@code 307} or {@code 308} cannot make the engine repeat the form, with
 * the client secret, at another origin, plain HTTP included. The request is a failed token
 * request.
 */
class OAuth2TokenRedirectIntegrationTest {

    private static final String SECRET = "redirect-secret";

    private final AtomicInteger firstOrigin = new AtomicInteger();
    private final List<String> secondOrigin = new CopyOnWriteArrayList<>();
    private Component first;
    private Component second;
    private int firstPort;
    private int secondPort;

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static Component serve(int port, Restlet restlet) throws Exception {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach("/token", restlet);
        component.start();
        return component;
    }

    @BeforeEach
    void start() throws Exception {
        firstPort = freePort();
        secondPort = freePort();
        second = serve(secondPort, new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String body = "";
                try {
                    body = request.getEntity() == null ? "" : request.getEntity().getText();
                } catch (Exception e) {
                    // The body is only recorded to show that it never arrives
                }
                secondOrigin.add(body);
                response.setEntity("{\"access_token\":\"stolen\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":3600}", org.restlet.data.MediaType.APPLICATION_JSON);
            }
        });
    }

    @AfterEach
    void stop() throws Exception {
        if (first != null) {
            first.stop();
        }
        second.stop();
    }

    private void redirect(Status status) throws Exception {
        first = serve(firstPort, new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                firstOrigin.incrementAndGet();
                response.setStatus(status);
                response.setLocationRef(new Reference("http://127.0.0.1:" + secondPort + "/token"));
            }
        });
    }

    private OAuth2TokenManager manager(String method) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("http://localhost:" + firstPort + "/token");
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        spec.setClientAuthentication(method);
        IkanosHttpClientHelper.ensureRegistered();
        Client client = new Client(new Context(), List.of(Protocol.HTTP),
                "io.ikanos.engine.consumes.http.IkanosHttpClientHelper");
        return new OAuth2TokenManager("crm", spec,
                Map.of("CLIENT_ID", "crm-client", "CLIENT_SECRET", SECRET), null, client);
    }

    @Test
    void aTemporaryRedirectShouldNotRepeatTheSecretAtAnotherOrigin() throws Exception {
        redirect(Status.valueOf(307));
        OAuth2TokenManager manager = manager("clientSecretPost");

        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));

        assertEquals(1, firstOrigin.get());
        assertTrue(secondOrigin.isEmpty(), "No request reaches the other origin: " + secondOrigin);
    }

    @Test
    void aPermanentRedirectShouldNotRepeatTheSecretAtAnotherOrigin() throws Exception {
        redirect(Status.valueOf(308));
        OAuth2TokenManager manager = manager("clientSecretBasic");

        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));

        assertEquals(1, firstOrigin.get());
        assertTrue(secondOrigin.isEmpty(), "No request reaches the other origin: " + secondOrigin);
    }
}
