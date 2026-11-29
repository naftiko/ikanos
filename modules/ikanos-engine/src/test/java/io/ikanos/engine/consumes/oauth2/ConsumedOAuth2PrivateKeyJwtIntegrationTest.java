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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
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
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A capability whose consumed HTTP adapter authenticates with a signed JWT client assertion
 * ({@code privateKeyJwt}, #1102), against an in-process token endpoint that checks the assertion
 * with the client's registered public key, as SMART Backend Services servers do.
 */
class ConsumedOAuth2PrivateKeyJwtIntegrationTest {

    private static final KeyPair REGISTERED = TestKeys.rsa(2048);

    @TempDir
    Path tempDir;

    private final List<String> apiAuthorizations = new CopyOnWriteArrayList<>();
    private final List<String> assertionIds = new CopyOnWriteArrayList<>();

    private Component upstream;
    private int upstreamPort;
    private int restPort;
    private Capability capability;

    @BeforeEach
    void startUpstream() throws Exception {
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
                        try {
                            SignedJWT jwt = SignedJWT.parse(form.getFirstValue("client_assertion"));
                            boolean valid = jwt.verify(new RSASSAVerifier(
                                    (RSAPublicKey) REGISTERED.getPublic()))
                                    && "ehr-client".equals(jwt.getJWTClaimsSet().getSubject())
                                    && jwt.getJWTClaimsSet().getAudience().contains(
                                            "http://localhost:" + upstreamPort + "/oauth2/token");
                            if (!valid) {
                                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                                response.setEntity("{\"error\":\"invalid_client\"}",
                                        MediaType.APPLICATION_JSON);
                                return;
                            }
                            assertionIds.add(jwt.getJWTClaimsSet().getJWTID());
                        } catch (Exception e) {
                            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                            return;
                        }
                        response.setEntity("{\"access_token\":\"ehr-token\",\"token_type\":"
                                + "\"Bearer\",\"expires_in\":300}", MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/fhir/Patient", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        apiAuthorizations.add(String.valueOf(
                                request.getHeaders().getFirstValue("Authorization", true)));
                        response.setEntity("{\"resourceType\":\"Bundle\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    private void start(String pem) throws Exception {
        restPort = freePort();
        Path secrets = tempDir.resolve("secrets.yaml");
        Files.writeString(secrets, "ehr-private-key: |\n" + pem.indent(2));
        String yaml = """
                ikanos: "%s"
                capability:
                  binds:
                    - namespace: "secrets"
                      location: "%s"
                      keys:
                        EHR_PRIVATE_KEY_PEM: "ehr-private-key"
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: %d
                      namespace: "api"
                      resources:
                        - path: "/patients"
                          operations:
                            - method: "GET"
                              name: "list-patients"
                              call: "ehr.list-patients"
                  consumes:
                    - type: "http"
                      namespace: "ehr"
                      baseUri: "http://localhost:%d/fhir"
                      authentication:
                        type: "oauth2"
                        grant: "clientCredentials"
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: "ehr-client"
                        clientAuthentication: "privateKeyJwt"
                        privateKey: "{{EHR_PRIVATE_KEY_PEM}}"
                        signingAlgorithm: "RS384"
                        scopes: [ "system/Patient.rs" ]
                      resources:
                        patients:
                          path: "/Patient"
                          operations:
                            list-patients:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), restPort,
                upstreamPort, upstreamPort);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    @Test
    void declaredCallShouldGetItsTokenWithASignedAssertion() throws Exception {
        start(TestKeys.pem(REGISTERED.getPrivate()));

        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + restPort + "/patients")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("Bearer ehr-token"), apiAuthorizations);
        assertEquals(1, assertionIds.size());
    }

    @Test
    void capabilityShouldRefuseToLoadWithAPkcs1Key() {
        String pkcs1 = TestKeys.pem("RSA PRIVATE KEY", REGISTERED.getPrivate().getEncoded());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> start(pkcs1));

        assertTrue(e.getMessage().contains("ehr authentication private key")
                && e.getMessage().contains("openssl pkcs8"), e.getMessage());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
