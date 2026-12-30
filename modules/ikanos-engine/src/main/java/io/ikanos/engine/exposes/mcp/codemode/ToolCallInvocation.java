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
package io.ikanos.engine.exposes.mcp.codemode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.StringNode;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.LinearRegex;

/**
 * The call of one exposed tool by a step of a submitted flow, seen by the step machinery as a
 * consumed call: its client span is the child span of the inner tool call, and its result is the
 * tool's {@code structuredContent}, else its text read as JSON, else that text.
 */
final class ToolCallInvocation extends ConsumedInvocation {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The status a tool error result counts as: the tool failed, whatever its upstream did. */
    static final int TOOL_ERROR_STATUS = 502;

    private final String namespace;
    private final String stepName;
    private final String toolName;
    private final Map<String, Object> arguments;
    private final SubmittedFlowToolInvoker invoker;
    private final RunBudget budget;
    private final Map<String, String> toolErrors;

    /**
     * @param toolErrors where the text of a tool error result is kept, by step name, for the error
     *        the run answers
     */
    ToolCallInvocation(String namespace, String stepName, String toolName,
            Map<String, Object> arguments, SubmittedFlowToolInvoker invoker, RunBudget budget,
            Map<String, String> toolErrors) {
        this.namespace = namespace;
        this.stepName = stepName;
        this.toolName = toolName;
        this.arguments = arguments;
        this.invoker = invoker;
        this.budget = budget;
        this.toolErrors = toolErrors;
    }

    @Override
    public String namespace() {
        return namespace;
    }

    @Override
    public ConsumedOperationView operation() {
        return view(toolName);
    }

    @Override
    protected ConsumedResult doInvoke() throws Exception {
        JsonNode result;
        // An authored tool keeps its own regex budgets: the run's does not charge its mappings
        try (LinearRegex.Budget authored = LinearRegex.within(null)) {
            result = invoker.call(toolName, arguments);
        }
        if (result == null || !result.isObject()) {
            throw new IllegalStateException("Tool '" + toolName + "' returned no result");
        }
        budget.chargeToolResult(stepName, toolName,
                JSON.writeValueAsBytes(result).length);
        boolean error = result.path("isError").asBoolean(false);
        if (error) {
            toolErrors.put(stepName, textOf(result));
        }
        return new ToolResult(toolName, result, error);
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor("TOOL", "tool:" + toolName);
    }

    /** The text blocks of a tool result, joined. */
    static String textOf(JsonNode result) {
        StringBuilder text = new StringBuilder();
        for (JsonNode block : result.path("content")) {
            if ("text".equals(block.path("type").asString(""))) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(block.path("text").asString(""));
            }
        }
        return text.toString();
    }

    /** A tool seen as an operation: it declares no outputs, so the step reads its result. */
    static ConsumedOperationView view(String toolName) {
        return new ConsumedOperationView() {
            @Override
            public String name() {
                return toolName;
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
                return "application/json";
            }

            @Override
            public String maxBinarySize() {
                return null;
            }
        };
    }

    /** The result of one tool call. */
    static final class ToolResult implements ConsumedResult {

        private final String toolName;
        private final boolean error;
        private final JsonNode document;

        ToolResult(String toolName, JsonNode result, boolean error) {
            this.toolName = toolName;
            this.error = error;
            this.document = documentOf(result);
        }

        /**
         * The tool's {@code structuredContent}; else its text, read as JSON when it is one JSON
         * value, as a string otherwise; {@code null} when it returned neither. Images, audio and
         * resources are left out: a flow passes data, not media.
         */
        static JsonNode documentOf(JsonNode result) {
            JsonNode structured = result.get("structuredContent");
            if (structured != null && !structured.isNull()) {
                return structured;
            }
            String text = textOf(result);
            if (text.isEmpty()) {
                return null;
            }
            try {
                return JSON.readTree(text);
            } catch (JacksonException notJson) {
                return StringNode.valueOf(text);
            }
        }

        @Override
        public Outcome outcome() {
            return error ? Outcome.UPSTREAM_ERROR : Outcome.SUCCESS;
        }

        @Override
        public int status() {
            return error ? TOOL_ERROR_STATUS : 200;
        }

        @Override
        public String stepOutcome() {
            return error ? "failure" : null;
        }

        @Override
        public String reason() {
            return error ? "Tool '" + toolName + "' returned an error" : "OK";
        }

        @Override
        public boolean hasBody() {
            return document != null;
        }

        @Override
        public String mediaType() {
            return "application/json";
        }

        @Override
        public String text() throws IOException {
            return document != null ? JSON.writeValueAsString(document) : null;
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
            byte[] bytes = text() != null ? text().getBytes(StandardCharsets.UTF_8) : new byte[0];
            if (bytes.length > maxBytes) {
                throw new OperationStepExecutor.BinarySizeExceededException(bytes.length,
                        maxBytes);
            }
            return bytes;
        }

        @Override
        public ConsumedOperationView operation() {
            return view(toolName);
        }
    }
}
