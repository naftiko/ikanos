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
package io.ikanos.engine.exposes.mcp.handler;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.AuthorizationPolicies;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.ErrorReference;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.exposes.mcp.McpToolJson;
import io.ikanos.engine.exposes.mcp.UnknownToolException;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.model.McpRequestContext;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.engine.exposes.mcp.search.ToolSearchQuery;
import io.ikanos.engine.exposes.mcp.search.ToolSearchUnavailableException;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.modelcontextprotocol.spec.McpSchema;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.restlet.Context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_REQUEST;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.exposes.mcp.McpCallContext;
import io.ikanos.engine.exposes.mcp.files.McpFileUploads;
import io.ikanos.engine.exposes.mcp.files.McpFiles;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.validation.FileInputs;

/**
 * The tools/call handler.
 *
 * <p>In deferred mode, two meta-tools exist besides the declared tools: the search meta-tool,
 * which returns the full definitions of the best-matching tools, and the call meta-tool, which
 * calls one of them by name. A direct call of a declared tool works in every mode.</p>
 */
public class ToolsCallHandler extends McpCallHandler {

    /** For the static methods, which have no handler instance: the same mapper as MAPPER. */
    private static final ObjectMapper JSON = IkanosMappers.json();

    public static final String METHOD_NAME = "tools/call";

    static final String NO_MATCH_HINT = "No tools matched. Try broader keywords or remove filters.";
    static final String SEARCH_UNAVAILABLE = "Tool search is unavailable on this endpoint.";

    /** The field of a search result entry that lists the scopes a call of the tool requires. */
    public static final String REQUIRED_SCOPES = "requiredScopes";

    public ToolsCallHandler(McpServerAdapter adapter, List<McpHeader> requiredHeaders, List<DispatchPreProcessor> preProcessors, List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        return handle(requestBody, McpRequestContext.of(adapter.getToolSearchCatalog()));
    }

    @Override
    public HandlerResult handle(JsonNode requestBody, McpRequestContext context) {
        JsonNode idNode = requestBody.get("id");
        JsonNode params = requestBody.get("params");

        if (params == null) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: missing params"));
        }

        String toolName = params.path("name").asString("");
        JsonNode argumentsNode = params.get("arguments");
        ToolSearchCatalog catalog = adapter.getToolSearchCatalog();

        if (context.mode() == ToolSearchMode.DEFERRED) {
            if (catalog.isSearchTool(toolName)) {
                // Files extension (experimental): a tool that takes a file is found only by a
                // request that declares the extension, as tools/list lists it
                boolean files = RequestClientCapabilities.from(params).supportsFiles();
                return new HandlerSuccessResult(
                        searchTools(catalog, argumentsNode, context, files));
            }
            if (catalog.isCallTool(toolName)) {
                return new HandlerSuccessResult(callTool(catalog, argumentsNode));
            }
        }
        return callDeclaredTool(idNode, params, toolName, argumentsNode);
    }

    /** Calls a declared tool by name, as a client does with a plain {@code tools/call}. */
    @SuppressWarnings("unchecked")
    private HandlerResult callDeclaredTool(JsonNode idNode, JsonNode params, String toolName,
            JsonNode argumentsNode) {
        RequestClientCapabilities capabilities = RequestClientCapabilities.from(params);
        String principal = McpCallContext.principal();

        try {
            Map<String, Object> arguments = argumentsNode != null
                    ? MAPPER.treeToValue(argumentsNode, Map.class)
                    : new ConcurrentHashMap<>();

            // Files extension: a file sent out of band is answered with an upload request, and
            // the retry that presents its requestState runs the tool once the bytes are
            // confirmed. Before any task is created, as the draft asks.
            McpFileUploads uploads = adapter.getFileUploads();
            // A policy decides before the upload round makes any upstream call (a presign, a
            // verify, a hosted slot), on the initial call and on the retry; the tool then does
            // not ask again for this request (#1068)
            boolean allowed = false;
            if (uploads != null && uploads.takesUploads(toolName)) {
                allowed = adapter.getToolHandler().allowedBeforeUpload(toolName, arguments);
                HandlerResult uploadRound = uploadRound(uploads, idNode, params, toolName,
                        argumentsNode, arguments, capabilities, principal, allowed);
                if (uploadRound != null) {
                    return uploadRound;
                }
            }
            boolean askedAlready = allowed;

            // The adapter advertises upload, and this tool cannot take a file out of band: a
            // request that did not declare upload is told which capability it lacks, not that
            // the data is missing (the draft's Errors table)
            if (uploads != null && !uploads.takesUploads(toolName) && adapter.takesFiles(toolName)
                    && !capabilities.acceptsUploads()
                    && uploads.sendsFileWithoutData(adapter.getToolInputParameters(toolName),
                            arguments)) {
                return missingCapability(idNode, "Tool '" + toolName + "' takes a file without"
                        + " its data only out of band; it needs the files extension's upload"
                        + " setting", McpFiles.uploadCapability(MAPPER));
            }

            // Tasks (SEP-2663): the server decides per request. A task is returned only when the
            // tool's flow declares mode: task, the capability is durable, and this request
            // declares the tasks extension; otherwise the call is answered synchronously.
            if (adapter.getTaskService() != null && adapter.isTaskTool(toolName)) {
                if (capabilities.supportsTasks()) {
                    // A task that may ask needs a client that can answer, in every mode it may
                    // ask in: fail before creating one that could never be answered (SEP-2663
                    // input requests).
                    java.util.Set<String> modes = adapter.elicitationModes(toolName);
                    if (!modes.isEmpty()) {
                        HandlerResult missing = missingElicitationModes(idNode, params,
                                "Tool '" + toolName + "'", modes);
                        if (missing != null) {
                            return missing;
                        }
                    }
                    String entry =
                            "mcp:" + adapter.getMcpServerSpec().getNamespace() + "/" + toolName;
                    // The task runs on another thread: it keeps the caller's validated claims
                    // for {{auth.claims...}} templates (#998), taken from this request, and
                    // whether it came without a credential, for the reads it makes
                    Map<String, Object> caller = CallerClaims.current();
                    boolean anonymous = CallerClaims.isAnonymous();
                    // A policy decides before the task exists, so a refused call is refused
                    // now, not as a failed task (#1068)
                    boolean decided = askedAlready
                            || adapter.getToolHandler().allowedBeforeTask(toolName, arguments);
                    return new HandlerSuccessResult(adapter.getTaskService().create(entry,
                            principal, argumentsNode, () -> CallerClaims.runAs(caller, anonymous,
                                    () -> decided
                                            ? AuthorizationPolicies.runAllowed(
                                                    () -> callTool(toolName, arguments))
                                            : callTool(toolName, arguments))));
                }
                // A client without tasks is answered synchronously only when the flow is expected
                // to finish within the synchronous budget.
                Long expected = adapter.expectedDurationMs(toolName);
                if (expected != null && expected > SYNC_BUDGET_MS) {
                    return missingCapability(idNode, "Tool '" + toolName
                            + "' runs longer than a synchronous call allows; it needs the tasks extension",
                            requiredExtension(RequestClientCapabilities.TASKS_EXTENSION));
                }
            }

            // Files extension: only a call answered here may return download targets, never a
            // task, whose result may be read long after its link has expired
            boolean downloads = capabilities.acceptsDownloads();
            return inRounds(idNode, params, "Tool '" + toolName + "'", toolName,
                    argumentsNode, () -> McpFiles.withDownloads(downloads,
                            () -> askedAlready
                                    ? AuthorizationPolicies.runAllowed(
                                            () -> callTool(toolName, arguments))
                                    : callTool(toolName, arguments)));
        } catch (IllegalArgumentException e) {
            // An unknown tool, or a request the server can't take before the tool runs: a
            // protocol error. A bad argument the tool raises is a tool result (callTool).
            Context.getCurrentLogger().log(Level.SEVERE, "Error handling tools call", e);
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        } catch (Exception e) {
            AuthorizationPolicies.PolicyDeniedException denied =
                    AuthorizationPolicies.PolicyDeniedException.find(e);
            if (denied != null) {
                return forbidden(idNode, denied);
            }
            return new HandlerSuccessResult(executionFailure(e));
        }
    }

    /**
     * The answer to a call its tool's policy refused (#1068): the JSON-RPC error of a call whose
     * token lacks a scope, {@code -32600} "Forbidden", and {@code 403} on the HTTP response, without the
     * {@code insufficient_scope} challenge, since no other token would change the answer. The message never carries the policy's answer; it names the error
     * reference when the policy failed rather than refused. The MCP server answers a
     * {@code -32600} error with {@code 400}, so the authorization interceptor marks the HTTP
     * response and the MCP endpoint's filter sets {@code 403} once the reply is written
     * ({@link AuthorizationPolicies#applyRefusal}).
     */
    static HandlerResult forbidden(JsonNode idNode,
            AuthorizationPolicies.PolicyDeniedException denied) {
        return new HandlerFailureResult(INVALID_REQUEST, buildJsonRpcError(idNode,
                INVALID_REQUEST.getCode(), denied.getMessage()));
    }

    /**
     * One round of an out-of-band upload (draft files extension), or {@code null} when the call
     * is not one: it sends every file inline, or presents the {@code requestState} of another
     * kind of round.
     *
     * <p>The initial call gets an {@code upload_required} result, or {@code -32021} when it
     * did not declare {@code upload}. The retry that presents the upload request's
     * {@code requestState} is answered in the draft's order: the state is verified and bound to
     * the tool, its arguments and the principal ({@code -32602} otherwise), the bytes of each file
     * are confirmed (an error result otherwise), the state is consumed when the tool is unsafe to
     * run twice ({@code -32602} when another retry consumed it first), then the tool runs.</p>
     */
    private HandlerResult uploadRound(McpFileUploads uploads, JsonNode idNode, JsonNode params,
            String toolName, JsonNode argumentsNode, Map<String, Object> arguments,
            RequestClientCapabilities capabilities, String principal, boolean allowed)
            throws Exception {
        String digest = McpRequestState.digest(METHOD_NAME, toolName, argumentsNode);
        String token = params.path("requestState").asString(null);
        if (token != null && !token.isEmpty()) {
            // The Restlet server claims an upload state from the SDK's codec by its prefix, and
            // a client may prefix any state it holds
            boolean claimed = token.startsWith(McpFileUploads.UPLOAD_STATE_PREFIX);
            McpRequestState.Content state = adapter.getRequestState().open(
                    claimed ? token.substring(McpFileUploads.UPLOAD_STATE_PREFIX.length()) : token,
                    principal, digest);
            if (state.uploads() == null) {
                if (claimed) {
                    // Claimed from the codec as an upload state, so no other round can take it
                    throw new IllegalArgumentException("requestState is not an upload state");
                }
                return null;
            }
            // Hosted bytes stay until the requestState expires, as the draft asks (the purge on
            // their expiry frees them): a retry that is refused or repeated can still be
            // answered, and a tool safe to run twice may run again on the same bytes. Only a
            // claimed state, which no retry can present again, frees them once its tool has run
            // A consumed state fails verification (the draft's step 1)
            if (uploads.singleUse(toolName) && uploads.claimed(state.uploads())) {
                throw new IllegalArgumentException("requestState was already used");
            }
            Map<String, FileInputs.Uploaded> confirmed;
            try {
                confirmed = uploads.confirm(toolName, state.uploads(), arguments, principal);
            } catch (FileInputs.InvalidFileException e) {
                return new HandlerSuccessResult(toolError(e.getMessage()));
            }
            boolean singleUse = uploads.singleUse(toolName);
            if (singleUse && !uploads.claim(state.uploads(), state.expiresAt())) {
                throw new IllegalArgumentException("requestState was already used");
            }
            boolean downloads = capabilities.acceptsDownloads();
            try {
                return new HandlerSuccessResult(FileInputs.withUploads(confirmed,
                        () -> McpFiles.withDownloads(downloads,
                                () -> allowed
                                        ? AuthorizationPolicies.runAllowed(
                                                () -> callTool(toolName, arguments))
                                        : callTool(toolName, arguments))));
            } finally {
                if (singleUse) {
                    // The state is claimed: no retry can read the bytes again, so they free
                    // their quota and heap budget now, not when the state expires
                    uploads.releaseHosted(toolName, state.uploads());
                }
            }
        }
        List<FileInputs.PendingFile> pending;
        try {
            pending = uploads.pending(toolName, arguments);
        } catch (FileInputs.InvalidFileException e) {
            return new HandlerSuccessResult(toolError(e.getMessage()));
        }
        if (pending.isEmpty()) {
            return null;
        }
        if (!capabilities.acceptsUploads()) {
            return missingCapability(idNode, "Tool '" + toolName + "' takes a file without its"
                    + " data only out of band; it needs the files extension's upload setting",
                    McpFiles.uploadCapability(MAPPER));
        }
        try {
            return new HandlerSuccessResult(
                    uploads.uploadRequired(toolName, arguments, pending, principal, digest));
        } catch (FileInputs.InvalidFileException e) {
            return new HandlerSuccessResult(toolError(e.getMessage()));
        }
    }

    /**
     * Runs the search meta-tool. Input errors are tool errors ({@code isError}), which the model
     * can act on, not JSON-RPC errors. A tag filter on the endpoint URL also limits the search,
     * so a client scoped to some tags never finds the others.
     */
    ObjectNode searchTools(ToolSearchCatalog catalog, JsonNode arguments,
            McpRequestContext context) {
        return searchTools(catalog, arguments, context, true);
    }

    /**
     * @param files whether the request declares the files extension: when it does not, the tools
     *        that take a file are left out of the matches, as {@code tools/list} leaves them out
     */
    ObjectNode searchTools(ToolSearchCatalog catalog, JsonNode arguments,
            McpRequestContext context, boolean files) {
        long start = System.nanoTime();
        Span span = TelemetryBootstrap.get().startToolSearchSpan(catalog.namespace());
        ObjectNode result = null;
        try (Scope scope = span.makeCurrent()) {
            result = runSearch(catalog, arguments, context, files, span);
            return result;
        } catch (RuntimeException e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            String outcome = "error";
            if (result != null && !result.path("isError").asBoolean()) {
                JsonNode tools = result.path("structuredContent").path("tools");
                span.setAttribute(TelemetryBootstrap.ATTR_TOOL_SEARCH_RESULT_COUNT,
                        (long) tools.size());
                if (!tools.isEmpty()) {
                    span.setAttribute(TelemetryBootstrap.ATTR_TOOL_SEARCH_TOP_TOOL,
                            tools.get(0).path("name").asString());
                }
                outcome = tools.isEmpty() ? "miss" : "hit";
            }
            TelemetryBootstrap.endSpan(span);
            TelemetryBootstrap.get().getMetrics().recordToolSearch(catalog.namespace(), outcome,
                    (System.nanoTime() - start) / 1_000_000_000.0);
        }
    }

    private ObjectNode runSearch(ToolSearchCatalog catalog, JsonNode arguments,
            McpRequestContext context, boolean files, Span span) {
        JsonNode args = arguments != null ? arguments : MAPPER.createObjectNode();
        String text = args.path("query").isString() ? args.path("query").asString() : null;
        if (text == null || text.isBlank()) {
            return toolError("query is required: describe what you want to do, in a few words.");
        }
        if (text.length() > ToolSearchCatalog.MAX_QUERY_LENGTH) {
            return toolError("query is too long: use at most " + ToolSearchCatalog.MAX_QUERY_LENGTH
                    + " characters.");
        }

        Set<String> tags = new LinkedHashSet<>();
        JsonNode tagsNode = args.get("tags");
        if (tagsNode != null && !tagsNode.isNull()) {
            if (!tagsNode.isArray()) {
                return toolError("tags must be an array of strings.");
            }
            for (JsonNode tag : tagsNode) {
                if (!tag.isString()) {
                    return toolError("tags must be an array of strings.");
                }
                tags.add(tag.asString());
            }
        }

        JsonNode readOnlyNode = args.get("readOnly");
        if (readOnlyNode != null && !readOnlyNode.isNull() && !readOnlyNode.isBoolean()) {
            return toolError("readOnly must be true or false.");
        }
        boolean readOnly = readOnlyNode != null && readOnlyNode.asBoolean(false);

        int limit = catalog.maxResults();
        JsonNode limitNode = args.get("limit");
        if (limitNode != null && !limitNode.isNull()) {
            // Compared as a big integer: asInt() throws beyond the int range
            if (!limitNode.isIntegralNumber() || limitNode.bigIntegerValue().signum() < 1) {
                return toolError("limit must be a whole number of at least 1.");
            }
            limit = limitNode.canConvertToInt()
                    ? Math.min(limitNode.intValue(), ToolSearchCatalog.MAX_LIMIT)
                    : ToolSearchCatalog.MAX_LIMIT;
        }

        span.setAttribute(TelemetryBootstrap.ATTR_TOOL_SEARCH_FILTERS,
                filterNames(tagsNode, context, readOnlyNode, limitNode));
        try {
            // The URL tag filter and the tags argument are two conditions: a tool must meet both.
            // A client without the files extension cannot fill a file argument: tools that take
            // one are excluded before the limit applies, not trimmed from the result after it.
            List<String> names = catalog.search(new ToolSearchQuery(text, tags, readOnly, limit),
                    context.tagFilter(), files ? null : name -> !adapter.takesFiles(name));
            return searchResult(names, catalog);
        } catch (ToolSearchUnavailableException e) {
            span.setAttribute(TelemetryBootstrap.ATTR_TOOL_SEARCH_UNAVAILABLE, true);
            String ref = ErrorReference.record(Level.SEVERE, "MCP tool search is unavailable", e);
            return toolError(ErrorReference.withReference(SEARCH_UNAVAILABLE, ref));
        }
    }

    /** The names of the filters a search used, for telemetry: never their values. */
    private static String filterNames(JsonNode tags, McpRequestContext context, JsonNode readOnly,
            JsonNode limit) {
        List<String> names = new ArrayList<>();
        if (tags != null && !tags.isNull()) {
            names.add("tags");
        }
        if (!context.tagFilter().isEmpty()) {
            names.add("urlTags");
        }
        if (readOnly != null && readOnly.asBoolean(false)) {
            names.add("readOnly");
        }
        if (limit != null && !limit.isNull()) {
            names.add("limit");
        }
        return String.join(",", names);
    }

    /**
     * The search result: the found tools' full definitions in {@code structuredContent}, written
     * by the same serialiser as {@code tools/list}, with a {@code hint} when none matched. The
     * text block is that same JSON, so a client that reads text only sees the same data. Each
     * definition of a tool whose call requires scopes also carries them in
     * {@link #REQUIRED_SCOPES} (#1296), so an agent can ask for them before it calls the tool.
     */
    private ObjectNode searchResult(List<String> names, ToolSearchCatalog catalog) {
        ObjectNode structured = MAPPER.createObjectNode();
        ArrayNode tools = structured.putArray("tools");
        Map<String, String> labels = adapter.getToolLabels();
        for (String name : names) {
            catalog.tool(name).ifPresent(tool -> {
                ObjectNode definition = McpToolJson.write(tool, labels, MAPPER);
                List<String> scopes = requiredScopes(name);
                if (!scopes.isEmpty()) {
                    scopes.forEach(definition.putArray(REQUIRED_SCOPES)::add);
                }
                tools.add(definition);
            });
        }
        if (tools.isEmpty()) {
            structured.put("hint", NO_MATCH_HINT);
        }
        return structuredResult(structured, MAPPER.createArrayNode());
    }

    /**
     * The scopes a token must carry to call the tool, from the requirement the HTTP transport
     * enforces on its {@code tools/call} ({@link McpServerAdapter#requirementFor}): the tool's
     * {@code authorization}, else the adapter's. Empty when neither declares one, or when the
     * requirement lists claims only. Claims are left out: their allowed values are policy, not
     * something an agent can ask an authorization server for.
     */
    List<String> requiredScopes(String toolName) {
        AuthorizationSpec requirement = adapter.requirementFor(toolName);
        return requirement != null ? requirement.getScopes() : List.of();
    }

    /**
     * A meta-tool result whose first content block is the text serialization of
     * {@code structuredContent}, as the MCP specification asks of a tool that returns structured
     * content, followed by {@code more} blocks.
     */
    private ObjectNode structuredResult(ObjectNode structured, ArrayNode more) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode text = content.addObject();
        text.put("type", "text");
        text.put("text", MAPPER.writeValueAsString(structured));
        content.addAll(more);
        result.set("structuredContent", structured);
        result.put("isError", false);
        result.put("resultType", "complete");
        return result;
    }

    /**
     * Runs the call meta-tool: calls each named tool with its arguments, in order, exactly as a
     * direct {@code tools/call} would, so results, errors and telemetry are the same. Calls run
     * in sequence, and a failing call does not stop the others: each gets its own result, with
     * {@code isError} when it failed. Only a malformed request, such as more calls than
     * {@code maxToolCalls}, is a tool error as a whole. The text block is the JSON of
     * {@code structuredContent}, and each result is compacted ({@link #compact}) so that no output
     * appears twice: the image, audio and resource blocks of the results follow the text block in
     * {@code content}, as a direct call returns them, and the results name their index there.
     */
    ObjectNode callTool(ToolSearchCatalog catalog, JsonNode arguments) {
        JsonNode args = arguments != null ? arguments : MAPPER.createObjectNode();
        JsonNode calls = args.get("calls");
        if (calls == null || !calls.isArray() || calls.isEmpty()) {
            return toolError("calls is required: a list of {name, arguments} for tools returned"
                    + " by " + catalog.searchToolName() + ".");
        }
        if (calls.size() > catalog.maxToolCalls()) {
            return toolError("Too many calls: " + catalog.callToolName() + " runs at most "
                    + catalog.maxToolCalls() + " tools per request.");
        }

        ObjectNode structured = MAPPER.createObjectNode();
        ArrayNode results = structured.putArray("results");
        // Images, audio and resources stay usable blocks, as a direct call returns them, after
        // the text block (index 0). Each result points at them instead of repeating their data.
        ArrayNode media = MAPPER.createArrayNode();
        for (JsonNode call : calls) {
            String name = call.path("name").isString() ? call.path("name").asString() : "";
            ObjectNode entry = results.addObject();
            entry.put("name", name);
            entry.set("result", compact(callOne(catalog, name, call.get("arguments")), media));
        }
        return structuredResult(structured, media);
    }

    /**
     * A called tool's result as the call meta-tool returns it: a text block that only repeats
     * the result's {@code structuredContent} is left out, and each image, audio or resource
     * block moves to {@code media}, leaving in its place a copy without its base64 {@code data}
     * (or its resource's {@code blob}) that names, as {@code contentIndex}, its index in the
     * meta-tool's {@code content}. A result left without blocks has no {@code content}.
     */
    ObjectNode compact(ObjectNode result, ArrayNode media) {
        if (!(result.get("content") instanceof ArrayNode blocks)) {
            return result;
        }
        JsonNode structured = result.get("structuredContent");
        ArrayNode kept = MAPPER.createArrayNode();
        for (JsonNode block : blocks) {
            if (!block.isObject()) {
                kept.add(block);
            } else if (!"text".equals(block.path("type").asString(""))) {
                media.add(block);
                kept.add(withoutData((ObjectNode) block, media.size()));
            } else if (structured == null || !repeats(block, structured)) {
                kept.add(block);
            }
        }
        if (kept.isEmpty()) {
            result.remove("content");
        } else {
            result.set("content", kept);
        }
        return result;
    }

    /** Whether a text block holds exactly the JSON of {@code structured}. */
    private boolean repeats(JsonNode textBlock, JsonNode structured) {
        try {
            return structured.equals(MAPPER.readTree(textBlock.path("text").asString("")));
        } catch (JacksonException e) {
            return false;
        }
    }

    /**
     * A content block as a call meta-tool result shows it: without its base64 {@code data}, or
     * its resource's {@code blob}, and with the index of the block in the meta-tool's
     * {@code content} that carries them.
     */
    private static ObjectNode withoutData(ObjectNode block, int contentIndex) {
        ObjectNode shown = block.deepCopy();
        shown.remove("data");
        if (shown.path("resource") instanceof ObjectNode resource) {
            resource.remove("blob");
        }
        shown.put("contentIndex", contentIndex);
        return shown;
    }

    /** One call of the call meta-tool; every failure is a tool error for that call only. */
    @SuppressWarnings("unchecked")
    private ObjectNode callOne(ToolSearchCatalog catalog, String name, JsonNode toolArguments) {
        if (name.isBlank()) {
            return toolError("name is required: the name of a tool returned by "
                    + catalog.searchToolName() + ".");
        }
        if (catalog.isSearchTool(name) || catalog.isCallTool(name)) {
            return toolError(catalog.callToolName() + " cannot call " + name + ".");
        }
        if (catalog.tool(name).isEmpty()) {
            return toolError("Unknown tool: " + name + ". Use " + catalog.searchToolName()
                    + " to find tools.");
        }
        if (!catalog.isSearchable(name)) {
            // A listed tool is called directly, so the client sees its own approval hints.
            return toolError(name + " is listed with the other tools: call it directly, not"
                    + " through " + catalog.callToolName() + ".");
        }
        if (adapter.getTaskService() != null && adapter.isTaskTool(name)) {
            // A task needs the tasks extension and its own task ID, which a batch cannot carry.
            return toolError(name + " runs as a task: call it directly with tools/call, not"
                    + " through " + catalog.callToolName() + ".");
        }
        if (adapter.mayElicit(name)) {
            // Its input rounds go back to the caller of tools/call, which a batch cannot carry.
            return toolError(name + " may ask for input: call it directly with tools/call, not"
                    + " through " + catalog.callToolName() + ".");
        }
        if (toolArguments != null && !toolArguments.isNull() && !toolArguments.isObject()) {
            return toolError("arguments must be an object.");
        }
        TelemetryBootstrap.get().getMetrics().recordToolSearchCall(catalog.namespace());
        try {
            Map<String, Object> callArguments = toolArguments != null && toolArguments.isObject()
                    ? MAPPER.treeToValue(toolArguments, Map.class)
                    : new ConcurrentHashMap<>();
            McpSchema.CallToolResult toolResult =
                    adapter.getToolHandler().handleToolCall(name, callArguments);
            ObjectNode result = MAPPER.valueToTree(toolResult);
            result.put("resultType", "complete");
            return result;
        } catch (IllegalArgumentException e) {
            Context.getCurrentLogger().log(Level.FINE, "Invalid arguments for " + name, e);
            return toolError("Invalid arguments for " + name + ": " + e.getMessage());
        } catch (AuthorizationPolicies.PolicyDeniedException e) {
            // Refused by its policy (#1068): a tool error for that call only, as any failure
            // of one call of the batch
            return toolError(name + ": " + e.getMessage());
        } catch (Exception e) {
            return executionFailure(e);
        }
    }

    /** A tool execution failure: a generic message with a reference id, detail logged. */
    static ObjectNode executionFailure(Exception e) {
        String ref = ErrorReference.record(Level.SEVERE, "Error handling tools call", e);
        return toolError(ErrorReference.withReference("Tool execution failed", ref));
    }

    /** A tool error, returned as a tool result with {@code isError: true}. */
    static ObjectNode toolError(String message) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode textContent = content.addObject();
        textContent.put("type", "text");
        textContent.put("text", message);
        result.put("isError", true);
        result.put("resultType", "complete");
        return result;
    }

    @Override
    protected boolean mayAsk(String toolName) {
        return adapter.mayElicit(toolName);
    }

    @Override
    protected java.util.Set<String> askModes(String toolName) {
        return adapter.elicitationModes(toolName);
    }

    /** Longest expected duration, in milliseconds, still answered synchronously. */
    static final long SYNC_BUDGET_MS = 30_000;

    private ObjectNode requiredExtension(String extension) {
        ObjectNode required = MAPPER.createObjectNode();
        required.putObject("extensions").putObject(extension);
        return required;
    }

    /**
     * Call a tool and return its {@code CallToolResult}. A tool execution error becomes a result
     * with {@code isError: true}, and so does a bad argument (an {@link IllegalArgumentException}),
     * which the MCP tools specification counts as a tool execution error so the model can read it
     * and correct itself, whether the tool or a flow it calls raised it (#829). Only an
     * {@link UnknownToolException} is rethrown, which callers turn into a JSON-RPC error. A task
     * runs this same method, so its result never differs from the synchronous one.
     */
    ObjectNode callTool(String toolName, Map<String, Object> arguments) {
        return callTool(adapter, toolName, arguments);
    }

    /**
     * Calls a tool of {@code adapter}, as {@link #callTool(String, Map)} does: the work of a task,
     * including one started again after a restart.
     */
    public static ObjectNode callTool(McpServerAdapter adapter, String toolName,
            Map<String, Object> arguments) {
        try {
            McpSchema.CallToolResult toolResult =
                    adapter.getToolHandler().handleToolCall(toolName, arguments);
            ObjectNode result = JSON.valueToTree(toolResult);

            result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
            return result;
        } catch (UnknownToolException | InputRequiredException
                | AuthorizationPolicies.PolicyDeniedException e) {
            // A call its policy refused (#1068) is refused as a request, not as a tool result
            throw e;
        } catch (IllegalArgumentException e) {
            Context.getCurrentLogger().log(Level.FINE, "Invalid arguments for " + toolName, e);
            return toolError("Invalid arguments for " + toolName + ": " + e.getMessage());
        } catch (Exception e) {
            return executionFailure(e);
        }
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
