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

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * A capability that consumes a real PostgreSQL server with {@code consumes: type: sql}, whose
 * connection URL carries its settings in the query, end to end: YAML, the pool, pgjdbc and the
 * REST answer. The query parameters that pgjdbc reads as properties reach the server as
 * properties, and those it reads from the URL alone still route the connection.
 */
class SqlClientAdapterPostgresIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static EmbeddedPostgres server;

    @BeforeAll
    static void startServer() throws IOException {
        server = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String yaml(String url, int port) {
        return """
                ikanos: "%s"
                info:
                  title: SQL client on PostgreSQL
                  description: Reports the database and session a pgjdbc URL query leads to.
                capability:
                  consumes:
                    - type: sql
                      namespace: pg
                      description: An embedded PostgreSQL server.
                      connection:
                        url: "%s"
                      procedures:
                        get-session:
                          description: The database and application name of the session.
                          statement: >-
                            select current_database() as db,
                            current_setting('application_name') as app
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: pg-rest
                      resources:
                        session:
                          path: /session
                          description: The session.
                          operations:
                            get-session:
                              method: GET
                              call: pg.get-session
                """.formatted(IKANOS, url, port);
    }

    @Test
    void restCallShouldReachTheDatabaseTheUrlQueryNamesWithItsProperties() throws Exception {
        // The authority and path lead nowhere: port and dbname in the query replace them, as
        // pgjdbc reads them from the URL; user and ApplicationName reach it as properties.
        String url = "jdbc:postgresql://localhost:1/nosuchdb?port=" + server.getPort()
                + "&dbname=postgres&user=postgres&ApplicationName=ikanos%20it";
        int port = freePort();
        Capability capability = new Capability(YAML.readValue(yaml(url, port), IkanosSpec.class));
        try {
            capability.start();
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + "/session")).GET().build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode(), response.body());
            JsonNode row = JSON.readTree(response.body()).get("rows").get(0);
            assertEquals("postgres", row.get("db").asString(), response.body());
            assertEquals("ikanos it", row.get("app").asString(), response.body());
        } finally {
            capability.stop();
        }
    }
}
