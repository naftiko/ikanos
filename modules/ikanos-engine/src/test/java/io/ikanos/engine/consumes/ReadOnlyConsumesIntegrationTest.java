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
package io.ikanos.engine.consumes;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.rest.ResourceRestlet;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/** A capability whose consumed adapters are limited to reads with {@code readOnly: true} (#1601). */
class ReadOnlyConsumesIntegrationTest {

    @TempDir
    Path dir;

    /** A capability must expose something; the snippets without {@code exposes} get this. */
    private static final String CONTROL = """
            exposes:
              - type: control
                address: localhost
                port: 9099
            """;

    private Capability load(String capability) throws Exception {
        String yaml = "ikanos: \"" + VersionHelper.getSchemaVersion() + "\"\ncapability:\n"
                + (capability.contains("exposes:") ? "" : CONTROL.indent(2))
                + capability.indent(2);
        return new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class),
                dir.toString());
    }

    private String refusal(String capability) {
        return assertThrows(IllegalArgumentException.class, () -> load(capability)).getMessage();
    }

    private void shared(String readOnly, String method) throws Exception {
        Files.writeString(dir.resolve("crm.yml"), """
                ikanos: "%s"
                consumes:
                  - type: http
                    namespace: crm
                    baseUri: https://crm.example.com
                    %s
                    resources:
                      contacts:
                        path: /contacts
                        operations:
                          run: { method: %s }
                """.formatted(VersionHelper.getSchemaVersion(), readOnly, method));
    }

    private static final String IMPORT = """
            consumes:
              - from: ./crm.yml
                import: crm
                as: contacts-api
                %s
            """;

    @Test
    void loadShouldRefuseAnImportedWriteThatTheSourceLimits() throws Exception {
        shared("readOnly: true", "POST");

        assertTrue(refusal(IMPORT.formatted(""))
                .contains("consumes 'contacts-api' is readOnly: true, but its operation 'run'"));
        assertTrue(refusal(IMPORT.formatted("readOnly: false")).contains("uses POST"),
                "an import never lifts the limit of its source");
    }

    @Test
    void loadShouldRefuseAnImportedWriteThatTheImportLimits() throws Exception {
        shared("", "POST");

        assertDoesNotThrow(() -> load(IMPORT.formatted("")));
        assertTrue(refusal(IMPORT.formatted("readOnly: true")).contains("uses POST"));
    }

    @Test
    void loadShouldRefuseTheLimitOnATypeThatDoesNotCheckIt() {
        assertEquals("consumes 'canned' is readOnly: true, which its type 'fake' does not support",
                refusal("""
                        consumes:
                          - type: fake
                            namespace: canned
                            readOnly: true
                            operations:
                              get-user: { outputParameters: [] }
                        """));
    }

    @Test
    void loadShouldAcceptASqlAdapterThatOnlyReads() {
        String sql = """
                consumes:
                  - type: sql
                    namespace: erp
                    readOnly: true
                    connection: { url: "jdbc:h2:mem:read-only-consumes" }
                    procedures:
                      run: { statement: %s }
                """;

        assertDoesNotThrow(() -> load(sql.formatted("select 1")));
        assertTrue(refusal(sql.formatted("delete from t, readOnly: false"))
                .contains("its procedure 'run' declares readOnly: false"));
    }

    @Test
    void forwardShouldSendOnlyReadsToAReadOnlyAdapter() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        List<String> received = new CopyOnWriteArrayList<>();
        Component upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                received.add(request.getMethod().getName());
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity("{}", MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
        try {
            Capability capability = load("""
                    exposes:
                      - type: rest
                        address: localhost
                        port: 0
                        namespace: gateway
                        resources:
                          crm:
                            path: "/crm/{{path}}"
                            forward: { targetNamespace: crm }
                    consumes:
                      - type: http
                        namespace: crm
                        baseUri: http://localhost:%d
                        readOnly: true
                    """.formatted(port));

            assertEquals(Status.SUCCESS_OK, forward(capability, Method.GET).getStatus());
            for (Method method : List.of(Method.POST, Method.PUT, Method.PATCH, Method.DELETE,
                    Method.valueOf("PROPPATCH"))) {
                Response refused = forward(capability, method);
                assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, refused.getStatus());
                assertEquals(Set.of("GET", "HEAD", "OPTIONS"), refused.getAllowedMethods()
                        .stream().map(Method::getName).collect(Collectors.toSet()));
            }
            assertEquals(List.of("GET"), received, "a refused method never reaches the upstream");
        } finally {
            upstream.stop();
        }
    }

    private static Response forward(Capability capability, Method method) {
        RestServerSpec server =
                (RestServerSpec) ((RestServerAdapter) capability.getServerAdapters().get(0))
                        .getSpec();
        ResourceRestlet restlet = new ResourceRestlet(capability, server,
                server.getResources().values().iterator().next());
        Request request = new Request(method, "http://localhost/crm/contacts");
        request.getAttributes().put("path", "contacts");
        Response response = new Response(request);
        restlet.handle(request, response);
        return response;
    }
}
