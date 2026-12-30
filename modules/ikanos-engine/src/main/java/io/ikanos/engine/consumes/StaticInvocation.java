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
package io.ikanos.engine.consumes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.observability.OtelNullSafety;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.OperationSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.api.trace.Span;

/**
 * The call of a mocked consumed operation (#1543): every output it declares is a static value
 * ({@link OperationSpec#isMocked()}), so it answers those values and sends nothing. It is built
 * instead of {@link ClientAdapter#prepare(String, Map)}, whatever the protocol of the adapter, so
 * no request is built, no connection opened and no credential resolved.
 *
 * <p>Its result is the JSON object the static values build, typed, with Mustache resolved against
 * the call's inputs ({@link Resolver#buildMockData}): everything above the call (steps, the
 * exposed unit's mappings) reads it as it reads a live answer projected by the operation's
 * outputs. The client span still opens, with {@code ikanos.mock=true}.</p>
 */
public class StaticInvocation extends ConsumedInvocation {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private final String namespace;
    private final OperationSpec operation;
    private final Map<String, Object> parameters;

    /**
     * @param namespace  the namespace of the consumed adapter
     * @param operation  the mocked operation
     * @param parameters the call's inputs, for Mustache in the static values (may be null)
     */
    public StaticInvocation(String namespace, OperationSpec operation,
            Map<String, Object> parameters) {
        this.namespace = namespace;
        this.operation = operation;
        this.parameters = parameters != null ? new HashMap<>(parameters) : new HashMap<>();
    }

    @Override
    public String namespace() {
        return namespace;
    }

    /**
     * The view of an answer that is already projected: its document holds the outputs by name,
     * so it declares no outputs to apply again, and it is JSON whatever the operation's
     * {@code outputRawFormat}.
     */
    @Override
    public ConsumedOperationView operation() {
        return projectedView(operation.getName());
    }

    @Override
    protected ConsumedResult doInvoke() {
        JsonNode built = Resolver.buildMockData(operation.getOutputParameters(), JSON,
                parameters);
        return new StaticResult(built != null ? built : JSON.createObjectNode(), operation());
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor("MOCK", "mock://" + namespace + "/"
                + operation.getName());
    }

    @Override
    protected void annotateSpan(Span span, ConsumedResult result) {
        super.annotateSpan(span, result);
        span.setAttribute(OtelNullSafety.nonNull(TelemetryBootstrap.ATTR_MOCK), true);
    }

    static ConsumedOperationView projectedView(String name) {
        return new ConsumedOperationView() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<OutputParameterSpec> outputParameters() {
                return List.of();
            }

            @Override
            public String outputRawFormat() {
                return null;
            }

            @Override
            public String outputSchema() {
                return null;
            }

            @Override
            public String outputMediaType() {
                return null;
            }

            @Override
            public String maxBinarySize() {
                return null;
            }
        };
    }

    /** The answer of a mocked operation: a 200 with the JSON its static values build. */
    static final class StaticResult implements ConsumedResult {

        private static final String JSON_MEDIA_TYPE = "application/json";

        private final JsonNode document;
        private final ConsumedOperationView operation;
        private String text;

        StaticResult(JsonNode document, ConsumedOperationView operation) {
            this.document = document;
            this.operation = operation;
        }

        @Override
        public Outcome outcome() {
            return Outcome.SUCCESS;
        }

        @Override
        public int status() {
            return 200;
        }

        @Override
        public String reason() {
            return "OK";
        }

        @Override
        public boolean hasBody() {
            return true;
        }

        @Override
        public String mediaType() {
            return JSON_MEDIA_TYPE;
        }

        @Override
        public String text() throws IOException {
            if (text == null) {
                text = JSON.writeValueAsString(document);
            }
            return text;
        }

        @Override
        public JsonNode document() {
            return document;
        }

        @Override
        public boolean nativeDocument() {
            return true;
        }

        @Override
        public byte[] bytes(long maxBytes) throws IOException {
            return text().getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public ConsumedOperationView operation() {
            return operation;
        }
    }
}
