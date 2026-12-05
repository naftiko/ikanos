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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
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
import tools.jackson.databind.JsonNode;

/**
 * Serves a REST operation whose output keeps the one invoice whose number is the caller's input
 * (#1104), against a local upstream that returns several: the match is the body, and no match
 * answers {@code 404}, through a call and through a referenced flow.
 */
class RestOutputSelectIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private Component upstream;
    private Capability capability;
    private RestServerSpec serverSpec;

    @BeforeEach
    void start() throws Exception {
        int port = findFreePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                return new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"invoices\": [{\"number\": \"RAF-1\", \"total\": 10},"
                                + " {\"number\": \"RAF-12\", \"total\": 20},"
                                + " {\"number\": \"RAF-DUP\", \"total\": 30},"
                                + " {\"number\": \"RAF-DUP\", \"total\": 40}]}",
                                MediaType.APPLICATION_JSON);
                    }
                };
            }
        });
        upstream.start();
        String yaml = """
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: billing
                      flows:
                        find-invoice:
                          description: "Find an invoice by its number."
                          inputParameters:
                            number: { type: string, description: "Invoice number." }
                          call: lago.list-invoices
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{number}})]"
                              select: single
                  exposes:
                    - type: rest
                      address: localhost
                      port: 0
                      namespace: billing-api
                      resources:
                        invoice:
                          path: "/invoices/{{number}}"
                          inputParameters:
                            - name: number
                              in: path
                              type: string
                          operations:
                            get-invoice:
                              method: GET
                              call: lago.list-invoices
                              outputParameters:
                                - type: object
                                  mapping: "$.invoices[?(@.number == {{number}})]"
                                  select: single
                        first-invoice:
                          path: "/first/invoices/{{number}}"
                          inputParameters:
                            - name: number
                              in: path
                              type: string
                          operations:
                            get-first-invoice:
                              method: GET
                              call: lago.list-invoices
                              outputParameters:
                                - type: object
                                  mapping: "$.invoices[?(@.number == {{number}})]"
                                  select: first
                        invoice-flow:
                          path: "/flow/invoices/{{number}}"
                          inputParameters:
                            - name: number
                              in: path
                              type: string
                          operations:
                            get-invoice-flow:
                              method: GET
                              ref: billing.find-invoice
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "http://localhost:%d"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                """.formatted(IKANOS, port);
        capability = new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        serverSpec = (RestServerSpec) ((RestServerAdapter) capability.getServerAdapters().get(0))
                .getSpec();
    }

    @AfterEach
    void stop() throws Exception {
        capability.stop();
        upstream.stop();
    }

    @Test
    void operationShouldAnswerTheInvoiceWhoseNumberIsTheInput() throws Exception {
        Response response = get("invoice", "/invoices/RAF-12", "RAF-12");

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        JsonNode body = IkanosMappers.json().readTree(response.getEntity().getText());
        assertEquals(20, body.path("total").asInt());
    }

    @Test
    void operationShouldAnswerNotFoundWhenNoInvoiceMatches() throws Exception {
        Response response = get("invoice", "/invoices/RAF-9", "RAF-9");

        assertEquals(Status.CLIENT_ERROR_NOT_FOUND, response.getStatus());
        assertEquals("No result matches the request", response.getEntity().getText());
    }

    @Test
    void operationShouldAnswerAServerErrorWithAReferenceWhenSeveralInvoicesMatch()
            throws Exception {
        Response response = get("invoice", "/invoices/RAF-DUP", "RAF-DUP");

        assertEquals(Status.SERVER_ERROR_INTERNAL, response.getStatus());
        String body = response.getEntity().getText();
        assertTrue(body.startsWith("Failed to map output parameters (reference: "), body);
        assertFalse(body.contains("RAF-DUP") || body.contains("total"), body);
    }

    @Test
    void operationShouldAnswerNullNotTheRawResponseWhenAFirstSelectionKeepsNothing()
            throws Exception {
        Response response = get("first-invoice", "/first/invoices/RAF-9", "RAF-9");

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("null", response.getEntity().getText());
    }

    @Test
    void operationShouldAnswerNotFoundWhenNoInvoiceMatchesThroughAFlow() throws Exception {
        Response response = get("invoice-flow", "/flow/invoices/RAF-9", "RAF-9");

        assertEquals(Status.CLIENT_ERROR_NOT_FOUND, response.getStatus());
    }

    private Response get(String resource, String path, String number) {
        ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
                serverSpec.getResources().get(resource));
        Request request = new Request(Method.GET, "http://localhost" + path);
        request.getAttributes().put("number", number);
        Response response = new Response(request);
        restlet.handle(request, response);
        return response;
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
