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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * A procedure's declared row count, {@code rows: one | optional | many} (#1547), against an
 * in-process HSQLDB database: {@code one} with no row is {@code 404} and the outcome
 * {@code not-found}; more rows than declared is {@code 502}; {@code many} keeps today's
 * behavior.
 */
class SqlRowCountTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private String url;
    private Connection keepAlive;
    private SqlClientAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute("create table commands (id varchar(10) primary key, kind varchar(10),"
                    + " status varchar(10))");
            ddl.execute("insert into commands values ('c1', 'single', 'new')");
            ddl.execute("insert into commands values ('c2', 'double', 'new')");
            ddl.execute("insert into commands values ('c3', 'double', 'new')");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        try (Statement shutdown = keepAlive.createStatement()) {
            shutdown.execute("shutdown");
        }
        keepAlive.close();
    }

    private SqlClientAdapter started(String rows) throws Exception {
        String declared = rows != null ? "rows: " + rows : "";
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: rules
                connection:
                  url: "%s"
                  username: SA
                  password: ""
                procedures:
                  by-kind:
                    description: The commands of one kind.
                    statement: select id from commands where kind = {{kind}}
                    %s
                    inputParameters:
                      kind: { type: string }
                  close-kind:
                    description: Closes the commands of one kind.
                    readOnly: false
                    statement: update commands set status = 'closed' where kind = {{kind}}
                    %s
                    inputParameters:
                      kind: { type: string }
                """.formatted(url, declared, declared), ClientSpec.class);
        adapter = new SqlClientAdapter(null, spec);
        adapter.start();
        return adapter;
    }

    private ConsumedResult byKind(String kind) throws Exception {
        return adapter.prepare("by-kind", Map.of("kind", kind)).invoke();
    }

    @Test
    void oneShouldAnswerNotFoundWhenNoRowComesBack() throws Exception {
        started("one");

        ConsumedResult result = byKind("none");

        assertEquals(404, result.status());
        assertEquals(StepOutcomes.NOT_FOUND, StepOutcomes.of(result));
        assertTrue(result.callerFacing());
        assertEquals("No row matches the request", result.publicReason());
        assertFalse(result.hasBody());
    }

    @Test
    void oneShouldSucceedWithOneRow() throws Exception {
        started("one");

        ConsumedResult result = byKind("single");

        assertEquals(200, result.status());
        assertEquals("c1", result.document().get("rows").get(0).get("ID").asString());
    }

    @Test
    void oneShouldFailWithBadGatewayWhenSeveralRowsComeBack() throws Exception {
        started("one");

        ConsumedResult result = byKind("double");

        assertEquals(502, result.status());
        assertEquals("failure", StepOutcomes.of(result));
        assertFalse(result.callerFacing());
    }

    @Test
    void optionalShouldSucceedWithNoRow() throws Exception {
        started("optional");

        ConsumedResult result = byKind("none");

        assertEquals(200, result.status());
        assertEquals(0, result.document().get("rowCount").asInt());
    }

    @Test
    void optionalShouldSucceedWithOneRow() throws Exception {
        started("optional");

        assertEquals(200, byKind("single").status());
    }

    @Test
    void optionalShouldFailWithBadGatewayWhenSeveralRowsComeBack() throws Exception {
        started("optional");

        assertEquals(502, byKind("double").status());
    }

    @Test
    void manyShouldSucceedWithAnyNumberOfRows() throws Exception {
        started("many");

        assertEquals(200, byKind("none").status());
        assertEquals(200, byKind("single").status());
        assertEquals(200, byKind("double").status());
    }

    @Test
    void anUndeclaredRowCountShouldKeepAnEmptyResultASuccess() throws Exception {
        started(null);

        ConsumedResult result = byKind("none");

        assertEquals(200, result.status());
        assertEquals(StepOutcomes.SUCCESS, StepOutcomes.of(result));
    }

    @Test
    void aWriteThatBreaksItsRowCountShouldRollBack() throws Exception {
        started("one");

        ConsumedResult result = adapter.prepare("close-kind", Map.of("kind", "single"))
                .invoke();

        assertEquals(404, result.status(), "an UPDATE without RETURNING returns no row");
        try (Statement read = keepAlive.createStatement();
                ResultSet rows = read.executeQuery(
                        "select status from commands where id = 'c1'")) {
            assertTrue(rows.next());
            assertEquals("new", rows.getString(1), "the update was rolled back");
        }
    }

    @Test
    void constructorShouldRefuseAnUnknownRowCount() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> started("several"));

        assertTrue(e.getMessage().contains("rows: 'several'"), e.getMessage());
    }
}
