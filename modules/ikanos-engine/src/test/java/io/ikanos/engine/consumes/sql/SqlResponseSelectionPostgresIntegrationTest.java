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
package io.ikanos.engine.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * The rules-engine case of #1546 on a real PostgreSQL server: a PL/pgSQL function answers every
 * command with one {@code jsonb} row, {@code {"ok": false, "status": 422, "errors": [...]}} for a
 * refusal. The SQL call succeeds either way; the REST operation's declared {@code 422} response
 * selects the refusal and answers its {@code errors}, without changing the function.
 */
class SqlResponseSelectionPostgresIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private static EmbeddedPostgres server;
    private static Capability capability;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        server = EmbeddedPostgres.builder().start();
        try (Connection connection = server.getPostgresDatabase().getConnection();
                Statement ddl = connection.createStatement()) {
            ddl.execute("""
                    create function apply_command(cmd text) returns table(body jsonb)
                    language plpgsql as $$
                    begin
                      if cmd = 'refuse' then
                        return query select jsonb_build_object('ok', false, 'status', 422,
                          'errors', jsonb_build_array('quantity must be positive',
                            'unknown sku'));
                      else
                        return query select jsonb_build_object('ok', true, 'status', 200,
                          'result', 'applied ' || cmd);
                      end if;
                    end $$""");
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String url = "jdbc:postgresql://localhost:" + server.getPort() + "/postgres?user=postgres";
        capability = new Capability(YAML.readValue(yaml(url, port), IkanosSpec.class));
        capability.start();
    }

    @AfterAll
    static void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        if (server != null) {
            server.close();
        }
    }

    private static String yaml(String url, int port) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: sql
                      namespace: rules
                      description: The rules engine.
                      discovery: "off"
                      connection:
                        url: "%s"
                      procedures:
                        apply-command:
                          description: Applies a command; a refusal is a row too.
                          statement: select body from apply_command({{command}})
                          inputParameters:
                            command: { type: string }
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: rules-rest
                      resources:
                        command:
                          path: /commands/{command}
                          description: Applies a command.
                          operations:
                            apply-command:
                              method: POST
                              call: rules.apply-command
                              inputParameters:
                                command: { in: path, type: string, description: The command }
                              with:
                                command: "{{command}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0].body
                              responses:
                                "200":
                                  description: Command applied
                                "422":
                                  description: A rule refused the command
                                  when: "output.ok == false"
                                  outputParameters:
                                    - type: object
                                      properties:
                                        errors:
                                          type: array
                                          mapping: $.rows[0].body.errors
                """.formatted(VersionHelper.getSchemaVersion(), url, port);
    }

    private static HttpResponse<String> post(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aRefusalRowShouldAnswer422WithItsErrors() throws Exception {
        HttpResponse<String> response = post("/commands/refuse");

        assertEquals(422, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals("quantity must be positive", body.get("errors").get(0).asString(),
                response.body());
        assertEquals("unknown sku", body.get("errors").get(1).asString(), response.body());
        assertFalse(body.has("ok"), response.body());
    }

    @Test
    void anAcceptedRowShouldAnswer200WithTheResult() throws Exception {
        HttpResponse<String> response = post("/commands/ship");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertTrue(body.get("ok").asBoolean(), response.body());
        assertEquals("applied ship", body.get("result").asString(), response.body());
    }
}
