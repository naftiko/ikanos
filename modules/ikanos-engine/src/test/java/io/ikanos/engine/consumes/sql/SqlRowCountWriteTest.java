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

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * A write that declares its row count, {@code rows: one} on an {@code UPDATE ... RETURNING}
 * (#1547), against SQLite: the load accepts it, one returned row commits, no row is
 * {@code 404} and several rows are {@code 502}, both rolled back.
 */
class SqlRowCountWriteTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    @TempDir
    Path dir;

    private String url;
    private SqlClientAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:sqlite:" + dir.resolve("commands.db").toString().replace('\\', '/');
        try (Connection connection = DriverManager.getConnection(url);
                Statement ddl = connection.createStatement()) {
            ddl.execute("create table commands (id text primary key, kind text, status text)");
            ddl.execute("insert into commands values ('c1', 'single', 'new')");
            ddl.execute("insert into commands values ('c2', 'double', 'new')");
            ddl.execute("insert into commands values ('c3', 'double', 'new')");
        }
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: rules
                connection:
                  url: "%s"
                procedures:
                  close-kind:
                    description: Closes the command of one kind.
                    readOnly: false
                    rows: one
                    statement: update commands set status = 'closed' where kind = {{kind}} returning id
                    inputParameters:
                      kind: { type: string }
                """.formatted(url), ClientSpec.class);
        adapter = new SqlClientAdapter(null, spec);
        adapter.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
    }

    private ConsumedResult close(String kind) throws Exception {
        return adapter.prepare("close-kind", Map.of("kind", kind)).invoke();
    }

    private int closed() throws Exception {
        try (Connection connection = DriverManager.getConnection(url);
                Statement query = connection.createStatement();
                ResultSet rows = query.executeQuery(
                        "select count(*) from commands where status = 'closed'")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    @Test
    void oneShouldCommitAWriteThatReturnsOneRow() throws Exception {
        ConsumedResult result = close("single");

        assertEquals(200, result.status());
        assertEquals("c1", result.document().get("rows").get(0).get("id").asString());
        assertEquals(1, closed());
    }

    @Test
    void oneShouldAnswerNotFoundForAWriteThatReturnsNoRow() throws Exception {
        ConsumedResult result = close("none");

        assertEquals(404, result.status());
        assertEquals(StepOutcomes.NOT_FOUND, StepOutcomes.of(result));
        assertTrue(result.callerFacing());
        assertEquals(0, closed());
    }

    @Test
    void oneShouldRollBackAWriteThatReturnsSeveralRows() throws Exception {
        ConsumedResult result = close("double");

        assertEquals(502, result.status());
        assertFalse(result.callerFacing());
        assertEquals(0, closed(), "The write that broke its row count is rolled back");
    }
}
