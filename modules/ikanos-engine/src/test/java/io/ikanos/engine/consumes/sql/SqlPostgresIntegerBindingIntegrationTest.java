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
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * {@code type: integer} inputs against PostgreSQL, which picks a function overload by the types
 * of its arguments: an {@code int} argument must be bound as INTEGER to find a function declared
 * with {@code int}, and INTEGER still reaches a {@code bigint} parameter by implicit widening.
 */
class SqlPostgresIntegerBindingIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private static EmbeddedPostgres server;

    private SqlClientAdapter adapter;

    @BeforeAll
    static void startServer() throws Exception {
        server = EmbeddedPostgres.builder().start();
        try (Connection connection = server.getPostgresDatabase().getConnection();
                Statement ddl = connection.createStatement()) {
            ddl.execute("create function course_status(course varchar, fraction int)"
                    + " returns text language sql as $$ select course || ':' || fraction $$");
            ddl.execute("create function dose_total(course varchar, micro_gray bigint)"
                    + " returns text language sql as $$ select course || ':' || micro_gray $$");
        }
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    @AfterEach
    void stopAdapter() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
    }

    private JsonNode call(String function, String sqlType, Map<String, Object> parameters)
            throws Exception {
        String url = "jdbc:postgresql://localhost:" + server.getPort()
                + "/postgres?user=postgres";
        String n = function.equals("course_status") ? "fraction" : "micro_gray";
        String sqlTypeKey = sqlType != null ? ", sqlType: " + sqlType : "";
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: rules
                connection:
                  url: "%s"
                procedures:
                  call-it:
                    description: Calls a function taking a varchar and an integer.
                    storedProcedure: %s
                    readOnly: true
                    inputParameters:
                      course: { type: string, position: 1 }
                      %s: { type: integer, position: 2%s }
                """.formatted(url, function, n, sqlTypeKey), ClientSpec.class);
        adapter = new SqlClientAdapter(null, spec);
        adapter.start();
        return adapter.prepare("call-it", parameters).invoke().document();
    }

    private static String firstValue(JsonNode document) {
        return document.get("rows").get(0).values().iterator().next().asString();
    }

    @Test
    void integerInputShouldFindAFunctionDeclaredWithInt() throws Exception {
        JsonNode document = call("course_status", null,
                Map.of("course", "C-1", "fraction", 12));

        assertEquals("C-1:12", firstValue(document), document.toString());
    }

    @Test
    void integerInputShouldReachABigintParameterByWidening() throws Exception {
        JsonNode document = call("dose_total", null,
                Map.of("course", "C-1", "micro_gray", 12));

        assertEquals("C-1:12", firstValue(document), document.toString());
    }

    @Test
    void integerInputShouldBindAValuePastTheIntRangeAsBigint() throws Exception {
        JsonNode document = call("dose_total", null,
                Map.of("course", "C-1", "micro_gray", "5000000000"));

        assertEquals("C-1:5000000000", firstValue(document), document.toString());
    }

    @Test
    void bigintSqlTypeShouldStillBindAsBigint() throws Exception {
        JsonNode document = call("dose_total", "BIGINT",
                Map.of("course", "C-1", "micro_gray", 12));

        assertEquals("C-1:12", firstValue(document), document.toString());
    }
}
