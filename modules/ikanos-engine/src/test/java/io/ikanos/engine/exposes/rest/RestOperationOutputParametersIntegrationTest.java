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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;

/**
 * A REST operation with a direct {@code call:} applies the consumed operation's own
 * {@code outputParameters} when it declares none, as a step would (#1321).
 */
class RestOperationOutputParametersIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private static final String USER = """
            {"user": {"id": "42", "profile": {"name": "Alice", "region": "eu"}}}
            """;

    private static Component upstream;
    private static Capability capability;
    private static RestServerSpec serverSpec;

    @BeforeAll
    static void start() throws Exception {
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, 0);
        upstream.getDefaultHost().attach("/user", new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity(USER, MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
        int port = upstream.getServers().get(0).getActualPort();

        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: agg
                      flows:
                        get-user:
                          description: "Get the user"
                          call: up.get-user
                        user-steps:
                          description: "Get the user in steps"
                          steps:
                            - type: call
                              name: fetch
                              what: up.get-user
                        over-steps:
                          description: "A single call to a flow with steps"
                          call: agg.user-steps
                        over-single:
                          description: "A single call to a single-call flow"
                          call: agg.get-user
                  consumes:
                    - namespace: up
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        user:
                          path: "/user"
                          operations:
                            get-user:
                              method: GET
                              outputParameters:
                                name: { type: string, value: $.user.profile.name }
                            get-raw-user:
                              method: GET
                  exposes:
                    - type: rest
                      address: "localhost"
                      port: 0
                      namespace: users-rest
                      resources:
                        operation:
                          path: "/operation"
                          operations:
                            get:
                              method: GET
                              call: up.get-user
                        own:
                          path: "/own"
                          operations:
                            get:
                              method: GET
                              call: up.get-user
                              outputParameters:
                                - type: string
                                  mapping: $.user.id
                        raw:
                          path: "/raw"
                          operations:
                            get:
                              method: GET
                              call: up.get-raw-user
                        ref:
                          path: "/ref"
                          operations:
                            get:
                              method: GET
                              ref: agg.get-user
                        ref-over-steps:
                          path: "/ref-over-steps"
                          operations:
                            get:
                              method: GET
                              ref: agg.over-steps
                        ref-over-single:
                          path: "/ref-over-single"
                          operations:
                            get:
                              method: GET
                              ref: agg.over-single
                """.formatted(VersionHelper.getSchemaVersion(), port), IkanosSpec.class);
        capability = new Capability(spec);
        serverSpec = (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
    }

    @AfterAll
    static void stop() throws Exception {
        upstream.stop();
    }

    @Test
    void operationWithoutOutputParametersShouldGetTheConsumedOperationOnes() throws Exception {
        assertEquals(JSON.readTree("{\"name\": \"Alice\"}"), JSON.readTree(get("operation")));
    }

    @Test
    void operationOutputParametersShouldWinOverTheConsumedOperationOnes() throws Exception {
        assertEquals("\"42\"", get("own"));
    }

    @Test
    void operationShouldForwardTheRawDocumentWhenNoOutputParametersAreDeclared()
            throws Exception {
        assertEquals(JSON.readTree(USER), JSON.readTree(get("raw")));
    }

    @Test
    void operationReferencingASingleCallFlowShouldGetTheConsumedOperationOnes()
            throws Exception {
        assertEquals(JSON.readTree("{\"name\": \"Alice\"}"), JSON.readTree(get("ref")));
    }

    @Test
    void operationReferencingAFlowThatCallsAStepsFlowShouldGetTheRawDocument()
            throws Exception {
        assertEquals(JSON.readTree(USER), JSON.readTree(get("ref-over-steps")));
    }

    @Test
    void operationReferencingAFlowThatCallsASingleCallFlowShouldGetTheConsumedOperationOnes()
            throws Exception {
        assertEquals(JSON.readTree("{\"name\": \"Alice\"}"),
                JSON.readTree(get("ref-over-single")));
    }

    private static String get(String resource) throws Exception {
        ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
                serverSpec.getResources().get(resource));
        Request request = new Request(Method.GET, "http://localhost/" + resource);
        Response response = new Response(request);
        restlet.handle(request, response);
        assertEquals(Status.SUCCESS_OK, response.getStatus(), resource);
        return response.getEntity().getText();
    }
}
