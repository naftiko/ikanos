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
package io.ikanos.engine.exposes.mcp;

import java.io.IOException;
import java.util.logging.Level;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.restlet.Context;
import org.restlet.data.Status;
import io.modelcontextprotocol.spec.McpSchema;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.ErrorReference;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.FlowResult;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.exposes.mcp.files.McpFileDownloads;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.BinarySize;
import io.ikanos.validation.FileInputs;
import io.ikanos.validation.InputDefaults;
import io.ikanos.validation.StepGuard;
import io.ikanos.spec.exposes.control.GuardManagementSpec;
import io.ikanos.spec.exposes.mcp.McpFileUploadsSpec;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.OutputSelection;
import io.ikanos.engine.util.OutputSelectionException;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.RefInputs;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolContentSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.core.JacksonException;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.execution.InteractionPendingException;

/**
 * Handles MCP tool calls by delegating to consumed HTTP operations.
 * 
 * Mirrors the logic in ApiOperationsRestlet but adapted for MCP tool invocations: - Input
 * parameters come from MCP CallToolRequest arguments (not HTTP request) - Supports both simple call
 * mode and full step orchestration - Returns McpSchema.CallToolResult (not HTTP response)
 */
public class ToolHandler {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** A {@code {{name}}} placeholder of a declared content item. */
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\{\\{\\s*([^{}\\s]+)\\s*\\}\\}");
    /** Reads mapped output into structuredContent so its decimals, such as SQL NUMERICs, stay exact. */
    private static final ObjectMapper EXACT_JSON = IkanosMappers.jsonBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    /**
     * Reads the output {@code errorWhen} reads: one complete JSON value, so a text such as
     * {@code 2 rows deleted} or {@code null pointer} is a string, not {@code 2} or {@code null}.
     */
    private static final ObjectMapper STRICT_JSON = IkanosMappers.jsonBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Capability capability;
    private final Map<String, McpServerToolSpec> toolSpecs;
    private final OperationStepExecutor stepExecutor;
    private final String exposeNamespace;

    /**
     * Per-tool output contracts (MCP {@code outputSchema}), keyed by tool name. Only tools whose
     * output can be described as a JSON object have an entry. See {@link McpToolOutputSchema}.
     */
    private final Map<String, McpToolOutputSchema.Contract> outputContracts;

    /**
     * Adapter-level {@code maxBinarySize} sized string ({@code exposes.<name>.maxBinarySize}), or
     * {@code null} when none is declared. Threaded into
     * {@link io.ikanos.engine.consumes.ConsumedOperationView#maxBinaryBytes(String)} so the per-op
     * value still wins but the adapter cap overrides the engine default (§4.7 / §8.1).
     */
    private final String maxBinarySize;

    /**
     * Per-tool input parameters, keyed by tool name: the tool's own, or the aggregate flow's when
     * the tool declares none. {@code tools/list} advertises them and {@code tools/call} keeps only
     * the arguments they declare, so the two cannot disagree.
     */
    private final Map<String, List<InputParameterSpec>> inputParameters;

    /**
     * The download side of the MCP files extension, or {@code null} when the adapter does not
     * declare {@code files}: large binary results and presigned URLs become download targets.
     */
    private final McpFileDownloads fileDownloads;

    /**
     * The largest total decoded size of the inline files of one call (files extension): the
     * adapter's {@code files.uploads.maxInlineBytes}.
     */
    private final long maxInlineBytes;

    /**
     * Reads the resources a tool's declared {@code content} embeds, as {@code resources/read}
     * does; {@code null} when the adapter serves none.
     */
    private final PromptHandler.ResourceReader resourceReader;

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools) {
        this(capability, tools, null);
    }

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools,
            String exposeNamespace) {
        this(capability, tools, exposeNamespace, null);
    }

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools,
            String exposeNamespace, String maxBinarySize) {
        this(capability, tools, exposeNamespace, maxBinarySize, null);
    }

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools,
            String exposeNamespace, String maxBinarySize, McpFileDownloads fileDownloads) {
        this(capability, tools, exposeNamespace, maxBinarySize, fileDownloads,
                BinarySize.parse(McpFileUploadsSpec.DEFAULT_MAX_INLINE_BYTES));
    }

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools,
            String exposeNamespace, String maxBinarySize, McpFileDownloads fileDownloads,
            long maxInlineBytes) {
        this(capability, tools, exposeNamespace, maxBinarySize, fileDownloads, maxInlineBytes,
                null);
    }

    public ToolHandler(Capability capability, Map<String, McpServerToolSpec> tools,
            String exposeNamespace, String maxBinarySize, McpFileDownloads fileDownloads,
            long maxInlineBytes, PromptHandler.ResourceReader resourceReader) {
        this.resourceReader = resourceReader;
        this.fileDownloads = fileDownloads;
        this.maxInlineBytes = maxInlineBytes;
        this.capability = capability;
        this.toolSpecs = new ConcurrentHashMap<>();
        this.outputContracts = new ConcurrentHashMap<>();
        this.inputParameters = new ConcurrentHashMap<>();
        this.stepExecutor = new OperationStepExecutor(capability, exposeNamespace);
        this.exposeNamespace = exposeNamespace;
        this.maxBinarySize = maxBinarySize;

        if (tools != null) {
            for (McpServerToolSpec tool : tools.values()) {
                if (tool == null || tool.getName() == null || tool.getName().isBlank()) {
                    Context.getCurrentLogger().warning(
                            "Skipping malformed MCP tool entry: tool or name is missing");
                    continue;
                }
                toolSpecs.put(tool.getName(), tool);
                inputParameters.put(tool.getName(), resolveInputParameters(tool));
                McpToolOutputSchema.Contract contract =
                        McpToolOutputSchema.resolve(tool, capability);
                if (contract != null) {
                    outputContracts.put(tool.getName(), contract);
                }
            }
        }
    }

    private List<InputParameterSpec> resolveInputParameters(McpServerToolSpec tool) {
        return RefInputs.ownOrFlow(tool.getInputParameters(), tool.getRef(),
                () -> capability.lookupFlow(tool.getRef()).getInputParameters());
    }

    /**
     * Return the input parameters of a tool: its own, or its aggregate flow's when it declares
     * none.
     *
     * @param toolName the tool name
     * @return the input parameters, empty when there are none or the tool is unknown
     */
    List<InputParameterSpec> getInputParameters(String toolName) {
        return toolName != null ? inputParameters.getOrDefault(toolName, List.of()) : List.of();
    }

    /**
     * Return the output contract (MCP {@code outputSchema}) of a tool, or {@code null} when the
     * tool's output is not described.
     *
     * @param toolName the tool name
     * @return the contract, or {@code null}
     */
    McpToolOutputSchema.Contract getOutputContract(String toolName) {
        return toolName != null ? outputContracts.get(toolName) : null;
    }

    /**
     * Build a text tool result for a mapped JSON payload, adding {@code structuredContent} when the
     * tool advertises an {@code outputSchema} for this result path.
     *
     * <p>The serialized JSON is always kept as a {@link McpSchema.TextContent} block for clients
     * that do not read {@code structuredContent} (MCP backward-compatibility recommendation).
     * {@code structuredContent} is attached only when the result is not an error, the tool has an
     * output contract whose {@link McpToolOutputSchema.Source} matches {@code source}, and the
     * payload parses to a JSON object.</p>
     *
     * @param toolName the invoked tool name
     * @param mapped   the mapped JSON payload
     * @param isError  whether the result is an error
     * @param source   the result path that produced {@code mapped}
     * @return the tool result
     */
    McpSchema.CallToolResult mappedResult(String toolName, String mapped, boolean isError,
            McpToolOutputSchema.Source source) {
        // Files extension: a tool whose output names a file its API serves returns it as a
        // download target to a client that accepts them
        McpServerToolSpec toolSpec = toolName != null ? toolSpecs.get(toolName) : null;
        if (!isError && fileDownloads != null && toolSpec != null) {
            McpSchema.CallToolResult download = fileDownloads.passThrough(toolSpec, mapped);
            if (download != null) {
                return download;
            }
        }
        Object structured = isError ? null : structuredContentFor(toolName, mapped, source);
        return new McpSchema.CallToolResult(List.of(textContent(mapped)), isError, structured,
                null);
    }

    /**
     * Build a single MCP text content block.
     */
    static McpSchema.TextContent textContent(String text) {
        return McpSchema.TextContent.builder(text).build();
    }

    /**
     * Build a tool result carrying a single text content block and no {@code structuredContent}.
     */
    static McpSchema.CallToolResult textResult(String text, boolean isError) {
        return new McpSchema.CallToolResult(List.of(textContent(text)), isError, null, null);
    }

    /**
     * Parse {@code mapped} into a {@code structuredContent} map when the tool's output contract
     * covers {@code source}; {@code null} otherwise.
     */
    Map<String, Object> structuredContentFor(String toolName, String mapped,
            McpToolOutputSchema.Source source) {
        McpToolOutputSchema.Contract contract = getOutputContract(toolName);
        if (contract == null || contract.source() != source || mapped == null) {
            return null;
        }
        try {
            JsonNode node = EXACT_JSON.readTree(mapped);
            if (node == null || !node.isObject()) {
                return null;
            }
            return EXACT_JSON.convertValue(node, new TypeReference<Map<String, Object>>() {});
        } catch (JacksonException | IllegalArgumentException e) {
            Context.getCurrentLogger().log(Level.FINE,
                    "Mapped output of tool '" + toolName + "' is not a JSON object", e);
            return null;
        }
    }

    /**
     * A tool that advertises an {@code outputSchema} MUST return conforming structured content
     * (MCP 2026-07-28, {@code server/tools}): a successful result without any, because the upstream
     * answered with no body or with a payload that is not a JSON object, becomes a tool execution
     * error naming the cause, on both MCP servers, rather than an empty success (or, on the Restlet
     * server, the SDK's {@code -32603} from its output check).
     *
     * @param toolName the invoked tool name
     * @param result the tool result
     * @return {@code result}, or the error result that replaces it
     */
    McpSchema.CallToolResult requireStructuredContent(String toolName,
            McpSchema.CallToolResult result) {
        if (getOutputContract(toolName) == null || Boolean.TRUE.equals(result.isError())
                || result.structuredContent() != null) {
            return result;
        }
        boolean noBody = result.content() == null || result.content().isEmpty()
                || result.content().stream().allMatch(content ->
                        content instanceof McpSchema.TextContent text
                                && (text.text() == null || text.text().isEmpty()));
        return textResult("Tool '" + toolName + "' declares an outputSchema, but "
                + (noBody ? "the upstream answered with no body" : "its output is not a JSON object"),
                true);
    }

    /**
     * Handle an MCP tool call.
     *
     * @param toolName the name of the tool to invoke
     * @param arguments the tool input arguments (from MCP CallToolRequest)
     * @return the tool result
     */
    public McpSchema.CallToolResult handleToolCall(String toolName, Map<String, Object> arguments)
            throws Exception {

        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        Span span = telemetry.startToolHandlerSpan(toolName);
        long startNanos = System.nanoTime();
        String status = "OK";
        // A client that asked to see what the call does (#73): only a tool this adapter serves,
        // so an unknown one keeps its plain protocol error
        boolean logged = ExecutionLog.isActive() && toolSpecs.containsKey(toolName);
        if (logged) {
            ExecutionLog.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER,
                    "Tool '" + toolName + "' started");
        }
        try (Scope scope = span.makeCurrent();
                OperationStepExecutor.UpstreamErrorBodies keep =
                        OperationStepExecutor.keepUpstreamErrorBodies()) {
            McpSchema.CallToolResult result;
            try {
                result = withDeclaredContent(toolName, arguments,
                        doHandleToolCall(toolName, arguments));
            } catch (Exception e) {
                // A claim the caller's token does not carry (#998), found by a step, a flow or
                // the tool's 'with': an error result naming it, never a protocol error
                // So is a consumed oauth2 adapter that could not get an access token (#260)
                if (CallerClaimMissingException.find(e) == null
                        && TokenUnavailableException.find(e) == null) {
                    throw e;
                }
                result = errorResult("", "Caller claim or access token missing for tool '"
                        + toolName + "'", e);
            }
            result = requireStructuredContent(toolName, result);
            if (result.isError() != null && result.isError()) {
                status = "ERROR";
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "tool returned error");
                telemetry.getMetrics().recordRequestError("mcp", toolName, "handled_error");
                if (logged) {
                    ExecutionLog.log(ExecutionLog.Level.ERROR, ExecutionLog.CALL_LOGGER,
                            "Tool '" + toolName + "' returned an error result after "
                                    + ExecutionLog.millisSince(startNanos) + " ms");
                }
            } else if (logged) {
                ExecutionLog.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER,
                        "Tool '" + toolName + "' finished in "
                                + ExecutionLog.millisSince(startNanos) + " ms");
            }
            return result;
        } catch (Exception e) {
            status = "ERROR";
            // A question for the client is no failure: its step already said it waits for input
            if (logged && !(e instanceof InputRequiredException)
                    && !(e instanceof InteractionPendingException)) {
                ExecutionLog.log(ExecutionLog.Level.ERROR, ExecutionLog.CALL_LOGGER,
                        "Tool '" + toolName + "' failed after "
                                + ExecutionLog.millisSince(startNanos) + " ms: "
                                + ExecutionLog.failureOf(e));
            }
            TelemetryBootstrap.recordError(span, e);
            telemetry.getMetrics().recordRequestError("mcp", toolName,
                    e.getClass().getSimpleName());
            throw e;
        } finally {
            double durationSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            telemetry.getMetrics().recordRequest("mcp", toolName, status, durationSec);
            TelemetryBootstrap.endSpan(span);
        }
    }

    /**
     * @return the tool {@link #handleToolCall} runs for this name, or {@code null} when it knows
     *         none: found by the tool's name, which is not always its key in the adapter's map
     */
    McpServerToolSpec toolSpec(String toolName) {
        return toolName == null ? null : toolSpecs.get(toolName);
    }

    McpSchema.CallToolResult doHandleToolCall(String toolName, Map<String, Object> arguments)
            throws Exception {

        McpServerToolSpec toolSpec = toolSpecs.get(toolName);
        if (toolSpec == null) {
            throw new UnknownToolException(toolName);
        }

        // Keep only the declared arguments: an undeclared one could replace a value the
        // operator provides, such as an environment parameter.
        arguments = declaredArguments(toolName, arguments);

        // Use the declared default of an input the caller left out or passed as null (#979), so
        // the type check, 'with', templates and bodies below all see it.
        arguments = InputDefaults.apply(getInputParameters(toolName), arguments);

        // Check the arguments against their declared types before any template sees them.
        arguments = checkArgumentTypes(toolName, arguments);

        // Files extension (experimental): a file argument is checked (inline bytes, size, type,
        // digest) before the tool runs. A refused file is an error result, as the draft asks,
        // not a protocol error
        try {
            arguments = FileInputs.check(getInputParameters(toolName), arguments,
                    maxInlineBytes);
            // A ref tool that declares its own inputs, none of them a file, still sends its
            // flow's file inputs: the call limit applies to them too
            if (toolSpec.getRef() != null
                    && !FileInputs.takesFiles(getInputParameters(toolName))) {
                arguments = FileInputs.check(
                        capability.lookupFlow(toolSpec.getRef()).getInputParameters(),
                        arguments, maxInlineBytes);
            }
        } catch (FileInputs.InvalidFileException e) {
            return textResult(e.getMessage(), true);
        }

        // The caller's validated claims, for {{auth.claims...}} templates (#998), put among the
        // arguments so the tool's 'with' can read them too. Taken from the request the transport
        // is dispatching, never from an argument.
        arguments = arguments != null ? new HashMap<>(arguments) : new HashMap<>();
        CallerClaims.putInto(arguments, CallerClaims.current());

        // Merge arguments with tool-level 'with' parameters.
        // 'with' values are Mustache templates resolved against the tool arguments,
        // allowing parameter renaming (e.g. imo → imo_number).
        // Arguments take precedence for keys not present in 'with'. A 'with' key whose value is
        // absent is removed, so a caller argument of the same name does not pass in its place.
        Map<String, Object> parameters = new HashMap<>();
        if (arguments != null) {
            parameters.putAll(arguments);
        }
        if (toolSpec.getWith() != null) {
            for (Map.Entry<String, Object> entry : toolSpec.getWith().entrySet()) {
                Object rawValue = entry.getValue();
                if (rawValue instanceof String) {
                    String strValue = (String) rawValue;
                    Object resolved = resolveWithValue(strValue, arguments);
                    if (resolved != null) {
                        parameters.put(entry.getKey(), resolved);
                    } else {
                        parameters.remove(entry.getKey());
                    }
                } else {
                    parameters.put(entry.getKey(), rawValue);
                }
            }
        }

        // Delegate to aggregate function when ref is set
        if (toolSpec.getRef() != null) {
            return applyErrorWhen(toolSpec, executeViaAggregate(toolSpec, toolName, parameters),
                    () -> parameters);
        }

        ConsumedResult found;
        try {
            boolean isOrchestrated =
                    toolSpec.getSteps() != null && !toolSpec.getSteps().isEmpty();
            boolean hasCall = toolSpec.getCall() != null;

            if (!hasCall && !isOrchestrated) {
                // Mock mode — no call, no steps: build response from output value fields
                return applyErrorWhen(toolSpec, buildMockToolResult(toolSpec, parameters),
                        () -> parameters);
            }

            if (isOrchestrated) {
                OperationStepExecutor.StepExecutionResult stepResult =
                        stepExecutor.executeSteps(toolSpec.getSteps(), parameters);

                // Apply step output mappings if defined
                if (toolSpec.getMappings() != null && !toolSpec.getMappings().isEmpty()) {
                    String mapped = stepExecutor.resolveStepMappings(
                            toolSpec.getMappings(), toolSpec.getOutputParameters(),
                            stepResult.stepContext);
                    if (mapped != null) {
                        return applyErrorWhen(toolSpec, mappedResult(toolName, mapped, false,
                                McpToolOutputSchema.Source.STEPS), stepResult::guardParameters);
                    }
                }

                return applyErrorWhen(toolSpec,
                        buildToolResult(toolSpec, stepResult.lastResult, parameters, false),
                        stepResult::guardParameters);
            }

            found = stepExecutor.execute(toolSpec.getCall(), toolSpec.getSteps(), parameters,
                    "Tool '" + toolName + "'");
        } catch (IllegalArgumentException | InputRequiredException e) {
            throw e;
        } catch (OperationStepExecutor.StepFailedException e) {
            return stepFailedResult(e, "Step failed for tool '" + toolName + "'");
        } catch (Exception e) {
            return errorResult("Error during consumed call",
                    "Error during consumed call for tool '" + toolName + "'", e);
        }

        // Map the response to MCP CallToolResult
        return applyErrorWhen(toolSpec, buildToolResult(toolSpec, found, parameters, true),
                () -> parameters);
    }

    /** The name under which {@code errorWhen} reads the tool's output. */
    static final String OUTPUT = "output";

    /** The text of a result {@code errorWhen} refuses when the tool has no output to return. */
    static final String REFUSED_WITHOUT_OUTPUT = "The tool's result was refused";

    /** The public message of an {@code errorWhen} that cannot be evaluated. */
    static final String ERROR_WHEN_FAILED = "Failed to evaluate the tool's errorWhen";

    /**
     * Answer an error result in place of a successful one when the tool's {@code errorWhen}
     * holds (#1546), such as {@code output.ok == false} for a refusal the upstream answers as a
     * success.
     *
     * <p>The guard is read like a step's {@code onlyIf}, with the capability's guard evaluation
     * limit, over {@code variables} and {@code output}, the tool's output: the JSON its text
     * holds (the text as a string when it is not JSON), or {@code null} when it has none (no
     * content, empty text, or JSON {@code null}). {@code output} wins over a variable of that
     * name. When it holds, the result is an error result whose text is the output's, without
     * {@code structuredContent}, or {@value #REFUSED_WITHOUT_OUTPUT} when there is no output.
     * A guard that cannot be evaluated answers {@value #ERROR_WHEN_FAILED} with a reference, the
     * cause going to the log only.</p>
     *
     * <p>A tool without {@code errorWhen}, an error result (a failed call never reaches this),
     * and a result whose content is not text (a binary block, a download target) are returned as
     * they are, and {@code variables} is never called.</p>
     *
     * @param variables what the guard reads besides {@code output}: the inputs, {@code with}
     *        values and {@code auth.claims}, and in {@code steps} mode the step outputs and
     *        {@code outcome.<step>}
     */
    McpSchema.CallToolResult applyErrorWhen(McpServerToolSpec toolSpec,
            McpSchema.CallToolResult result, Supplier<Map<String, Object>> variables) {
        String guard = toolSpec.getErrorWhen();
        if (guard == null || result == null || Boolean.TRUE.equals(result.isError())
                || result.meta() != null) {
            return result;
        }
        List<McpSchema.Content> content = result.content();
        String text;
        if (content == null || content.isEmpty()) {
            text = null;
        } else if (content.size() == 1 && content.get(0) instanceof McpSchema.TextContent block) {
            text = block.text();
        } else {
            return result;
        }
        JsonNode output = outputOf(text);
        boolean holds;
        try {
            Map<String, Object> values = new HashMap<>(variables.get());
            values.put(OUTPUT, output != null ? output : NullNode.getInstance());
            long limit = capability != null ? capability.getGuardEvaluationLimit()
                    : GuardManagementSpec.DEFAULT_EVALUATION_LIMIT;
            holds = StepGuard.holdsAs("The errorWhen of tool '" + toolSpec.getName() + "'",
                    guard, values, limit);
        } catch (RuntimeException e) {
            return errorResult(ERROR_WHEN_FAILED, "The errorWhen of tool '" + toolSpec.getName()
                    + "' could not be evaluated", e);
        }
        if (!holds) {
            return result;
        }
        return textResult(output != null ? text : REFUSED_WITHOUT_OUTPUT, true);
    }

    /**
     * The output {@code errorWhen} reads from the text of a result: its JSON, or the text as a
     * string when it is not one complete JSON value; {@code null} for no text, empty text or JSON {@code null}.
     */
    private static JsonNode outputOf(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        JsonNode output;
        try {
            output = STRICT_JSON.readTree(text);
        } catch (JacksonException e) {
            return JSON.getNodeFactory().stringNode(text);
        }
        if (output == null || output.isMissingNode()) {
            return JSON.getNodeFactory().stringNode(text);
        }
        return output.isNull() ? null : output;
    }

    /**
     * Replace the content of a tool's result with the blocks its {@code content} declares
     * (#1214), rendered against the tool's arguments and the top-level properties of its JSON
     * output, in that order of precedence: the output wins on a shared name.
     *
     * <p>Only a successful result whose content is its output as text (one text block, or none
     * for an empty answer) is changed, keeping its {@code structuredContent}. An error result, a
     * binary block from an upstream with {@code outputRawFormat: binary} and a download target
     * ({@code _meta}) are returned as they are. A block that cannot be rendered (image or audio
     * data that is not base64, a resource the adapter does not serve or whose read fails) makes
     * the whole result an error result, never a partial one.</p>
     *
     * @param toolName  the invoked tool name
     * @param arguments the caller's arguments
     * @param result    the tool's default result
     * @return the result to send
     */
    McpSchema.CallToolResult withDeclaredContent(String toolName, Map<String, Object> arguments,
            McpSchema.CallToolResult result) {
        McpServerToolSpec toolSpec = toolSpec(toolName);
        if (toolSpec == null || toolSpec.getContent().isEmpty() || result == null
                || Boolean.TRUE.equals(result.isError()) || result.meta() != null
                || !isOutputText(result.content())) {
            return result;
        }
        Map<String, Object> values = argumentValues(toolName, arguments);
        values.putAll(outputProperties(result.content()));

        List<McpSchema.Content> blocks = new ArrayList<>();
        try {
            for (McpToolContentSpec item : toolSpec.getContent()) {
                blocks.addAll(renderContent(toolName, item, values));
            }
        } catch (IllegalArgumentException | EmbeddedResourceDeniedException e) {
            return textResult(e.getMessage(), true);
        } catch (Exception e) {
            return errorResult("The content of the tool result could not be built",
                    "Content of tool '" + toolName + "' could not be built", e);
        }
        if (result.structuredContent() != null) {
            // MCP 2026-07-28 (Tools, Structured Content): a tool that returns structured content
            // SHOULD also return its serialized JSON in a TextContent block, for a client that
            // reads text only. It follows the declared blocks, which keep their positions.
            blocks.add(textContent(JSON.writeValueAsString(result.structuredContent())));
        }
        return new McpSchema.CallToolResult(blocks, false, result.structuredContent(), null);
    }

    /**
     * The values a tool's declared {@code content} is rendered with before its output is known:
     * the declared arguments, with their defaults.
     */
    private Map<String, Object> argumentValues(String toolName, Map<String, Object> arguments) {
        Map<String, Object> values = new HashMap<>();
        Map<String, Object> declared = InputDefaults.apply(getInputParameters(toolName),
                declaredArguments(toolName, arguments));
        if (declared != null) {
            values.putAll(declared);
        }
        return values;
    }

    /**
     * The URIs of the resources a tool's declared {@code content} embeds, rendered with the
     * declared arguments only; a URI with a placeholder that names a property of the tool's
     * output is left out, since it is only known once the tool ran, and {@link McpServerAdapter#readEmbeddedResource} checks that URI
     * when it reads it. Empty for an unknown tool or one without {@code content}.
     */
    List<String> embeddedUris(String toolName, Map<String, Object> arguments) {
        McpServerToolSpec toolSpec = toolSpec(toolName);
        if (toolSpec == null || toolSpec.getContent().isEmpty()) {
            return List.of();
        }
        Map<String, Object> values = argumentValues(toolName, arguments);
        List<String> uris = new ArrayList<>();
        for (McpToolContentSpec item : toolSpec.getContent()) {
            if (item.getResource() != null && PLACEHOLDER.matcher(item.getResource())
                    .results().allMatch(m -> values.containsKey(m.group(1)))) {
                uris.add(Resolver.resolveMustacheTemplate(item.getResource(), values));
            }
        }
        return uris;
    }

    /** Whether a result's content is a tool output as text: one text block, or no block. */
    private static boolean isOutputText(List<McpSchema.Content> content) {
        return content == null || content.isEmpty()
                || (content.size() == 1 && content.get(0) instanceof McpSchema.TextContent);
    }

    /**
     * The top-level properties of the JSON object a text result carries, or none when it carries
     * something else.
     */
    static Map<String, Object> outputProperties(List<McpSchema.Content> content) {
        if (content == null || content.isEmpty()
                || !(content.get(0) instanceof McpSchema.TextContent text)
                || text.text() == null || text.text().isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = JSON.readTree(text.text());
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            return JSON.convertValue(node, new TypeReference<Map<String, Object>>() {});
        } catch (JacksonException | IllegalArgumentException e) {
            return Map.of();
        }
    }

    /**
     * Render one declared content item as MCP content blocks: one block, or one embedded resource
     * per content item a resource read returns (a read returns one).
     *
     * @throws IllegalArgumentException when image or audio data is not valid base64, or the
     *                                  adapter serves no resource at the rendered URI
     * @throws Exception                when the read of an embedded resource fails
     */
    List<McpSchema.Content> renderContent(String toolName, McpToolContentSpec item,
            Map<String, Object> values) throws Exception {
        if (item.getImage() != null) {
            return List.of(McpSchema.ImageContent.builder(
                    renderData(toolName, "Image", item.getImage().getData(), values),
                    item.getImage().getMimeType()).build());
        }
        if (item.getAudio() != null) {
            return List.of(McpSchema.AudioContent.builder(
                    renderData(toolName, "Audio", item.getAudio().getData(), values),
                    item.getAudio().getMimeType()).build());
        }
        if (item.getResource() != null) {
            return embedResource(toolName,
                    Resolver.resolveMustacheTemplate(item.getResource(), values));
        }
        String text = Resolver.resolveMustacheTemplate(item.getText(), values);
        return List.of(textContent(text != null ? text : ""));
    }

    /**
     * Render base64 data: checked once rendered, since an input or output may carry it. MCP
     * requires base64, and a client must not receive anything else as image or audio data.
     */
    private static String renderData(String toolName, String kind, String template,
            Map<String, Object> values) {
        String rendered = Resolver.resolveMustacheTemplate(template, values);
        String data = rendered != null ? rendered.replaceAll("\\s", "") : "";
        if (data.isEmpty() || !PromptHandler.isBase64(data)) {
            throw new IllegalArgumentException(
                    kind + " data of tool '" + toolName + "' is not valid base64");
        }
        return data;
    }

    /**
     * Embed the resource at {@code uri}, read from the same adapter as {@code resources/read}
     * reads it.
     */
    private List<McpSchema.Content> embedResource(String toolName, String uri) throws Exception {
        if (resourceReader == null) {
            throw new IllegalArgumentException("Tool '" + toolName + "' embeds resource '" + uri
                    + "', but this adapter serves no resources");
        }
        List<ResourceHandler.ResourceContent> contents;
        try {
            contents = resourceReader.read(uri);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Tool '" + toolName
                    + "' could not embed resource '" + uri + "': " + e.getMessage(), e);
        }
        List<McpSchema.Content> blocks = new ArrayList<>();
        for (ResourceHandler.ResourceContent c : contents) {
            McpSchema.ResourceContents resource = c.blob != null
                    ? McpSchema.BlobResourceContents.builder(c.uri, c.blob)
                            .mimeType(c.mimeType).meta(c.meta).build()
                    : McpSchema.TextResourceContents.builder(c.uri,
                            c.text != null ? c.text : "").mimeType(c.mimeType).meta(c.meta)
                            .build();
            blocks.add(McpSchema.EmbeddedResource.builder(resource).build());
        }
        return blocks;
    }

    /**
     * Keep the arguments declared by the tool's input parameters (see
     * {@link #getInputParameters}) and drop the others. An undeclared argument used to reach the
     * consumed call and replace a value with the same name that the operator provides, such as
     * an {@code in: environment} parameter (GHSA-23xc-9c84-r6qv).
     */
    private Map<String, Object> declaredArguments(String toolName,
            Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return arguments;
        }
        Map<String, Object> kept = new HashMap<>();
        for (InputParameterSpec param : getInputParameters(toolName)) {
            if (arguments.containsKey(param.getName())) {
                kept.put(param.getName(), arguments.get(param.getName()));
            }
        }
        return kept;
    }

    /**
     * Check each argument against the declared type of its input parameter (tool-level, or the
     * aggregate flow's when the tool declares none), the same way the REST adapter does. A
     * structured JSON body keeps a placeholder's JSON type, so an object passed for a string
     * parameter would otherwise reach the upstream as an object (GHSA-6359-rp48-m9j6).
     *
     * @return the arguments to use, with numbers and booleans written as text for a declared
     *         {@code string}
     * @throws IllegalArgumentException when an argument does not match its declared type
     */
    private Map<String, Object> checkArgumentTypes(String toolName,
            Map<String, Object> arguments) {
        List<InputParameterSpec> declared = getInputParameters(toolName);
        if (arguments == null || declared.isEmpty()) {
            return arguments;
        }
        Map<String, Object> checked = new HashMap<>(arguments);
        for (InputParameterSpec param : declared) {
            if (checked.containsKey(param.getName())) {
                checked.put(param.getName(),
                        Resolver.requireDeclaredInputType(param, checked.get(param.getName())));
            }
        }
        return checked;
    }

    /**
     * Execute a tool call by delegating to its referenced aggregate flow.
     */
    private McpSchema.CallToolResult executeViaAggregate(McpServerToolSpec toolSpec,
            String toolName, Map<String, Object> parameters) throws Exception {
        try {
            AggregateFlow fn = capability.lookupFlow(toolSpec.getRef());
            FlowResult result = fn.execute(parameters);

            if (result.isMock()) {
                String json = JSON.writeValueAsString(
                        result.mockOutput != null ? result.mockOutput
                                : JSON.createObjectNode());
                return textResult(json, false);
            }

            if (result.hasMappedOutput()) {
                McpToolOutputSchema.Source source = fn.getSteps() != null
                        && !fn.getSteps().isEmpty()
                                ? McpToolOutputSchema.Source.STEPS
                                : McpToolOutputSchema.Source.CALL;
                return mappedResult(toolName, result.mappedOutput, false, source);
            }

            // A single-call flow that shapes no output passes its operation's result through:
            // the operation's outputParameters then apply, as on a direct call (#1321)
            return buildToolResult(toolSpec, result.lastResult, parameters,
                    fn.passesOperationResultThrough(capability));
        } catch (FileInputs.InvalidFileException e) {
            // A file the flow refused: an error result, as when the tool checks it itself
            return textResult(e.getMessage(), true);
        } catch (IllegalArgumentException | InputRequiredException e) {
            throw e;
        } catch (OperationStepExecutor.StepFailedException e) {
            return stepFailedResult(e,
                    "Aggregate flow step failed for tool '" + toolName + "'");
        } catch (OutputSelectionException e) {
            // A select: single output of the flow matched no element, or several (#1104)
            return textResult(e.getMessage(), true);
        } catch (Exception e) {
            return errorResult("Error during aggregate function call",
                    "Error during aggregate function call for tool '" + toolName + "'", e);
        }
    }

    /**
     * Build an MCP CallToolResult from output parameter {@code value} fields (mock mode).
     * Mustache templates in values are resolved against the given parameters.
     */
    private McpSchema.CallToolResult buildMockToolResult(McpServerToolSpec toolSpec,
            Map<String, Object> parameters) throws IOException {
        JsonNode mockRoot = Resolver.buildMockData(toolSpec.getOutputParameters(), JSON,
                parameters);

        String json = JSON.writeValueAsString(mockRoot != null ? mockRoot : JSON.createObjectNode());
        return textResult(json, false);
    }

    /**
     * Build an error tool result that carries only a generic message and a correlation
     * identifier; the exception detail is logged under that identifier. See
     * {@link ErrorReference}.
     */
    private static McpSchema.CallToolResult errorResult(String publicMessage, String logContext,
            Throwable cause) {
        // A template read a claim the caller's token does not carry (#998): say which, whatever
        // the step that found it, rather than report an upstream failure.
        CallerClaimMissingException missing = CallerClaimMissingException.find(cause);
        if (missing != null) {
            String reference = ErrorReference.record(Level.INFO, logContext, missing);
            return textResult(ErrorReference.withReference(missing.getMessage(), reference), true);
        }
        // A consumed oauth2 adapter could not get an access token (#260): name the adapter, so
        // the agent can tell an outage from a refusal; the API itself was never called
        TokenUnavailableException unavailable = TokenUnavailableException.find(cause);
        if (unavailable != null) {
            String reference = ErrorReference.record(Level.WARNING, logContext, unavailable);
            return textResult(ErrorReference.withReference(unavailable.getMessage()
                    + "; retry in " + unavailable.getRetryAfterSeconds() + " s", reference), true);
        }
        // The MCP server refused the adapter's token for a missing scope (#1220): name the
        // scopes it asked for, so the operator can grant them or declare them
        InsufficientScopeException insufficient = InsufficientScopeException.find(cause);
        if (insufficient != null) {
            String reference = ErrorReference.record(Level.WARNING, logContext, insufficient);
            return textResult(ErrorReference.withReference(insufficient.getMessage(),
                    reference), true);
        }
        String ref = ErrorReference.record(Level.WARNING, logContext, cause);
        return textResult(ErrorReference.withReference(publicMessage, ref), true);
    }

    /**
     * The result of a tool whose step failed. An upstream HTTP error gives the agent the same
     * answer as a {@code call:}: an error result with the upstream body, so it can tell an expired
     * key from a missing scope or a rate limit (#925, #879). No answer at all is reported with an
     * error reference, the cause staying in the log (#873).
     */
    static McpSchema.CallToolResult stepFailedResult(
            OperationStepExecutor.StepFailedException e, String logContext) {
        int status = e.getStatusCode();
        if (ConsumedResult.noResponseReceived(status)) {
            return errorResult("An upstream call failed", logContext, e);
        }
        if (status >= 200 && status < 300) {
            // The upstream answered, but no success criterion accepted the answer: say so,
            // rather than report a missing entity for a 2xx (#1168)
            return textResult(e.getMessage(), true);
        }
        if (e.getUpstreamBody() == null || e.getUpstreamBody().isEmpty()) {
            return textResult(bodilessErrorText(status,
                    Status.valueOf(status).getReasonPhrase(), e.getPublicReason()), true);
        }
        return textResult(e.getUpstreamBody(), true);
    }

    /**
     * The text of an error result for a failure without a body. The adapter's generic reason,
     * such as "The database rejected an input value" for a SQL call, tells the agent what went
     * wrong; without one, the status line is all there is (#1546).
     *
     * @param status       the failure's HTTP-equivalent status
     * @param phrase       the reason phrase of the status line
     * @param publicReason the adapter's generic reason ({@link ConsumedResult#publicReason()}),
     *                     or {@code null}
     */
    static String bodilessErrorText(int status, String phrase, String publicReason) {
        if (publicReason != null && !publicReason.isEmpty()) {
            return publicReason + " (HTTP " + status + ")";
        }
        return "No response entity received (HTTP " + status + " " + phrase + ")";
    }

    /**
     * Build an MCP CallToolResult from a consumed result.
     *
     * <p>The tool's own {@code outputParameters} win. Without them, a direct call
     * ({@code directCall}) returns the consumed operation's {@code outputParameters} applied to
     * the upstream document, as a step would get them (#1321). Otherwise the raw document is
     * returned.</p>
     *
     * @param parameters the tool's inputs, which the placeholders of its output mappings read
     * @param directCall whether {@code found} is the result of a single direct {@code call:},
     *                   rather than the last result of a sequence of steps
     */
    private McpSchema.CallToolResult buildToolResult(McpServerToolSpec toolSpec,
            ConsumedResult found, Map<String, Object> parameters, boolean directCall)
            throws IOException {

        if (found == null) {
            return textResult("No response received: no matching client adapter found", true);
        }

        int statusCode = found.status();
        if (found.noResponseReceived()) {
            // A connector code such as 1001 is not an HTTP status: report it like a failed step (#873)
            Throwable cause = found.failureCause();
            found.release();
            return errorResult("An upstream call failed", "Tool '" + toolSpec.getName()
                    + "' got no response (status " + statusCode + ")", cause);
        }
        boolean isError = found.outcome() != Outcome.SUCCESS;
        boolean hasBody = found.hasBody();

        if (!isError && !hasBody) {
            return new McpSchema.CallToolResult(Collections.emptyList(),
                    false, null, null);
        } else if (!hasBody) {
            return textResult(bodilessErrorText(statusCode, found.reason(),
                    found.publicReason()), true);
        }

        // Binary path: the consumed operation declared `outputRawFormat: binary`. Buffer the raw
        // bytes under the maxBinarySize cap and emit the MIME-appropriate MCP content block
        // (ImageContent / AudioContent / EmbeddedResource). outputParameters mappings are skipped —
        // they are nonsensical for raw bytes. See capability-binary-content.md §4.4 / §8.2.
        if (found.operation().isBinary()) {
            return buildBinaryToolResult(toolSpec, found, isError);
        }

        // Buffer entity text before any mapping to avoid double-read issues
        String responseText = found.text();

        // Apply output parameter mappings if defined, converting from the declared format. A
        // select: single output that matches no element, or several, answers an error (#1104).
        // An upstream error is never run through a selecting output: it would answer "no match"
        // or null in place of the error, so the error body is returned as it is.
        boolean ownOutput = toolSpec.getOutputParameters() != null
                && !toolSpec.getOutputParameters().isEmpty();
        boolean selectsFromError = isError && toolSpec.getOutputParameters() != null
                && toolSpec.getOutputParameters().stream()
                        .anyMatch(OutputSelection::isSelective);
        String mapped;
        try {
            mapped = toolSpec.getOutputParameters() != null
                    && !toolSpec.getOutputParameters().isEmpty() && !selectsFromError
                    && responseText != null && !responseText.isEmpty()
                            ? stepExecutor.mapResult(found, toolSpec.getOutputParameters(),
                                    parameters)
                            : null;
        } catch (OutputSelectionException e) {
            return textResult(e.getMessage(), true);
        } catch (CallerClaimMissingException e) {
            // A placeholder read a claim the caller's token does not carry (#998)
            return errorResult("A claim is missing", "Tool '" + toolSpec.getName()
                    + "' read a missing caller claim", e);
        }
        // A mapping that finds nothing in an upstream error is not an answer: the error body is
        // returned as it is, as for a selecting output
        if (mapped != null && !(isError && "null".equals(mapped))) {
            return mappedResult(toolSpec.getName(), mapped, isError,
                    McpToolOutputSchema.Source.CALL);
        }

        // Otherwise a direct call gets the consumed operation's outputParameters (#1321)
        String operationOutput = !ownOutput && directCall
                ? stepExecutor.mapOperationOutput(found)
                : null;
        if (operationOutput != null) {
            return mappedResult(toolSpec.getName(), operationOutput, false,
                    McpToolOutputSchema.Source.CALL);
        }

        // Fall back to the raw response: no output declared, a body that is not JSON, or a
        // scalar document. A declared mapping that finds nothing in an object or array answered
        // null above, never the raw document (#1547)
        return textResult(responseText != null ? responseText : "", isError);
    }

    /**
     * Build an MCP {@code CallToolResult} for a binary upstream response.
     *
     * <p>The raw bytes are buffered under the per-operation {@code maxBinarySize} cap (falling back
     * to the adapter-level {@code maxBinarySize}, then the engine default 10&nbsp;MiB) and
     * base64-encoded into the MIME-appropriate content block via
     * {@link #buildBinaryContent}. {@code outputParameters} mappings are skipped with an INFO log
     * (§4.6). When the upstream payload exceeds the cap, an error result is returned rather than an
     * exception, so the agent receives a usable diagnostic.</p>
     */
    private McpSchema.CallToolResult buildBinaryToolResult(McpServerToolSpec toolSpec,
            ConsumedResult found, boolean isError) {
        if (toolSpec.getOutputParameters() != null && !toolSpec.getOutputParameters().isEmpty()) {
            Context.getCurrentLogger().info(
                    "Skipping outputParameters mappings for tool '" + toolSpec.getName()
                            + "': response is binary (" + found.mediaType() + ")");
        }

        byte[] bytes;
        try {
            bytes = found.bytes(found.operation().maxBinaryBytes(maxBinarySize));
        } catch (OperationStepExecutor.BinarySizeExceededException e) {
            Context.getCurrentLogger().warning(
                    "Binary tool response exceeded maxBinarySize for '" + toolSpec.getName()
                            + "': " + e);
            return textResult("Upstream response exceeded maxBinarySize (limit="
                    + e.getMaxBytes() + " bytes)", true);
        } catch (IOException e) {
            return errorResult("Error buffering binary response",
                    "Error buffering binary tool response for '" + toolSpec.getName() + "'", e);
        }

        if (bytes == null) {
            return textResult("No binary response entity received", true);
        }

        String mediaType = found.mediaType() != null
                ? found.mediaType()
                : "application/octet-stream";
        // Files extension: a result above the inline threshold is served from a short-lived link
        // instead, to a client that accepts download targets
        if (!isError && fileDownloads != null) {
            McpSchema.CallToolResult download = fileDownloads.hosted(toolSpec.getName(), bytes,
                    mediaType, McpCallContext.principal());
            if (download != null) {
                return download;
            }
        }
        McpSchema.Content content = buildBinaryContent(toolSpec.getName(), bytes, mediaType);
        return new McpSchema.CallToolResult(List.of(content), isError, null, null);
    }

    /**
     * Dispatch a base64-encoded binary payload to the MCP content block that matches its MIME type
     * (§4.4):
     *
     * <ul>
     *   <li>{@code image/*} → {@link McpSchema.ImageContent}</li>
     *   <li>{@code audio/*} → {@link McpSchema.AudioContent}</li>
     *   <li>anything else → {@link McpSchema.EmbeddedResource} wrapping a transient
     *       {@link McpSchema.BlobResourceContents} with a generated, non-addressable URI of the
     *       form {@code ikanos://transient/{capability}/{toolName}/{uuid}}</li>
     * </ul>
     *
     * @param toolName  the invoked tool name (used in the transient resource URI)
     * @param bytes     the raw response bytes
     * @param mediaType the resolved upstream/contract media type (never {@code null})
     * @return the MIME-appropriate MCP content block
     */
    McpSchema.Content buildBinaryContent(String toolName, byte[] bytes, String mediaType) {
        String data = Base64.getEncoder().encodeToString(bytes);
        String lower = mediaType.toLowerCase();

        if (lower.startsWith("image/")) {
            return McpSchema.ImageContent.builder(data, mediaType).build();
        }
        if (lower.startsWith("audio/")) {
            return McpSchema.AudioContent.builder(data, mediaType).build();
        }

        String capabilityName = exposeNamespace != null ? exposeNamespace : "ikanos";
        String uri = "ikanos://transient/" + capabilityName + "/" + toolName + "/"
                + UUID.randomUUID();
        McpSchema.BlobResourceContents blob =
                McpSchema.BlobResourceContents.builder(uri, data).mimeType(mediaType).build();
        return McpSchema.EmbeddedResource.builder(blob).build();
    }

    /**
     * Resolve a {@code with} value. Handles two syntaxes:
     * <ul>
     *   <li>Namespace-qualified reference ({@code namespace.paramName}) per §3.15.1 —
     *       resolved by looking up {@code paramName} in the caller's arguments.</li>
     *   <li>Mustache template — resolved by {@link Resolver#resolveValue}: a whole-value
     *       placeholder ({@code {{paramName}}}) passes the argument with its type.</li>
     * </ul>
     *
     * @return the resolved value, or {@code null} if the referenced parameter was not provided
     *         by the caller
     */
    private Object resolveWithValue(String value, Map<String, Object> arguments) {
        if (exposeNamespace != null && value.startsWith(exposeNamespace + ".")) {
            String paramName = value.substring(exposeNamespace.length() + 1);
            return arguments != null ? arguments.get(paramName) : null;
        }
        return Resolver.resolveValue(value, arguments);
    }

    public Capability getCapability() {
        return capability;
    }

}
