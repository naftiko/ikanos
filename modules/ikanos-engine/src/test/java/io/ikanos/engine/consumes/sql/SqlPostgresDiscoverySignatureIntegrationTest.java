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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * {@code discovery: verify} against PostgreSQL, which picks a function by the types of its
 * arguments: a declared input whose bound type no overload takes fails the start-up, naming the
 * input, both types and the {@code sqlType} that fixes it, instead of failing the first call.
 */
class SqlPostgresDiscoverySignatureIntegrationTest {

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
            ddl.execute("create function score(n int) returns int language sql"
                    + " as $$ select n $$");
            ddl.execute("create function score(label varchar, n int) returns int language sql"
                    + " as $$ select n $$");
            ddl.execute("create function tagged(payload json) returns text language sql"
                    + " as $$ select payload::text $$");
            ddl.execute("create function open_orders(status text) returns refcursor"
                    + " language plpgsql as $$ declare c refcursor; begin"
                    + " open c for select status; return c; end $$");
            // procedures that share a name with a function, in another schema and in the same
            // one: the function is still called with select * from, which drops OUT arguments
            ddl.execute("create schema archive");
            ddl.execute("create procedure archive.open_orders() language sql as $$ select 1 $$");
            ddl.execute("create procedure course_length(a int, b int) language sql"
                    + " as $$ select 1 $$");
            ddl.execute("create procedure bump(in a int, inout b int) language plpgsql"
                    + " as $$ begin b := a + b; end $$");
            ddl.execute("create procedure course_total(in course varchar, out total int)"
                    + " language plpgsql as $$ begin total := length(course); end $$");
            ddl.execute("create function course_length(out total int, course varchar)"
                    + " language sql as $$ select length(course) $$");
            ddl.execute("create function split_first(out head text, whole text)"
                    + " language sql as $$ select split_part(whole, ' ', 1) $$");
            ddl.execute("create function today_count() returns int language sql"
                    + " as $$ select 1 $$");
            ddl.execute("create type mood as enum ('calm', 'busy')");
            ddl.execute("create function feel(m mood) returns text language sql"
                    + " as $$ select m::text $$");
            ddl.execute("create function on_day(day date) returns text language sql"
                    + " as $$ select day::text $$");
            ddl.execute("create function since(moment timestamptz) returns text language sql"
                    + " as $$ select moment::text $$");
            ddl.execute("create function course_name(course varchar, out label text)"
                    + " language sql as $$ select course $$");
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

    private void start(String function, String urlQuery, String parameters) throws Exception {
        String url = "jdbc:postgresql://localhost:" + server.getPort()
                + "/postgres?user=postgres" + urlQuery;
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: rules
                discovery: verify
                connection:
                  url: "%s"
                procedures:
                  call-it:
                    description: Calls a function.
                    storedProcedure: %s
                    readOnly: true
                %s
                """.formatted(url, function, parameters.indent(4)), ClientSpec.class);
        adapter = new SqlClientAdapter(null, spec);
        adapter.start();
    }

    private JsonNode call(Map<String, Object> parameters) throws Exception {
        return adapter.prepare("call-it", parameters).invoke().document();
    }

    private IllegalStateException failedStart(String function, String parameters) {
        return assertThrows(IllegalStateException.class, () -> start(function, "", parameters));
    }

    private static void assertMentions(String message, String... parts) {
        for (String part : parts) {
            assertTrue(message.contains(part), "expected '" + part + "' in: " + message);
        }
    }

    @Test
    void startShouldPassWhenEachInputHasTheTypeTheFunctionTakes() {
        assertDoesNotThrow(() -> start("course_status", "", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: integer, position: 2 }
                """));
    }

    @Test
    void startShouldPassWhenAnIntegerInputWidensToABigintParameter() {
        assertDoesNotThrow(() -> start("dose_total", "", """
                inputParameters:
                  course: { type: string, position: 1 }
                  micro_gray: { type: integer, position: 2 }
                """));
    }

    @Test
    void startShouldFailWhenABigintSqlTypeMeetsAnIntParameter() {
        IllegalStateException e = failedStart("course_status", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: integer, position: 2, sqlType: BIGINT }
                """);

        assertMentions(e.getMessage(), "procedure 'call-it'", "course_status", "'fraction'",
                "BIGINT", "int4", "sqlType: INTEGER");
    }

    @Test
    void startShouldFailWhenANumberInputMeetsAnIntParameter() {
        IllegalStateException e = failedStart("course_status", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: number, position: 2 }
                """);

        assertMentions(e.getMessage(), "'fraction'", "NUMERIC", "sqlType: INTEGER");
    }

    @Test
    void startShouldFailWhenAStringInputMeetsAnIntParameter() {
        IllegalStateException e = failedStart("course_status", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: string, position: 2 }
                """);

        assertMentions(e.getMessage(), "'fraction'", "VARCHAR", "sqlType: INTEGER");
    }

    @Test
    void startShouldPassAStringInputWhenStringsAreSentUntyped() {
        // with stringtype=unspecified, PostgreSQL types the string from the parameter it fills
        assertDoesNotThrow(() -> start("course_status", "&stringtype=unspecified", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: string, position: 2 }
                """));
    }

    @Test
    void startShouldFailWhenTheProcedureDeclaresMoreParametersThanTheFunctionTakes() {
        IllegalStateException e = failedStart("course_status", """
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: integer, position: 2 }
                  extra: { type: string, position: 3 }
                """);

        assertMentions(e.getMessage(), "procedure 'call-it'", "course_status", "takes 2",
                "declares 3");
    }

    @Test
    void startShouldPassWhenADateInputMeetsADateParameter() {
        assertDoesNotThrow(() -> start("on_day", "", """
                inputParameters:
                  day: { type: string, position: 1, sqlType: DATE }
                """));
    }

    @Test
    void startShouldFailWhenATimestampInputMeetsADateParameter() {
        IllegalStateException e = failedStart("on_day", """
                inputParameters:
                  day: { type: string, position: 1, sqlType: TIMESTAMP }
                """);

        assertMentions(e.getMessage(), "'day'", "TIMESTAMP", "date", "sqlType: DATE");
    }

    @Test
    void startShouldSuggestTheTimeZoneTypeForATimestamptzParameter() {
        IllegalStateException e = failedStart("since", """
                inputParameters:
                  moment: { type: string, position: 1 }
                """);

        assertMentions(e.getMessage(), "'moment'", "timestamptz",
                "sqlType: TIMESTAMP_WITH_TIMEZONE");
    }

    @Test
    void startShouldFailWhenAStringInputMeetsAnEnumParameter() {
        IllegalStateException e = failedStart("feel", """
                inputParameters:
                  m: { type: string, position: 1 }
                """);

        assertMentions(e.getMessage(), "'m'", "mood", "sqlType: OTHER");
    }

    @Test
    void startShouldPassAnUntypedStringInputToAnEnumParameter() {
        assertDoesNotThrow(() -> start("feel", "", """
                inputParameters:
                  m: { type: string, position: 1, sqlType: OTHER }
                """));
    }

    @Test
    void startShouldNotCountAnOutPositionFilledFromTheReturnedCursor() {
        assertDoesNotThrow(() -> start("open_orders", "", """
                inputParameters:
                  status: { type: string, position: 1 }
                outParameters:
                  orders: { position: 2, sqlType: OTHER }
                """));
    }

    @Test
    void startShouldCountTheOutArgumentOfAProcedure() throws Exception {
        // a CALL passes a procedure's OUT argument: binding a value there makes two inputs,
        // which only pass when the OUT argument counts
        start("course_total", "&escapeSyntaxCallMode=callIfNoReturn", """
                inputParameters:
                  course: { type: string, position: 1 }
                  total: { type: integer, position: 2 }
                outParameters:
                  total: { position: 2, sqlType: INTEGER }
                """);

        assertEquals(4, call(Map.of("course", "abcd", "total", 0)).get("out").get("total")
                .asInt());
    }

    @Test
    void startShouldPassAnOutOnlyPositionOfAProcedure() throws Exception {
        // pgjdbc sends the OUT-only position as void, which a CALL accepts for total
        start("course_total", "&escapeSyntaxCallMode=callIfNoReturn", """
                inputParameters:
                  course: { type: string, position: 1 }
                outParameters:
                  total: { position: 2, sqlType: INTEGER }
                """);

        assertEquals(4, call(Map.of("course", "abcd")).get("out").get("total").asInt());
    }

    @Test
    void startShouldMatchAnInputPastAFunctionOutArgumentByRank() throws Exception {
        // PostgreSQL leaves the OUT argument out: the one input fills course, not total
        start("course_length", "", """
                inputParameters:
                  course: { type: string, position: 1 }
                """);

        assertEquals(4, call(Map.of("course", "abcd")).get("rows").get(0).get("total").asInt());
    }

    @Test
    void startShouldPassAnInoutArgumentOfAProcedure() {
        assertDoesNotThrow(() -> start("bump", "&escapeSyntaxCallMode=callIfNoReturn", """
                inputParameters:
                  a: { type: integer, position: 1 }
                  b: { type: integer, position: 2 }
                outParameters:
                  b: { position: 2, sqlType: INTEGER }
                """));
    }

    @Test
    void startShouldFailAProcedureCalledWithMoreArgumentsThanItTakes() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> start("bump",
                "&escapeSyntaxCallMode=callIfNoReturn", """
                inputParameters:
                  a: { type: integer, position: 1 }
                  b: { type: integer, position: 2 }
                  c: { type: integer, position: 3 }
                """));

        assertMentions(e.getMessage(), "bump(int4, int4)", "takes 2 parameters");
    }

    @Test
    void startShouldCompareAnInputPastAFunctionOutArgument() {
        // PostgreSQL leaves the OUT argument out: the input at position 2 fills whole
        IllegalStateException e = failedStart("split_first", """
                outParameters:
                  head: { position: 1, sqlType: VARCHAR }
                inputParameters:
                  whole: { type: integer, position: 2 }
                """);

        assertMentions(e.getMessage(), "'whole'", "INTEGER", "text", "sqlType: VARCHAR");
    }

    @Test
    void startShouldPassAnInputPastAFunctionOutArgument() throws Exception {
        // pgjdbc sends the OUT position as void, which PostgreSQL drops: whole fills whole
        start("split_first", "", """
                outParameters:
                  head: { position: 1, sqlType: VARCHAR }
                inputParameters:
                  whole: { type: string, position: 2 }
                """);

        assertEquals("first", call(Map.of("whole", "first second")).get("out").get("head")
                .asString());
    }

    @Test
    void startShouldFailAnInputToAFunctionThatTakesNone() {
        IllegalStateException e = failedStart("today_count", """
                inputParameters:
                  day: { type: string, position: 1 }
                """);

        assertMentions(e.getMessage(), "today_count()", "takes 0 parameters");
    }

    @Test
    void startShouldPassWhenOneOverloadMatches() {
        assertDoesNotThrow(() -> start("score", "", """
                inputParameters:
                  label: { type: string, position: 1 }
                  n: { type: integer, position: 2 }
                """));
    }

    @Test
    void startShouldNameEveryOverloadWhenNoneMatches() {
        IllegalStateException e = failedStart("score", """
                inputParameters:
                  n: { type: number, position: 1 }
                """);

        assertMentions(e.getMessage(), "score(int4)", "score(varchar, int4)", "'n'",
                "sqlType: INTEGER");
    }

    @Test
    void startShouldNotCompareATypeTheDriverReportsAsOther() {
        assertDoesNotThrow(() -> start("tagged", "", """
                inputParameters:
                  payload: { type: string, position: 1, sqlType: OTHER }
                """));
    }

    @Test
    void startShouldCountAnOutParameterOfTheFunction() {
        assertDoesNotThrow(() -> start("course_name", "", """
                inputParameters:
                  course: { type: string, position: 1 }
                outParameters:
                  label: { position: 2, sqlType: VARCHAR }
                """));
    }
}
