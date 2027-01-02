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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.sql.SqlSignature.Parameter;
import io.ikanos.engine.consumes.sql.SqlSignature.Result;
import io.ikanos.engine.consumes.sql.SqlSignature.Signature;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The comparison of declared stored procedure inputs with the parameters a database reports, as
 * {@code discovery: verify} runs it ({@link SqlSignature}).
 */
class SqlSignatureTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private static final Set<Integer> PROCEDURE_NOT_PARAMETERS = Set.of(
            DatabaseMetaData.procedureColumnReturn, DatabaseMetaData.procedureColumnResult);

    private static SqlClientAdapter.Procedure procedure(String parameters) throws Exception {
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: rules
                connection: { url: "jdbc:hsqldb:mem:x" }
                procedures:
                  call-it:
                    description: Calls a function.
                    storedProcedure: course_status
                    readOnly: true
                %s
                """.formatted(parameters.indent(4)), ClientSpec.class);
        return SqlClientAdapter.buildProcedures(spec, SqlStatement.Dialect.STANDARD)
                .get("call-it");
    }

    private static final String STRING_AND_INTEGER = """
            inputParameters:
              course: { type: string, position: 1 }
              fraction: { type: integer, position: 2 }
            """;

    private static Signature courseStatus(int secondType, String secondName) {
        return new Signature("public.course_status", List.of(
                new Parameter(1, Types.VARCHAR, "varchar"),
                new Parameter(2, secondType, secondName)));
    }

    private static Result onPostgres(String parameters, Signature... signatures)
            throws Exception {
        return SqlSignature.compare(procedure(parameters), "course_status", List.of(signatures),
                true, false);
    }

    private static Result elsewhere(String parameters, Signature... signatures)
            throws Exception {
        return SqlSignature.compare(procedure(parameters), "course_status", List.of(signatures),
                false, false);
    }

    @Test
    void compareShouldMatchWhenEachInputHasTheReportedType() throws Exception {
        assertEquals(Result.MATCH,
                onPostgres(STRING_AND_INTEGER, courseStatus(Types.INTEGER, "int4")));
    }

    @Test
    void compareShouldFailABigintInputAgainstAnIntParameterOnPostgres() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER.replace("position: 2 }",
                "position: 2, sqlType: BIGINT }"), courseStatus(Types.INTEGER, "int4"));

        assertEquals("does not match stored procedure public.course_status(varchar, int4): input"
                + " 'fraction' at position 2 is bound as BIGINT where it takes int4; declare"
                + " sqlType: INTEGER on 'fraction'", result.failure());
    }

    @Test
    void compareShouldPassAnIntegerInputAgainstABigintParameter() throws Exception {
        assertEquals(Result.MATCH,
                onPostgres(STRING_AND_INTEGER, courseStatus(Types.BIGINT, "int8")));
    }

    @Test
    void compareShouldFailAnIntegerInputAgainstASmallintParameterOnPostgres() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER, courseStatus(Types.SMALLINT, "int2"));

        assertTrue(result.failure().contains("sqlType: SMALLINT"), result.failure());
    }

    @Test
    void compareShouldPassAnIntegerInputAgainstANumericParameter() throws Exception {
        assertEquals(Result.MATCH,
                onPostgres(STRING_AND_INTEGER, courseStatus(Types.NUMERIC, "numeric")));
    }

    @Test
    void compareShouldFailANumberInputAgainstAnIntParameterOnPostgres() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER.replace("type: integer", "type: number"),
                courseStatus(Types.INTEGER, "int4"));

        assertTrue(result.failure().contains("bound as NUMERIC"), result.failure());
    }

    @Test
    void compareShouldFailADoubleInputAgainstARealParameterOnPostgres() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER.replace("type: integer",
                "type: number, sqlType: DOUBLE"), courseStatus(Types.REAL, "float4"));

        assertTrue(result.failure().contains("sqlType: REAL"), result.failure());
    }

    @Test
    void compareShouldPassAStringInputAgainstAnyStringType() throws Exception {
        Signature text = new Signature("public.course_status", List.of(
                new Parameter(1, Types.CHAR, "bpchar"), new Parameter(2, Types.INTEGER, "int4")));

        assertEquals(Result.MATCH, onPostgres(STRING_AND_INTEGER, text));
    }

    @Test
    void compareShouldFailAStringInputAgainstAnIntParameterOnPostgres() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER.replace("type: integer", "type: string"),
                courseStatus(Types.INTEGER, "int4"));

        assertTrue(result.failure().contains("bound as VARCHAR"), result.failure());
    }

    @Test
    void compareShouldPassAStringInputWhenStringsAreSentUntyped() throws Exception {
        Result result = SqlSignature.compare(
                procedure(STRING_AND_INTEGER.replace("type: integer", "type: string")),
                "course_status", List.of(courseStatus(Types.INTEGER, "int4")), true, true);

        assertEquals(Result.MATCH, result);
    }

    @Test
    void compareShouldNotCompareAParameterReportedAsOther() throws Exception {
        assertEquals(Result.MATCH,
                onPostgres(STRING_AND_INTEGER, courseStatus(Types.OTHER, "json")));
    }

    private static final String DATE_INPUT = STRING_AND_INTEGER.replace("type: integer",
            "type: string, sqlType: DATE");

    @Test
    void compareShouldFailADateInputAgainstATextParameterOnPostgres() throws Exception {
        // pgjdbc binds a LocalDate as date, which PostgreSQL does not cast to text implicitly
        Result result = onPostgres(DATE_INPUT, courseStatus(Types.VARCHAR, "text"));

        assertTrue(result.failure().contains("bound as DATE where it takes text"),
                result.failure());
    }

    @Test
    void compareShouldPassADateInputAgainstATimestamptzParameter() throws Exception {
        assertEquals(Result.MATCH,
                onPostgres(DATE_INPUT, courseStatus(Types.TIMESTAMP, "timestamptz")));
    }

    @Test
    void compareShouldFailATimestampInputAgainstADateParameterOnPostgres() throws Exception {
        Result result = onPostgres(DATE_INPUT.replace("DATE", "TIMESTAMP"),
                courseStatus(Types.DATE, "date"));

        assertTrue(result.failure().contains("sqlType: DATE"), result.failure());
    }

    @Test
    void compareShouldSuggestTheTimeZoneTypeForATimestamptzParameter() throws Exception {
        // pgjdbc reports timestamptz as TIMESTAMP: its type name tells them apart
        Result result = onPostgres(STRING_AND_INTEGER.replace("type: integer", "type: string"),
                courseStatus(Types.TIMESTAMP, "timestamptz"));

        assertTrue(result.failure().contains("sqlType: TIMESTAMP_WITH_TIMEZONE"),
                result.failure());
    }

    private static final String STRING_INPUT = STRING_AND_INTEGER.replace("type: integer",
            "type: string");

    @Test
    void compareShouldFailAStringInputAgainstAnEnumParameterOnPostgres() throws Exception {
        // pgjdbc reports an enum as VARCHAR; PostgreSQL has no implicit cast from varchar to it
        Result result = onPostgres(STRING_INPUT, courseStatus(Types.VARCHAR, "mood"));

        assertTrue(result.failure().contains("where it takes mood; declare sqlType: OTHER"),
                result.failure());
    }

    @Test
    void compareShouldPassAnEnumParameterWhenStringsAreSentUntyped() throws Exception {
        Result result = SqlSignature.compare(procedure(STRING_INPUT), "course_status",
                List.of(courseStatus(Types.VARCHAR, "mood")), true, true);

        assertEquals(Result.MATCH, result);
    }

    @Test
    void compareShouldSuggestTimeForATimetzParameter() throws Exception {
        // pgjdbc cannot bind TIME_WITH_TIMEZONE; time casts to timetz implicitly
        Result result = onPostgres(STRING_INPUT, courseStatus(Types.TIME, "timetz"));

        assertTrue(result.failure().contains("sqlType: TIME on"), result.failure());
    }

    @Test
    void compareShouldSuggestOtherForAByteaParameter() throws Exception {
        // pgjdbc binds a string declared BINARY as varchar
        Result result = onPostgres(STRING_AND_INTEGER, courseStatus(Types.BINARY, "bytea"));

        assertTrue(result.failure().contains("sqlType: OTHER"), result.failure());
    }

    @Test
    void compareShouldSuggestBooleanForABoolParameter() throws Exception {
        // pgjdbc reports bool as BIT
        Result result = onPostgres(STRING_AND_INTEGER, courseStatus(Types.BIT, "bool"));

        assertTrue(result.failure().contains("sqlType: BOOLEAN"), result.failure());
    }

    @Test
    void compareShouldNotCompareABitOrMoneyParameter() throws Exception {
        // pgjdbc reports bit as BIT and money as DOUBLE, which no typed bind reaches
        assertEquals(Result.MATCH, onPostgres(STRING_AND_INTEGER, courseStatus(Types.BIT, "bit")));
        assertEquals(Result.MATCH, onPostgres(STRING_AND_INTEGER,
                courseStatus(Types.DOUBLE, "money")));
    }

    @Test
    void compareShouldBindAnInoutInputAsItsOutType() throws Exception {
        Result result = onPostgres("""
                inputParameters:
                  course: { type: string, position: 1 }
                  fraction: { type: integer, position: 2 }
                outParameters:
                  fraction: { position: 2, sqlType: BIGINT }
                """, courseStatus(Types.INTEGER, "int4"));

        assertTrue(result.failure().contains("bound as BIGINT"), result.failure());
        assertTrue(result.failure().contains("sqlType: INTEGER on 'fraction' and its out"
                + " parameter"), result.failure());
    }

    @Test
    void compareShouldOnlyWarnOfADifferenceElsewhere() throws Exception {
        Result result = elsewhere(STRING_AND_INTEGER, courseStatus(Types.DATE, "DATE"));

        assertNull(result.failure());
        assertTrue(result.warning().contains("sqlType: DATE"), result.warning());
    }

    @Test
    void compareShouldNotWarnElsewhereOfANumberThatFillsAStringParameter() throws Exception {
        assertEquals(Result.MATCH,
                elsewhere(STRING_AND_INTEGER, courseStatus(Types.VARCHAR, "VARCHAR")));
    }

    @Test
    void compareShouldNotFailElsewhereOnAnIntegerWidth() throws Exception {
        assertEquals(Result.MATCH, elsewhere(STRING_AND_INTEGER.replace("position: 2 }",
                "position: 2, sqlType: BIGINT }"), courseStatus(Types.INTEGER, "INTEGER")));
    }

    @Test
    void compareShouldFailMorePositionsThanTheDatabaseListsEverywhere() throws Exception {
        Result result = elsewhere(STRING_AND_INTEGER + "  extra: { type: string, position: 3 }\n",
                courseStatus(Types.INTEGER, "INTEGER"));

        assertTrue(result.failure().contains("takes 2 parameters where the procedure declares 3"),
                result.failure());
    }

    @Test
    void compareShouldAcceptMorePositionsWhenTheLastParameterIsAnArray() throws Exception {
        // the array may be VARIADIC, which takes any number of arguments
        Signature variadic = new Signature("public.course_status", List.of(
                new Parameter(1, Types.VARCHAR, "varchar"),
                new Parameter(2, Types.ARRAY, "_int4")));

        assertEquals(Result.MATCH, onPostgres(
                STRING_AND_INTEGER + "  extra: { type: integer, position: 3 }\n", variadic));
    }

    @Test
    void compareShouldAcceptMorePositionsWhenTheLastParameterIsOther() throws Exception {
        // pgjdbc reports VARIADIC "any" as OTHER
        Signature variadic = new Signature("public.course_status", List.of(
                new Parameter(1, Types.VARCHAR, "varchar"),
                new Parameter(2, Types.OTHER, "any")));

        assertEquals(Result.MATCH, onPostgres(
                STRING_AND_INTEGER + "  extra: { type: integer, position: 3 }\n", variadic));
    }

    @Test
    void compareShouldNotCountAnOutPositionTheReturnValueFillsOnPostgres() throws Exception {
        // pgjdbc sends an OUT-only position as void, and fills it from the returned refcursor
        Signature openOrders = new Signature("public.open_orders",
                List.of(new Parameter(1, Types.VARCHAR, "text")));

        assertEquals(Result.MATCH, onPostgres("""
                inputParameters:
                  status: { type: string, position: 1 }
                outParameters:
                  orders: { position: 2, sqlType: OTHER }
                """, openOrders));
    }

    @Test
    void compareShouldMatchInputsInOrderPastOutParametersOnPostgres() throws Exception {
        Signature outFirst = new Signature("public.course_status", List.of(
                new Parameter(1, Types.INTEGER, "int4", true),
                new Parameter(2, Types.VARCHAR, "varchar")));

        Result result = onPostgres("""
                inputParameters:
                  course: { type: integer, position: 2 }
                outParameters:
                  total: { position: 1, sqlType: INTEGER }
                """, outFirst);

        assertTrue(result.failure().contains("input 'course' at position 2 is bound as INTEGER"
                + " where it takes varchar"), result.failure());
    }

    private static final String INOUT_AT_2 = """
            inputParameters:
              a: { type: integer, position: 1 }
              b: { type: integer, position: 2 }
            outParameters:
              b: { position: 2, sqlType: INTEGER }
            """;

    private static Signature bump() {
        return new Signature("public.bump", List.of(new Parameter(1, Types.INTEGER, "int4"),
                new Parameter(2, Types.INTEGER, "int4", true)));
    }

    @Test
    void compareShouldCountTheOutArgumentsOfAPostgresProcedure() throws Exception {
        // a CALL passes a procedure's OUT arguments: a value bound there (INOUT) is one
        Result result = SqlSignature.compare(procedure(INOUT_AT_2), "bump", List.of(bump()),
                true, false, false);

        assertEquals(Result.MATCH, result);
    }

    @Test
    void compareShouldPassAnOutOnlyPositionOfACall() throws Exception {
        // pgjdbc sends an OUT-only position as void, which a CALL accepts for an OUT argument
        Result result = SqlSignature.compare(procedure("""
                inputParameters:
                  a: { type: integer, position: 1 }
                outParameters:
                  b: { position: 2, sqlType: INTEGER }
                """), "bump", List.of(bump()), true, false, false);

        assertEquals(Result.MATCH, result);
    }

    @Test
    void compareShouldFailAnInputToARoutineThatTakesNone() throws Exception {
        Result result = onPostgres("""
                inputParameters:
                  course: { type: string, position: 1 }
                """, new Signature("public.course_status", List.of()));

        assertTrue(result.failure().contains("takes 0 parameters where the procedure declares 1"),
                result.failure());
    }

    @Test
    void compareShouldAcceptFewerPositionsThanTheDatabaseLists() throws Exception {
        // a trailing parameter may have a default
        assertEquals(Result.MATCH, onPostgres("""
                inputParameters:
                  course: { type: string, position: 1 }
                """, courseStatus(Types.INTEGER, "int4")));
    }

    @Test
    void compareShouldMatchWhenOneOverloadMatches() throws Exception {
        Signature one = new Signature("public.course_status",
                List.of(new Parameter(1, Types.INTEGER, "int4")));

        assertEquals(Result.MATCH, onPostgres(STRING_AND_INTEGER, one,
                courseStatus(Types.INTEGER, "int4")));
    }

    @Test
    void compareShouldDescribeEveryOverloadWhenNoneMatches() throws Exception {
        Signature one = new Signature("public.course_status",
                List.of(new Parameter(1, Types.INTEGER, "int4")));

        Result result = onPostgres(STRING_AND_INTEGER.replace("type: integer", "type: number"),
                one, courseStatus(Types.INTEGER, "int4"));

        assertTrue(result.failure().startsWith("matches none of the 2 signatures of stored"
                + " procedure course_status"), result.failure());
        assertTrue(result.failure().contains("public.course_status(int4): takes 1 parameter"
                + " where the procedure declares 2"), result.failure());
        assertTrue(result.failure().contains("public.course_status(varchar, int4): input"
                + " 'fraction'"), result.failure());
    }

    @Test
    void compareShouldWarnWhenTheDatabaseListsNoParameters() throws Exception {
        Result result = onPostgres(STRING_AND_INTEGER);

        assertNull(result.failure());
        assertNotNull(result.warning());
    }

    @Test
    void compareShouldMatchAProcedureWithoutParametersWhenTheDatabaseListsNone()
            throws Exception {
        assertEquals(Result.MATCH, onPostgres("inputParameters: {}\n"));
    }

    /** A column listing, one map per row; a label a row lacks is an absent column. */
    private static ResultSet columns(List<Map<String, Object>> rows) {
        Iterator<Map<String, Object>> cursor = rows.iterator();
        Map<String, Object>[] current = new Map[1];
        Object[] last = new Object[1];
        return (ResultSet) Proxy.newProxyInstance(SqlSignatureTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "next":
                            current[0] = cursor.hasNext() ? cursor.next() : null;
                            return current[0] != null;
                        case "getString":
                        case "getInt":
                            if (!current[0].containsKey(args[0])) {
                                throw new SQLException("no column " + args[0]);
                            }
                            last[0] = current[0].get(args[0]);
                            if ("getInt".equals(method.getName())) {
                                return last[0] == null ? 0 : ((Number) last[0]).intValue();
                            }
                            return last[0] == null ? null : last[0].toString();
                        case "wasNull":
                            return last[0] == null;
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static Map<String, Object> row(String specific, int direction, int type,
            String typeName, Integer ordinal) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("PROCEDURE_CAT", null);
        row.put("PROCEDURE_SCHEM", "public");
        row.put("PROCEDURE_NAME", "score");
        row.put("COLUMN_TYPE", direction);
        row.put("DATA_TYPE", type);
        row.put("TYPE_NAME", typeName);
        if (ordinal != null) {
            row.put("ORDINAL_POSITION", ordinal);
        }
        if (specific != null) {
            row.put("SPECIFIC_NAME", specific);
        }
        return row;
    }

    @Test
    void signaturesShouldTellOverloadsApartBySpecificName() throws Exception {
        List<Signature> signatures = SqlSignature.signatures(columns(List.of(
                row("score_1", DatabaseMetaData.procedureColumnReturn, Types.INTEGER, "int4", 0),
                row("score_1", DatabaseMetaData.procedureColumnIn, Types.INTEGER, "int4", 1),
                row("score_2", DatabaseMetaData.procedureColumnReturn, Types.INTEGER, "int4", 0),
                row("score_2", DatabaseMetaData.procedureColumnIn, Types.VARCHAR, "varchar", 1),
                row("score_2", DatabaseMetaData.procedureColumnIn, Types.INTEGER, "int4", 2))),
                "PROCEDURE", PROCEDURE_NOT_PARAMETERS, DatabaseMetaData.procedureColumnOut);

        assertEquals(List.of("public.score(int4)", "public.score(varchar, int4)"),
                signatures.stream().map(Signature::display).toList());
    }

    @Test
    void signaturesShouldListARoutineThatTakesNoParameters() throws Exception {
        List<Signature> signatures = SqlSignature.signatures(columns(List.of(
                row("score_0", DatabaseMetaData.procedureColumnReturn, Types.INTEGER, "int4",
                        0))),
                "PROCEDURE", PROCEDURE_NOT_PARAMETERS, DatabaseMetaData.procedureColumnOut);

        assertEquals(List.of("public.score()"),
                signatures.stream().map(Signature::display).toList());
    }

    @Test
    void signaturesShouldStartAnOverloadWhenAPositionComesAgainWithoutSpecificName()
            throws Exception {
        List<Signature> signatures = SqlSignature.signatures(columns(List.of(
                row(null, DatabaseMetaData.procedureColumnIn, Types.INTEGER, "int4", 1),
                row(null, DatabaseMetaData.procedureColumnIn, Types.VARCHAR, "varchar", 1),
                row(null, DatabaseMetaData.procedureColumnIn, Types.INTEGER, "int4", 2))),
                "PROCEDURE", PROCEDURE_NOT_PARAMETERS, DatabaseMetaData.procedureColumnOut);

        assertEquals(List.of("public.score(int4)", "public.score(varchar, int4)"),
                signatures.stream().map(Signature::display).toList());
    }

    @Test
    void signaturesShouldNumberParametersInOrderWithoutOrdinalPosition() throws Exception {
        List<Signature> signatures = SqlSignature.signatures(columns(List.of(
                row("s", DatabaseMetaData.procedureColumnIn, Types.VARCHAR, "VARCHAR", null),
                row("s", DatabaseMetaData.procedureColumnOut, Types.INTEGER, "INTEGER", null))),
                "PROCEDURE", PROCEDURE_NOT_PARAMETERS, DatabaseMetaData.procedureColumnOut);

        assertEquals(2, signatures.get(0).at(2).position());
        assertEquals(Types.INTEGER, signatures.get(0).at(2).jdbcType());
    }

    @Test
    void readShouldAskForFunctionColumnsWhenProcedureColumnsListNothing() throws Exception {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("FUNCTION_CAT", null);
        function.put("FUNCTION_SCHEM", "HR");
        function.put("FUNCTION_NAME", "SCORE");
        function.put("COLUMN_TYPE", DatabaseMetaData.functionColumnIn);
        function.put("DATA_TYPE", Types.INTEGER);
        function.put("TYPE_NAME", "INTEGER");
        DatabaseMetaData catalog = (DatabaseMetaData) Proxy.newProxyInstance(
                SqlSignatureTest.class.getClassLoader(), new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getProcedureColumns" -> columns(List.of());
                    case "getFunctionColumns" -> columns(List.of(function));
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        List<Signature> signatures = SqlSignature.read(catalog, null, "HR", "SCORE", true);

        assertEquals(List.of("HR.SCORE(INTEGER)"),
                signatures.stream().map(Signature::display).toList());
    }
}
