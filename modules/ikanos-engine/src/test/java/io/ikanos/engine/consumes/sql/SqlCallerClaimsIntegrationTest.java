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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * End to end: a REST adapter with {@code authentication: oauth2} binds claims of the validated
 * token to stored procedure inputs through {@code with}, so a SQL rule sees who is acting and never
 * a value the client sent (#998). SQLite runs in-process on a temporary file.
 */
class SqlCallerClaimsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private static RSAKey signingKey;
    private static HttpServer authorizationServer;
    private static String issuer;

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;
    private String url;
    private int port;

    @BeforeAll
    static void startAuthorizationServer() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("sql-caller-claims").generate();
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        authorizationServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + authorizationServer.getAddress().getPort();
        authorizationServer.createContext("/.well-known/oauth-authorization-server",
                exchange -> respond(exchange, "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\""
                        + issuer + "/jwks\"}"));
        authorizationServer.createContext("/jwks", exchange -> respond(exchange, jwks));
        authorizationServer.start();
    }

    @AfterAll
    static void stopAuthorizationServer() {
        authorizationServer.stop(0);
    }

    @BeforeEach
    void startCapability() throws Exception {
        url = "jdbc:sqlite:" + dir.resolve("courses.db").toString().replace('\\', '/');
        try (Connection connection = DriverManager.getConnection(url);
                Statement ddl = connection.createStatement()) {
            ddl.execute("create table courses (id text primary key, owner text)");
            ddl.execute("insert into courses values ('C-1', 'alice')");
            ddl.execute("insert into courses values ('C-2', 'bob')");
            ddl.execute("create table approvals (course text, staff text)");
        }
        port = freePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: SQL caller claims
                  description: Passes the caller's validated identity to SQL procedures.
                capability:
                  consumes:
                    - type: sql
                      namespace: rules
                      description: Course rules on SQLite.
                      connection:
                        url: "%s"
                      procedures:
                        my-courses:
                          description: Courses owned by the acting staff member.
                          statement: select id from courses where owner = {{staff_id}} order by id
                          inputParameters:
                            staff_id: { type: string }
                        approve:
                          description: Records an approval by the acting staff member.
                          readOnly: false
                          statement: insert into approvals (course, staff) values ({{course}}, {{staff_id}})
                          inputParameters:
                            course: { type: string }
                            staff_id: { type: string }
                  exposes:
                    - type: rest
                      address: 127.0.0.1
                      port: %d
                      namespace: courses-api
                      authentication:
                        type: oauth2
                        authorizationServerUri: "%s"
                        resource: "http://127.0.0.1:%d/api"
                      resources:
                        mine:
                          path: /courses
                          description: Courses of the caller.
                          operations:
                            list-mine:
                              method: GET
                              call: rules.my-courses
                              inputParameters:
                                staff_id: { in: query, type: string, description: Overridden by with }
                              with:
                                staff_id: "{{auth.claims.sub}}"
                        approvals:
                          path: /courses/{course}/approvals
                          description: Approvals of one course.
                          operations:
                            approve:
                              method: POST
                              call: rules.approve
                              inputParameters:
                                course: { in: path, type: string, description: Course id }
                              with:
                                course: "{{course}}"
                                staff_id: "{{auth.claims.sub}}"
                """.formatted(VersionHelper.getSchemaVersion(), url, port, issuer, port);
        capability = new Capability(YAML.readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stopCapability() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    @Test
    void readShouldBindTheCallerSubjectToTheProcedureInput() throws Exception {
        HttpResponse<String> response = send("GET", "/courses", subject("alice"));

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(1, body.get("rowCount").asInt(), response.body());
        assertEquals("C-1", body.get("rows").get(0).get("id").asString());
    }

    @Test
    void readShouldBindTheClaimOverADeclaredClientInputOfTheSameName() throws Exception {
        HttpResponse<String> response = send("GET", "/courses?staff_id=bob", subject("alice"));

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(1, body.get("rowCount").asInt(), response.body());
        assertEquals("C-1", body.get("rows").get(0).get("id").asString(),
                "#998: the claim, not the client's query value, reaches the procedure");
    }

    @Test
    void readShouldRefuseTheCallRatherThanBindTheClientValueWhenTheClaimIsMissing()
            throws Exception {
        HttpResponse<String> response = send("GET", "/courses?staff_id=bob",
                token(new JWTClaimsSet.Builder()));

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().contains("auth.claims.sub"), response.body());
    }

    @Test
    void writeShouldRecordTheCallerSubjectAsABindVariable() throws Exception {
        HttpResponse<String> response = send("POST", "/courses/C-1/approvals", subject("alice"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("C-1:alice"), approvals());
    }

    @Test
    void writeShouldRefuseTheCallBeforeTheDatabaseWhenTheClaimIsMissing() throws Exception {
        HttpResponse<String> response = send("POST", "/courses/C-1/approvals",
                token(new JWTClaimsSet.Builder()));

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().contains("auth.claims.sub"), response.body());
        assertTrue(approvals().isEmpty(), "#998: no write may run without the caller's identity");
    }

    private List<String> approvals() throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(url);
                Statement query = connection.createStatement();
                ResultSet result = query.executeQuery("select course, staff from approvals")) {
            while (result.next()) {
                rows.add(result.getString(1) + ":" + result.getString(2));
            }
        }
        return rows;
    }

    private String subject(String subject) throws Exception {
        return token(new JWTClaimsSet.Builder().subject(subject));
    }

    private String token(JWTClaimsSet.Builder claims) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                claims.issuer(issuer)
                        .audience("http://127.0.0.1:" + port + "/api")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private HttpResponse<String> send(String method, String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method(method, "POST".equals(method) ? HttpRequest.BodyPublishers.ofString("{}")
                        : HttpRequest.BodyPublishers.noBody())
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
