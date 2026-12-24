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
package io.ikanos.validation;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import dev.cel.common.CelValidationException;
import dev.cel.common.CelValidationResult;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.compiler.CelCompilerBuilder;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.parser.CelStandardMacro;
import io.ikanos.spec.events.EventPayloadParameterSpec;

/**
 * Type-checks, when a capability loads, the expressions of the MCP Events sites: the guards
 * ({@code on.when}, an exposed {@code filter} and {@code when}, {@code await.match}, a webhook
 * {@code match}, {@code register.exists.match}) and the CEL fields that compute a value
 * ({@code eventId}, {@code on.key}, {@code verification.signedContent} and
 * {@code verification.timestamp}).
 *
 * <p>A guard is read as {@link StepGuard} reads an {@code onlyIf}: a bare dotted name is a
 * presence test, anything else is CEL. A value field is always CEL. Both are compiled with the
 * options of {@link StepGuard} (standard library and macros, no extension, the same cap on
 * regular expressions), but with the roots of their site declared with types rather than as
 * {@code dyn}: the payload {@code data} of an event is a struct built from the
 * {@code outputParameters} of its contract or source, so a misspelled field
 * ({@code data.newStatuss}) or a string compared with a number ({@code data.newStatus > 3}) fails
 * the load. The types are for this check only: at run time the expression is evaluated as a
 * guard is, over the values the event holds.</p>
 *
 * <p>A declared field is read with a dot ({@code data.status}), and may be compared with
 * {@code null}; the index form ({@code data['status']}) is refused, as on any CEL struct. A
 * payload without declared fields is a map and reads either way. The fields of a nested object
 * with {@code properties} are checked like the payload's; an array, and an object without
 * {@code properties}, are read as anything.</p>
 */
public final class EventExpressions {

    /** The root of the envelope's payload. */
    public static final String DATA = "data";
    /** The envelope's fields other than {@code data}. */
    public static final String EVENT_ID = "eventId";
    public static final String NAME = "name";
    public static final String TIMESTAMP = "timestamp";
    /** The awaited envelope, in {@code await.match}. */
    public static final String EVENT = "event";
    /** The subscriber's arguments, in an exposed {@code filter}. */
    public static final String ARGS = "args";
    /** The request of a webhook delivery. */
    public static final String HEADERS = "headers";
    public static final String BODY = "body";
    /** The root of a polled item, in a poll source's {@code eventId}. */
    public static final String ITEM = "item";
    /** The SSE event ID and type of a stream message, beside its {@link #DATA}. */
    public static final String ID = "id";
    public static final String STREAM_EVENT = "event";
    /** The fields of a Kafka record's delivery, beside {@code headers}, {@code timestamp}, data. */
    public static final String TOPIC = "topic";
    public static final String PARTITION = "partition";
    public static final String OFFSET = "offset";
    public static final String KEY = "key";
    public static final String DELETED = "deleted";
    /** The answer of {@code register.exists.call}, and the endpoint, in its {@code match}. */
    public static final String RESULT = "result";
    public static final String PUBLIC_URL = "publicUrl";

    /** Every root an event site declares, for the names a flow may not take where one is in scope. */
    public static final Set<String> ROOTS = Set.of(DATA, EVENT_ID, NAME, TIMESTAMP, EVENT, ARGS,
            HEADERS, BODY);

    /** What an expression must give. */
    public enum Result {
        /** True or false: a guard. A bare name is a presence test. */
        BOOLEAN,
        /** A string, such as an event ID or a signed text. Always CEL. */
        STRING,
        /** A string or a number, such as an idempotency key. Always CEL. */
        KEY,
        /** A number, such as a time in seconds. Always CEL. */
        NUMBER
    }

    /** A map of strings, as the headers of a request are read. */
    public static final CelType STRING_MAP = MapType.create(SimpleType.STRING, SimpleType.STRING);
    /** A map whose values are anything, as data without a declared shape is read. */
    public static final CelType DYN_MAP = MapType.create(SimpleType.STRING, SimpleType.DYN);

    private EventExpressions() {
    }

    /**
     * The roots of a site and the struct types they use, built with {@link #data},
     * {@link #envelope} and {@link #struct}.
     */
    public static final class Scope {
        private final Map<String, CelType> roots = new LinkedHashMap<>();
        private final Map<String, CelType> structs = new LinkedHashMap<>();
        private boolean open;

        /** Declares a root of the site. */
        public Scope root(String name, CelType type) {
            roots.put(name, type);
            return this;
        }

        /** Declares names the site reads as anything, such as flow inputs and step outputs. */
        public Scope dyn(Collection<String> names) {
            for (String name : names) {
                roots.putIfAbsent(name, SimpleType.DYN);
            }
            return this;
        }

        /**
         * Lets the expression read names the scope does not declare, as {@code dyn}: they are
         * reported back, so the caller warns about them, as for an {@code onlyIf}.
         */
        public Scope open() {
            this.open = true;
            return this;
        }

        /**
         * A struct type of the payload fields, or a map of anything when none is declared.
         *
         * @param fields the {@code outputParameters} of a contract, a source or an exposed event,
         *        or {@code null} when not known
         */
        public CelType data(Map<String, EventPayloadParameterSpec> fields) {
            if (fields == null || fields.isEmpty()) {
                return DYN_MAP;
            }
            return struct(fields);
        }

        /** The envelope {@code {eventId, name, timestamp, data}} with this payload type. */
        public CelType envelope(CelType data) {
            Map<String, CelType> fields = new LinkedHashMap<>();
            fields.put(EVENT_ID, SimpleType.STRING);
            fields.put(NAME, SimpleType.STRING);
            fields.put(TIMESTAMP, SimpleType.STRING);
            fields.put(DATA, data);
            return register(fields);
        }

        /** Declares the four envelope roots ({@code data}, {@code eventId}, ...). */
        public Scope envelopeRoots(CelType data) {
            root(DATA, data);
            root(EVENT_ID, SimpleType.STRING);
            root(NAME, SimpleType.STRING);
            root(TIMESTAMP, SimpleType.STRING);
            return this;
        }

        /** A struct type of these fields, nested objects included. */
        public CelType struct(Map<String, EventPayloadParameterSpec> fields) {
            Map<String, CelType> types = new LinkedHashMap<>();
            for (Map.Entry<String, EventPayloadParameterSpec> field : fields.entrySet()) {
                types.put(field.getKey(), typeOf(field.getValue()));
            }
            return register(types);
        }

        /** The CEL type a payload field is checked with. */
        CelType typeOf(EventPayloadParameterSpec field) {
            if (field == null || field.getType() == null) {
                return SimpleType.DYN;
            }
            return switch (field.getType()) {
                // Nullable, as a guard over the run-time values may test a field against null
                case "string" -> NullableType.create(SimpleType.STRING);
                case "boolean" -> NullableType.create(SimpleType.BOOL);
                // Without declared properties, and for an array, dyn: CEL compares neither a
                // map nor a list with null, which a guard over the run-time values may do
                case "object" -> field.getProperties() == null || field.getProperties().isEmpty()
                        ? SimpleType.DYN : struct(field.getProperties());
                // A number arrives as an integer or a double, which CEL keeps apart
                default -> SimpleType.DYN;
            };
        }

        private CelType register(Map<String, CelType> fields) {
            String name = "ikanos.event.T" + structs.size();
            Map<String, CelType> copy = Map.copyOf(fields);
            StructType type = StructType.create(name, ImmutableSet.copyOf(fields.keySet()),
                    field -> Optional.ofNullable(copy.get(field)));
            structs.put(name, type);
            return type;
        }

        Map<String, CelType> roots() {
            return roots;
        }

        boolean isOpen() {
            return open;
        }

        CelTypeProvider provider() {
            Map<String, CelType> types = Map.copyOf(structs);
            return new CelTypeProvider() {
                @Override
                public ImmutableCollection<CelType> types() {
                    return ImmutableList.copyOf(types.values());
                }

                @Override
                public Optional<CelType> findType(String typeName) {
                    return Optional.ofNullable(types.get(typeName));
                }
            };
        }
    }

    /**
     * What a check found.
     *
     * @param error why the expression cannot work, or {@code null}
     * @param undeclared the names an open scope does not declare, which the caller warns about
     */
    public record Check(String error, Set<String> undeclared) {
    }

    /**
     * Checks an expression of an event site.
     *
     * @param expression the expression, not blank
     * @param result what it must give: a guard ({@link Result#BOOLEAN}) may be a bare name
     * @param scope the roots of its site
     * @return the error, if any, and the undeclared names an open scope reads
     */
    public static Check check(String expression, Result result, Scope scope) {
        Set<String> undeclared = new TreeSet<>();
        if (result == Result.BOOLEAN && StepGuard.isBareName(expression)) {
            return new Check(bareNameError(expression.strip(), scope, undeclared), undeclared);
        }
        CelValidationResult parsed = StepGuard.PARSER.parse(expression);
        if (parsed.hasError()) {
            return new Check("not a valid CEL expression: " + parsed.getErrorString(), undeclared);
        }
        Set<String> names = new TreeSet<>();
        try {
            GuardIdentifiers.collect(parsed.getAst(), names);
        } catch (CelValidationException e) {
            return new Check("not a valid CEL expression: " + e.getMessage(), undeclared);
        }
        CelCompilerBuilder builder = CelCompilerFactory.standardCelCompilerBuilder()
                .setOptions(StepGuard.OPTIONS)
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .setTypeProvider(scope.provider());
        for (Map.Entry<String, CelType> root : scope.roots().entrySet()) {
            builder.addVar(root.getKey(), root.getValue());
        }
        if (scope.isOpen()) {
            for (String name : names) {
                if (!scope.roots().containsKey(name)) {
                    undeclared.add(name);
                    builder.addVar(name, SimpleType.DYN);
                }
            }
        }
        CelValidationResult checked = builder.build().compile(expression);
        if (checked.hasError()) {
            return new Check(checked.getErrorString() + StepGuard.dashHint(expression,
                    checked.getErrorString()), undeclared);
        }
        CelType type;
        try {
            type = checked.getAst().getResultType();
        } catch (CelValidationException e) {
            // Not reached: the expression compiled
            return new Check("not a valid CEL expression: " + e.getMessage(), undeclared);
        }
        return new Check(resultError(type, result), undeclared);
    }

    /** Why an expression of this type cannot give what its site needs, or {@code null}. */
    static String resultError(CelType type, Result result) {
        CelKind kind = type.kind();
        if (kind == CelKind.DYN || kind == CelKind.ERROR) {
            return null;
        }
        boolean fits = switch (result) {
            case BOOLEAN -> kind == CelKind.BOOL;
            case STRING -> kind == CelKind.STRING || kind == CelKind.BYTES;
            case KEY -> kind == CelKind.STRING || kind == CelKind.INT || kind == CelKind.UINT;
            case NUMBER -> kind == CelKind.INT || kind == CelKind.UINT || kind == CelKind.DOUBLE
                    || kind == CelKind.TIMESTAMP;
        };
        if (fits) {
            return null;
        }
        String wanted = switch (result) {
            case BOOLEAN -> "true or false";
            case STRING -> "a string";
            case KEY -> "a string or an integer";
            case NUMBER -> "a number";
        };
        return "gives " + type.name() + ", not " + wanted;
    }

    /**
     * A bare name holds when its value is present: its first segment must be a root of the site
     * (or, in an open scope, any name), and each segment must be a field of the struct it reads.
     */
    static String bareNameError(String name, Scope scope, Set<String> undeclared) {
        String[] segments = name.split("\\.");
        CelType current = scope.roots().get(segments[0]);
        if (current == null) {
            if (scope.isOpen()) {
                undeclared.add(segments[0]);
                return null;
            }
            return "'" + segments[0] + "' is not a name this condition can read; it reads "
                    + String.join(", ", new TreeSet<>(scope.roots().keySet()));
        }
        for (int i = 1; i < segments.length; i++) {
            if (!(current instanceof StructType struct)) {
                return null;
            }
            Optional<StructType.Field> field = struct.findField(segments[i]);
            if (field.isEmpty()) {
                return "'" + String.join(".", java.util.Arrays.copyOf(segments, i)) + "' has no field '"
                        + segments[i] + "'; it has " + String.join(", ",
                                new TreeSet<>(struct.fieldNames()));
            }
            current = field.get().type();
        }
        return null;
    }
}
