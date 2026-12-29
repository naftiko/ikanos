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

import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.ikanos.spec.InputParameterSpec;

/**
 * The parameters a database reports for a stored procedure ({@code getProcedureColumns}, else
 * {@code getFunctionColumns}), compared at start-up with the inputs a procedure declares, so that a
 * call that cannot reach the procedure fails {@code discovery: verify} instead of its first call.
 *
 * <p>A declared input is compared as the JDBC type {@link SqlBind} binds it as: its
 * {@code sqlType}, the {@code OUT} type of an {@code INOUT} parameter, or the type of its JSON
 * {@code type} ({@code integer} as INTEGER, {@code number} as NUMERIC, {@code boolean} as BOOLEAN,
 * {@code string} as VARCHAR). An input with no such type, and a parameter the driver reports with a
 * type outside the plain number, string, boolean, date and time and binary families (such as
 * {@code OTHER} for a PostgreSQL {@code json}), are not compared.</p>
 *
 * <p>How strict the comparison is depends on the database:</p>
 * <ul>
 *   <li><b>PostgreSQL</b> picks a function by the types of its arguments and casts them implicitly
 *       only up the number ladder ({@code smallint} to {@code integer} to {@code bigint} to
 *       {@code numeric}, then {@code real} to {@code double precision}) and between string types,
 *       and up the date and time ladder ({@code date} to {@code timestamp} to
 *       {@code timestamptz}, {@code time} to {@code timetz}), so any other difference fails the
 *       call: it fails the start-up. {@code timestamptz} and {@code timetz}, which pgjdbc reports
 *       as TIMESTAMP and TIME, are told apart by their type name, and so is an enum, which
 *       pgjdbc reports as VARCHAR and no typed argument reaches: it takes a string sent untyped
 *       ({@code sqlType: OTHER}, or {@code stringtype=unspecified}). Binary inputs are not
 *       compared, nor are strings when the connection sends them untyped.</li>
 *   <li><b>Other databases</b> convert a bound value to the type of the parameter it fills, so a
 *       difference only fails some calls: one between numbers or booleans, dates and times, and
 *       binary values is logged as a warning and does not stop the start-up.</li>
 * </ul>
 *
 * <p>Everywhere, a procedure that declares more positions than the database lists parameters
 * fails: the call would pass too many arguments, unless the last one is an array or a type the
 * driver cannot describe, which may be {@code VARIADIC}. Fewer is accepted, as trailing
 * parameters may have defaults. For a PostgreSQL function (one that {@code getProcedures} does
 * not list: from PostgreSQL 11, pgjdbc lists only procedures there; before, every routine is
 * taken as a function), which PostgreSQL picks leaving its {@code OUT} arguments out (pgjdbc
 * sends an {@code OUT}-only position as {@code void}, and fills it from the result, such as a
 * returned {@code refcursor}), the inputs are counted against the parameters that are not
 * {@code OUT}, and compared with them in order. A {@code CALL} to a procedure passes its
 * {@code OUT} arguments, so they count there. Overloads are signatures with the same name: one
 * that matches is enough, and when none does the failure describes each. A database that lists
 * no rows for the procedure's parameters, nor a return value, gets a warning, not a
 * failure.</p>
 */
final class SqlSignature {

    /** The families a JDBC type falls into for the comparison. */
    enum Family {
        INTEGER, EXACT, APPROXIMATE, BOOLEAN, CHARACTER, DATE, TIME, TIMESTAMP, BINARY, UNKNOWN;

        /** @return the group of families that other databases convert between */
        String group() {
            return switch (this) {
                case INTEGER, EXACT, APPROXIMATE, BOOLEAN -> "number";
                case DATE, TIME, TIMESTAMP -> "temporal";
                case CHARACTER -> "character";
                case BINARY -> "binary";
                case UNKNOWN -> "unknown";
            };
        }
    }

    /**
     * One parameter the database reports.
     *
     * @param position the 1-based position in the call
     * @param jdbcType the {@link Types} code the driver reports
     * @param typeName the database's own name for the type, may be null
     * @param outOnly whether the database lists it as an {@code OUT} parameter
     */
    record Parameter(int position, int jdbcType, String typeName, boolean outOnly) {

        Parameter(int position, int jdbcType, String typeName) {
            this(position, jdbcType, typeName, false);
        }

        String display() {
            return typeName != null && !typeName.isBlank() ? typeName : jdbcName(jdbcType);
        }
    }

    /**
     * One signature of a stored procedure: one overload, in one schema.
     *
     * @param name the procedure name, qualified by its schema when the driver reports one
     * @param parameters the parameters, by position
     */
    record Signature(String name, List<Parameter> parameters) {

        String display() {
            StringBuilder text = new StringBuilder(name).append('(');
            for (int i = 0; i < parameters.size(); i++) {
                text.append(i == 0 ? "" : ", ").append(parameters.get(i).display());
            }
            return text.append(')').toString();
        }

        Parameter at(int position) {
            for (Parameter parameter : parameters) {
                if (parameter.position() == position) {
                    return parameter;
                }
            }
            return null;
        }
    }

    /**
     * What a comparison found.
     *
     * @param failure why the procedure cannot be called, or {@code null}
     * @param warning a difference that does not stop the start-up, or {@code null}
     */
    record Result(String failure, String warning) {

        static final Result MATCH = new Result(null, null);
    }

    /** The {@code COLUMN_TYPE} of a {@code getProcedureColumns} row that is not a parameter. */
    private static final Set<Integer> PROCEDURE_NOT_PARAMETERS = Set.of(
            DatabaseMetaData.procedureColumnReturn, DatabaseMetaData.procedureColumnResult);

    /** The {@code COLUMN_TYPE} of a {@code getFunctionColumns} row that is not a parameter. */
    private static final Set<Integer> FUNCTION_NOT_PARAMETERS = Set.of(
            DatabaseMetaData.functionReturn, DatabaseMetaData.functionColumnResult);

    private SqlSignature() {
    }

    /**
     * Read the signatures of a stored procedure, with the arguments its lookup found it with:
     * {@code getProcedureColumns}, then {@code getFunctionColumns} when the first lists nothing and
     * {@code functions} says the driver has it.
     *
     * @return the signatures, empty when the database lists no parameter
     */
    static List<Signature> read(DatabaseMetaData catalog, String inDatabase, String inSchema,
            String pattern, boolean functions) throws SQLException {
        List<Signature> signatures;
        try (ResultSet columns = catalog.getProcedureColumns(inDatabase, inSchema, pattern, "%")) {
            signatures = signatures(columns, "PROCEDURE", PROCEDURE_NOT_PARAMETERS,
                    DatabaseMetaData.procedureColumnOut);
        } catch (SQLFeatureNotSupportedException | AbstractMethodError none) {
            signatures = List.of();
        }
        if (signatures.isEmpty() && functions) {
            try (ResultSet columns = catalog.getFunctionColumns(inDatabase, inSchema, pattern,
                    "%")) {
                signatures = signatures(columns, "FUNCTION", FUNCTION_NOT_PARAMETERS,
                        DatabaseMetaData.functionColumnOut);
            } catch (SQLFeatureNotSupportedException | AbstractMethodError none) {
                // the driver lists functions with getProcedureColumns or not at all
            }
        }
        return signatures;
    }

    /**
     * Group the parameter rows of a column listing into signatures. A row belongs to the
     * signature of its catalog, schema, name and {@code SPECIFIC_NAME}, which tells overloads
     * apart; a driver that reports no specific name starts a new signature when a position comes
     * again. Rows without {@code ORDINAL_POSITION} take their order among the signature's rows.
     *
     * @param prefix {@code PROCEDURE} or {@code FUNCTION}, the prefix of the name columns
     * @param notParameters the {@code COLUMN_TYPE} values of return values and result columns,
     *     which are not parameters but still list a routine that takes none
     * @param outDirection the {@code COLUMN_TYPE} value of an {@code OUT} parameter
     */
    static List<Signature> signatures(ResultSet columns, String prefix,
            Set<Integer> notParameters, int outDirection) throws SQLException {
        Map<String, List<Parameter>> grouped = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Integer> generation = new LinkedHashMap<>();
        while (columns.next()) {
            int direction = columns.getInt("COLUMN_TYPE");
            String schema = optionalString(columns, prefix + "_SCHEM");
            String name = columns.getString(prefix + "_NAME");
            String qualified = schema != null && !schema.isBlank() ? schema + "." + name : name;
            String base = optionalString(columns, prefix + "_CAT") + "\u0000" + qualified
                    + "\u0000" + optionalString(columns, "SPECIFIC_NAME");
            int dataType = columns.getInt("DATA_TYPE");
            String typeName = columns.getString("TYPE_NAME");
            Integer ordinal = optionalInt(columns, "ORDINAL_POSITION");
            String key = base + "\u0000" + generation.getOrDefault(base, 0);
            List<Parameter> parameters = grouped.get(key);
            if (notParameters.contains(direction)) {
                // a return value: the routine exists, with or without parameters
                if (parameters == null) {
                    grouped.put(key, new ArrayList<>());
                    names.put(key, qualified);
                }
                continue;
            }
            if (parameters != null && ordinal != null && ordinal > 0
                    && parameters.stream().anyMatch(p -> p.position() == ordinal)) {
                // the same position again: another overload, from a driver with no specific name
                generation.merge(base, 1, Integer::sum);
                key = base + "\u0000" + generation.get(base);
                parameters = null;
            }
            if (parameters == null) {
                parameters = new ArrayList<>();
                grouped.put(key, parameters);
                names.put(key, qualified);
            }
            int position = ordinal != null && ordinal > 0 ? ordinal : parameters.size() + 1;
            parameters.add(new Parameter(position, dataType, typeName,
                    direction == outDirection));
        }
        List<Signature> signatures = new ArrayList<>();
        grouped.forEach((key, parameters) -> {
            parameters.sort((a, b) -> Integer.compare(a.position(), b.position()));
            signatures.add(new Signature(names.get(key), List.copyOf(parameters)));
        });
        return signatures;
    }

    private static String optionalString(ResultSet columns, String label) {
        try {
            return columns.getString(label);
        } catch (SQLException absent) {
            return null;
        }
    }

    private static Integer optionalInt(ResultSet columns, String label) {
        try {
            int value = columns.getInt(label);
            return columns.wasNull() ? null : value;
        } catch (SQLException absent) {
            return null;
        }
    }

    /**
     * Compare a procedure's declared parameters with the signatures the database reports.
     *
     * @param procedure the declared procedure
     * @param storedName the {@code storedProcedure} name, for messages
     * @param signatures what {@link #read} found
     * @param byArgumentTypes whether the database picks a routine by argument types (PostgreSQL)
     * @param untypedStrings whether strings are sent untyped ({@code stringtype=unspecified})
     */
    static Result compare(SqlClientAdapter.Procedure procedure, String storedName,
            List<Signature> signatures, boolean byArgumentTypes, boolean untypedStrings) {
        return compare(procedure, storedName, signatures, byArgumentTypes, untypedStrings,
                byArgumentTypes);
    }

    /**
     * {@link #compare(SqlClientAdapter.Procedure, String, List, boolean, boolean)}, with
     * {@code outsDropped} saying whether the routine is a PostgreSQL function. PostgreSQL leaves
     * a function's OUT arguments out when it picks it, and pgjdbc sends an OUT-only position as
     * void, which it drops: the inputs are the arguments, in position order, and an OUT-only
     * position may be filled from the returned value. A {@code CALL} to a procedure
     * (PostgreSQL 11+) passes its OUT arguments too, so they count there.
     */
    static Result compare(SqlClientAdapter.Procedure procedure, String storedName,
            List<Signature> signatures, boolean byArgumentTypes, boolean untypedStrings,
            boolean outsDropped) {
        Result result = compareSignatures(procedure, storedName, signatures, byArgumentTypes,
                untypedStrings, outsDropped);
        if (byArgumentTypes && !outsDropped && result.failure() == null
                && result.warning() == null) {
            List<Integer> outOnly = procedure.outs().stream()
                    .map(out -> out.getPosition())
                    .filter(position -> !procedure.positions().contains(position)).toList();
            if (!outOnly.isEmpty()) {
                // pgjdbc sends an OUT-only position as void, which a CALL does not pass on
                return new Result(null, "binds no value at OUT position" + (outOnly.size() == 1
                        ? " " : "s ") + outOnly + " of PostgreSQL procedure " + storedName
                        + ", which a CALL needs; declare an input at the same position (INOUT)");
            }
        }
        return result;
    }

    private static Result compareSignatures(SqlClientAdapter.Procedure procedure,
            String storedName, List<Signature> signatures, boolean byArgumentTypes,
            boolean untypedStrings, boolean outsDropped) {
        int declared = outsDropped ? procedure.inputs().size() : procedure.arity();
        if (signatures.isEmpty()) {
            return declared == 0 ? Result.MATCH : new Result(null, "the database lists no"
                    + " parameters for stored procedure " + storedName
                    + ", so its inputs were not compared with them");
        }
        Set<String> failures = new LinkedHashSet<>();
        String warning = null;
        for (Signature signature : signatures) {
            List<String> mismatches = new ArrayList<>();
            List<String> differences = new ArrayList<>();
            List<Parameter> takes = outsDropped ? signature.parameters().stream()
                    .filter(parameter -> !parameter.outOnly()).toList() : signature.parameters();
            if (declared > takes.size() && !endsWithArray(takes)) {
                mismatches.add("takes " + takes.size() + " parameter"
                        + (takes.size() == 1 ? "" : "s")
                        + " where the procedure declares " + declared);
            } else {
                for (int i = 0; i < procedure.inputs().size(); i++) {
                    Parameter reported = outsDropped
                            ? (i < takes.size() ? takes.get(i) : null)
                            : signature.at(procedure.positions().get(i));
                    compareInput(procedure, i, reported, byArgumentTypes, untypedStrings,
                            mismatches, differences);
                }
            }
            if (mismatches.isEmpty()) {
                if (differences.isEmpty()) {
                    return Result.MATCH;
                }
                if (warning == null) {
                    warning = signature.display() + ": " + String.join("; ", differences);
                }
            } else {
                failures.add(signature.display() + ": " + String.join("; ", mismatches));
            }
        }
        if (warning != null) {
            return new Result(null, "may not reach stored procedure " + warning);
        }
        if (failures.size() == 1) {
            return new Result("does not match stored procedure " + failures.iterator().next(),
                    null);
        }
        return new Result("matches none of the " + failures.size()
                + " signatures of stored procedure " + storedName + " ("
                + String.join(" | ", failures) + ")", null);
    }

    /**
     * Compare one declared input with the parameter it fills: the one at its position, or on
     * PostgreSQL the argument of its rank among the inputs, OUT parameters left out.
     */
    private static void compareInput(SqlClientAdapter.Procedure procedure, int index,
            Parameter reported, boolean byArgumentTypes, boolean untypedStrings,
            List<String> mismatches, List<String> differences) {
        InputParameterSpec input = procedure.inputs().get(index);
        int position = procedure.positions().get(index);
        JDBCType bound = boundType(procedure, input, position);
        if (reported == null || bound == null) {
            return;
        }
        int reportedType = byArgumentTypes ? postgresType(reported) : reported.jdbcType();
        Family declaredFamily = family(bound.getVendorTypeNumber());
        Family reportedFamily = family(reportedType);
        if (declaredFamily == Family.UNKNOWN || reportedFamily == Family.UNKNOWN) {
            return;
        }
        String suggested = byArgumentTypes ? postgresSqlType(reportedType)
                : jdbcName(reportedType);
        if (byArgumentTypes && isPostgresEnum(reported)) {
            // only an untyped string reaches an enum
            suggested = "OTHER";
        }
        String difference = "input '" + input.getName() + "' at position " + position
                + " is bound as " + bound.getName() + " where it takes " + reported.display()
                + "; declare sqlType: " + suggested + " on '" + input.getName() + "'"
                + (procedure.inoutType(position) != null ? " and its out parameter" : "");
        if (byArgumentTypes && isPostgresEnum(reported)) {
            if (!(declaredFamily == Family.CHARACTER && untypedStrings)) {
                mismatches.add(difference);
            }
        } else if (byArgumentTypes) {
            if (!reachesByImplicitCast(bound, declaredFamily, reportedType, reportedFamily,
                    untypedStrings)) {
                mismatches.add(difference);
            }
        } else if (!declaredFamily.group().equals(reportedFamily.group())
                && declaredFamily != Family.CHARACTER && reportedFamily != Family.CHARACTER) {
            differences.add(difference);
        }
    }

    /**
     * Whether the last parameter is an array, or a type the driver cannot describe (pgjdbc
     * reports {@code VARIADIC "any"} and {@code anyarray} as OTHER): it may be a PostgreSQL
     * {@code VARIADIC} one that takes any number of arguments.
     */
    private static boolean endsWithArray(List<Parameter> parameters) {
        if (parameters.isEmpty()) {
            return false;
        }
        int last = parameters.get(parameters.size() - 1).jdbcType();
        return last == Types.ARRAY || family(last) == Family.UNKNOWN;
    }

    /** The PostgreSQL string types, which take a VARCHAR argument by implicit cast. */
    private static final Set<String> POSTGRES_STRINGS = Set.of("varchar", "text", "bpchar",
            "char", "\"char\"", "name", "character varying", "character");

    /**
     * Whether pgjdbc reports an enum: a string type whose name is not a built-in string type.
     * pgjdbc reports {@code varchar}, {@code text}, {@code name} and enums as VARCHAR, and
     * extension types such as {@code citext} as OTHER.
     */
    static boolean isPostgresEnum(Parameter reported) {
        String name = reported.typeName() == null ? ""
                : reported.typeName().trim().toLowerCase(java.util.Locale.ROOT);
        return family(reported.jdbcType()) == Family.CHARACTER && !name.isEmpty()
                && !POSTGRES_STRINGS.contains(name);
    }

    /**
     * The {@code sqlType} that reaches a PostgreSQL parameter, as pgjdbc binds it: TIME for
     * {@code timetz} (pgjdbc cannot bind TIME_WITH_TIMEZONE, and {@code time} casts to
     * {@code timetz}), OTHER for {@code bytea} (pgjdbc binds a string as VARCHAR otherwise),
     * BOOLEAN for {@code bool}, which pgjdbc reports as BIT.
     */
    static String postgresSqlType(int reportedType) {
        return switch (family(reportedType)) {
            case BINARY -> "OTHER";
            case BOOLEAN -> "BOOLEAN";
            default -> reportedType == Types.TIME_WITH_TIMEZONE ? "TIME" : jdbcName(reportedType);
        };
    }

    /**
     * The type pgjdbc reports, made precise from its type name: {@code timestamptz} and
     * {@code timetz} (reported as TIMESTAMP and TIME) get their time zone types.
     */
    static int postgresType(Parameter reported) {
        String name = reported.typeName() == null ? null
                : reported.typeName().trim().toLowerCase(java.util.Locale.ROOT);
        int type = reported.jdbcType();
        if (name == null || name.isEmpty()) {
            return type;
        }
        if (type == Types.TIMESTAMP && name.equals("timestamptz")) {
            return Types.TIMESTAMP_WITH_TIMEZONE;
        }
        if (type == Types.TIME && name.equals("timetz")) {
            return Types.TIME_WITH_TIMEZONE;
        }
        return type;
    }

    /**
     * The JDBC type an input is bound as, as {@link SqlBind#of} binds it: the {@code OUT} type of
     * an {@code INOUT} position, else its {@code sqlType} or JSON type, a {@code string} without
     * {@code sqlType} as VARCHAR.
     */
    static JDBCType boundType(SqlClientAdapter.Procedure procedure, InputParameterSpec input,
            int position) {
        JDBCType inout = procedure.inoutType(position);
        if (inout != null) {
            return inout;
        }
        JDBCType target = SqlBind.targetType(input, procedure.name());
        if (target == null && "string".equals(input.getType())) {
            return JDBCType.VARCHAR;
        }
        return target;
    }

    /**
     * Whether PostgreSQL reaches a parameter of the reported type from an argument bound as
     * {@code bound} without an explicit cast.
     */
    static boolean reachesByImplicitCast(JDBCType bound, Family declared, int reportedType,
            Family reported, boolean untypedStrings) {
        return switch (declared) {
            // a JSON value carries no bytes: binary inputs are not compared
            case BINARY, UNKNOWN -> true;
            case DATE, TIME, TIMESTAMP -> reachesTemporal(bound.getVendorTypeNumber(),
                    reportedType);
            case CHARACTER -> untypedStrings || reported == Family.CHARACTER;
            case INTEGER -> reported == Family.INTEGER
                    ? integerRank(bound.getVendorTypeNumber()) <= integerRank(reportedType)
                    : reported == Family.EXACT || reported == Family.APPROXIMATE;
            case EXACT -> reported == Family.EXACT || reported == Family.APPROXIMATE;
            case APPROXIMATE -> reported == Family.APPROXIMATE
                    && approximateRank(bound.getVendorTypeNumber())
                            <= approximateRank(reportedType);
            case BOOLEAN -> reported == Family.BOOLEAN;
        };
    }

    /**
     * PostgreSQL's implicit date and time casts: {@code date} to {@code timestamp} and
     * {@code timestamptz}, {@code timestamp} to {@code timestamptz}, {@code time} to
     * {@code timetz}. pgjdbc binds the values {@link SqlBind} makes with these types.
     */
    private static boolean reachesTemporal(int bound, int reported) {
        return bound == reported || switch (bound) {
            case Types.DATE -> reported == Types.TIMESTAMP
                    || reported == Types.TIMESTAMP_WITH_TIMEZONE;
            case Types.TIMESTAMP -> reported == Types.TIMESTAMP_WITH_TIMEZONE;
            case Types.TIME -> reported == Types.TIME_WITH_TIMEZONE;
            default -> false;
        };
    }

    /** {@code smallint} (pgjdbc binds TINYINT as one too), {@code integer}, {@code bigint}. */
    private static int integerRank(int type) {
        return switch (type) {
            case Types.TINYINT, Types.SMALLINT -> 1;
            case Types.INTEGER -> 2;
            default -> 3;
        };
    }

    /** {@code real}, then {@code double precision} (JDBC FLOAT is a double). */
    private static int approximateRank(int type) {
        return type == Types.REAL ? 1 : 2;
    }

    static Family family(int type) {
        return switch (type) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> Family.INTEGER;
            case Types.NUMERIC, Types.DECIMAL -> Family.EXACT;
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> Family.APPROXIMATE;
            case Types.BOOLEAN, Types.BIT -> Family.BOOLEAN;
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR,
                    Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> Family.CHARACTER;
            case Types.DATE -> Family.DATE;
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> Family.TIME;
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> Family.TIMESTAMP;
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> Family.BINARY;
            default -> Family.UNKNOWN;
        };
    }

    /** @return the {@link JDBCType} name of a {@link Types} code, or the code itself */
    static String jdbcName(int type) {
        try {
            return JDBCType.valueOf(type).getName();
        } catch (IllegalArgumentException unknown) {
            return String.valueOf(type);
        }
    }
}
