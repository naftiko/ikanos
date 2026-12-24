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
package io.ikanos.engine.consumes.mcp;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.restlet.ext.mcp.McpTask;
import org.restlet.ext.mcp.McpTasksClient;
import io.ikanos.engine.consumes.mcp.RestletUpstreamTransport.CallState;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.opentelemetry.context.propagation.TextMapSetter;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What each MCP method sends to an upstream, through the started client of a
 * {@link RestletUpstreamTransport}: the SDK's {@code 2026-07-28} client, or Restlet's era-neutral
 * methods for a legacy upstream.
 *
 * <ul>
 *   <li>{@code tools/list}, {@code tools/call} and {@code tasks/get}, {@code tasks/update},
 *       {@code tasks/cancel}, as {@link UpstreamCall} drives them;</li>
 *   <li>{@code resources/list}, {@code resources/templates/list}, {@code resources/read},
 *       {@code prompts/list} and {@code prompts/get}, as {@link UpstreamRead} and discovery use
 *       them. A read or a get is sent once: a question it answers with goes back as it is;</li>
 *   <li>{@code completion/complete}, for a re-exposed prompt or resource template.</li>
 * </ul>
 *
 * <p>Each request goes through the transport's call customizer, so credentials,
 * {@code clientInfo} and trace context apply to every method alike. A {@code tools/call},
 * {@code resources/read} or {@code prompts/get} whose caller listens for progress asks the upstream
 * for its own ({@link UpstreamRelay}). A legacy upstream serves tools, resources and prompts only,
 * listed and used through Restlet's era-neutral methods: Restlet's client runs no task and passes
 * no progress there, asks for no completion, and a method it cannot serve fails with a message that
 * says so. The listen stream ({@link UpstreamListener}) is opened on the modern client directly.</p>
 */
final class UpstreamMethods {

    static final String TOOLS_LIST = "tools/list";
    static final String TOOLS_CALL = "tools/call";
    static final String RESOURCES_LIST = "resources/list";
    static final String RESOURCE_TEMPLATES_LIST = "resources/templates/list";
    static final String RESOURCES_READ = "resources/read";
    static final String PROMPTS_LIST = "prompts/list";
    static final String PROMPTS_GET = "prompts/get";
    static final String COMPLETION_COMPLETE = "completion/complete";

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TextMapSetter<ObjectNode> META_SETTER =
            (carrier, key, value) -> carrier.put(key, value);

    /** A definition kept, until {@code expiresAt} (epoch millis). */
    private record Kept(McpSchema.Tool tool, long expiresAt) {
    }

    private final RestletUpstreamTransport transport;

    /**
     * The definitions of the upstream's tools, read when a task call needs one, and kept for the
     * {@code ttlMs} of the listing that gave them (the shortest of its pages): what a task call
     * takes from one, the arguments a tool mirrors in headers, is the tool's shape. A tool the
     * upstream does not list is kept as absent ({@code null} tool), as long. A listing with a
     * {@code ttlMs} of {@code 0} is not kept, as SEP-2549 says. A call the upstream refuses with
     * {@code HeaderMismatch} drops the tool's entry, lists the tools again and is retried once, so
     * a tool that gained or changed an {@code x-mcp-header} annotation since is called with the
     * headers it now asks for.
     */
    private final Map<String, Kept> definitions = new ConcurrentHashMap<>();

    /**
     * The definitions {@code discovery: search} found with the upstream's search meta-tool, by
     * tool name: a call of one of these tools sends with it, rather than look it up in a
     * {@code tools/list} that may not list it. Replaced by the next search, kept across list
     * changes until then.
     */
    private volatile Map<String, McpSchema.Tool> searched = Map.of();

    UpstreamMethods(RestletUpstreamTransport transport) {
        this.transport = transport;
    }

    /** Forgets the definitions kept from listings, as when the upstream's tools changed. */
    void clear() {
        definitions.clear();
    }

    /** Forgets all that was kept of the upstream, searched definitions too, as at a stop. */
    synchronized void clearAll() {
        definitions.clear();
        searched = Map.of();
    }

    /**
     * Keeps the definitions a search found ({@code discovery: search}), as they are on the wire,
     * in place of those of the previous search.
     *
     * @throws McpClientException when one cannot be read as a tool definition
     */
    synchronized void keepSearched(Map<String, JsonNode> found) {
        Map<String, McpSchema.Tool> tools = new LinkedHashMap<>();
        found.forEach((name, definition) -> {
            try {
                tools.put(name, McpJsonDefaults.getMapper().readValue(
                        JSON.writeValueAsString(definition), McpSchema.Tool.class));
            } catch (IOException | IllegalArgumentException | JacksonException e) {
                throw new McpClientException("The upstream's search gave a definition of tool '"
                        + name + "' that is not a tool definition: " + e.getMessage(), e);
            }
        });
        searched = Map.copyOf(tools);
    }

    /** Drops the definition a search found for {@code name}, which the upstream refused. */
    private synchronized void forgetSearched(String name) {
        Map<String, McpSchema.Tool> kept = searched;
        if (kept.containsKey(name)) {
            Map<String, McpSchema.Tool> rest = new LinkedHashMap<>(kept);
            rest.remove(name);
            searched = Map.copyOf(rest);
        }
    }

    /** The definition a search found for {@code name}, or {@code null}. */
    McpSchema.Tool searched(String name) {
        return searched.get(name);
    }

    /**
     * Sends one request and returns its result as it is on the wire.
     *
     * @throws McpClientException for a method this client does not serve, or that the upstream's
     *         revision does not have
     */
    JsonNode call(String method, ObjectNode params, CallState state) {
        if (transport.isLegacy()) {
            return transport.legacy(state, () -> legacy(method, params));
        }
        ExecutionLog.Level floor = transport.logFloor();
        UpstreamRelay.Logs logs = floor == null ? null
                : UpstreamRelay.logs(transport.namespace(), floor);
        Context context = logs == null ? Context.of(RestletUpstreamTransport.CALL_STATE, state)
                : Context.of(RestletUpstreamTransport.CALL_STATE, state, UpstreamRelay.LOGS,
                        logs);
        try {
            return modern(method, params, context);
        } finally {
            if (logs != null) {
                logs.finish();
            }
        }
    }

    /** One request to a {@code 2026-07-28} upstream, with the call's Reactor context. */
    private JsonNode modern(String method, ObjectNode params, Context context) {
        McpAsyncClient client = transport.modern();
        return switch (method) {
            case TOOLS_LIST -> result(client.tools().cursor(cursor(params)).meta(trace())
                    .list().contextWrite(context).block(transport.timeout()));
            case TOOLS_CALL -> callTool(client, params, context);
            case "tasks/get", "tasks/update", "tasks/cancel" -> task(method, params, context);
            case RESOURCES_LIST -> result(client.resources().cursor(cursor(params)).meta(trace())
                    .list().contextWrite(context).block(transport.timeout()));
            case RESOURCE_TEMPLATES_LIST -> result(client.resourceTemplates()
                    .cursor(cursor(params)).meta(trace()).list().contextWrite(context)
                    .block(transport.timeout()));
            case RESOURCES_READ -> readResource(client, params, context);
            case PROMPTS_LIST -> result(client.prompts().cursor(cursor(params)).meta(trace())
                    .list().contextWrite(context).block(transport.timeout()));
            case PROMPTS_GET -> getPrompt(client, params, context);
            case COMPLETION_COMPLETE -> complete(client, params, context);
            default -> throw notSupported(method);
        };
    }

    private static McpClientException notSupported(String method) {
        return new McpClientException("Upstream MCP " + method
                + " is not supported by the Restlet MCP client yet (#1256)");
    }

    /**
     * A request to a legacy upstream, through Restlet's era-neutral methods, which run under the
     * call's own state ({@link RestletUpstreamTransport#legacy}). No task, no question, no
     * progress: a round that answers questions, as a replay of an earlier round does, cannot go.
     */
    private JsonNode legacy(String method, ObjectNode params) {
        org.restlet.ext.mcp.McpClientAdapter client = transport.connected();
        return switch (method) {
            case TOOLS_LIST -> result(client.listTools(cursor(params)));
            case TOOLS_CALL -> {
                if (params.has("requestState") || params.has("inputResponses")) {
                    throw new McpClientException(transport.legacyRefusal(
                            "asks no question a call can answer"));
                }
                Map<String, Object> arguments = JSON.convertValue(params.path("arguments"), MAP);
                yield result(client.callTool(params.path("name").asString(),
                        arguments == null ? Map.of() : arguments));
            }
            case RESOURCES_READ -> result(client.readResource(params.path("uri").asString()));
            case PROMPTS_GET -> result(client.getPrompt(params.path("name").asString(),
                    stringArguments(params)));
            case "tasks/get", "tasks/update", "tasks/cancel" ->
                throw new McpClientException(transport.legacyRefusal("runs no task"));
            case RESOURCES_LIST -> result(listing(method,
                    () -> client.listResources(cursor(params))));
            case RESOURCE_TEMPLATES_LIST -> result(listing(method,
                    () -> client.listResourceTemplates(cursor(params))));
            case PROMPTS_LIST -> result(listing(method,
                    () -> client.listPrompts(cursor(params))));
            case COMPLETION_COMPLETE -> throw new McpClientException(transport.legacyRefusal(
                    "Restlet's MCP client cannot ask for completions (" + method + ")"));
            default -> throw notSupported(method);
        };
    }

    /**
     * A legacy listing. The legacy SDK client refuses without asking to list the resources of a
     * server that declares no {@code resources} capability ({@code IllegalStateException}); that
     * is said as such. Any other {@code IllegalStateException}, such as a listing that timed out,
     * and a server's own error (the legacy SDK's {@code McpError}) go on as they are.
     */
    private <T> T listing(String method, Supplier<T> list) {
        try {
            return list.get();
        } catch (IllegalStateException e) {
            if (!refusedForCapability(e)) {
                throw e;
            }
            throw new McpClientException("Upstream MCP server at " + transport.getEndpoint()
                    + " declares no capability to answer " + method + ": " + e.getMessage(), e);
        }
    }

    /**
     * Whether the legacy SDK client refused a request for a capability the server does not
     * declare ("Server does not provide the resources capability"), as opposed to another
     * {@code IllegalStateException}, such as Reactor's timeout of a blocking read.
     */
    static boolean refusedForCapability(IllegalStateException e) {
        String message = e.getMessage();
        return message != null && message.startsWith("Server does not provide");
    }

    private static String cursor(ObjectNode params) {
        JsonNode cursor = params.get("cursor");
        return cursor == null || cursor.isNull() ? null : cursor.asString();
    }

    /** The {@code arguments} of a {@code prompts/get}, each a string, as the method takes them. */
    private static Map<String, String> stringArguments(ObjectNode params) {
        Map<String, String> arguments = new LinkedHashMap<>();
        params.path("arguments").properties().forEach(entry -> arguments.put(entry.getKey(),
                entry.getValue().isString() ? entry.getValue().asString()
                        : entry.getValue().toString()));
        return arguments;
    }

    /**
     * One round of {@code tools/call}: Ikanos drives the rounds itself, journaling each question
     * and passing it to its own caller, so the answers and the upstream's {@code requestState} come
     * in the params and an {@code input_required} result goes back as it is, not answered by a
     * handler of the Restlet client ({@code callOnce}).
     */
    private JsonNode callTool(McpAsyncClient client, ObjectNode params, Context context) {
        JsonNode capabilities = params.path("_meta")
                .path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        Map<String, Object> arguments = JSON.convertValue(params.path("arguments"), MAP);
        if (capabilities.path("extensions").has(McpTask.EXTENSION_ID)) {
            return callToolAsTask(params, arguments, capabilities.has("elicitation"), context);
        }
        String name = params.path("name").asString();
        McpSchema.Tool found = searched(name);
        // A tool found by a search is called with its definition: the SDK would otherwise look
        // for its x-mcp-header annotations in a tools/list that may not list it
        McpAsyncClient.ToolSpec call = (found != null ? client.tool(found) : client.tool(name))
                .arguments(arguments == null ? Map.of() : arguments).meta(trace());
        JsonNode requestState = params.get("requestState");
        if (requestState != null && requestState.isString()) {
            call = call.requestState(requestState.asString());
        }
        JsonNode responses = params.get("inputResponses");
        if (responses != null && responses.isObject()) {
            call = call.inputResponses(JSON.convertValue(responses, MAP));
        }
        if (capabilities.has("elicitation")) {
            // Declares the capability to the upstream, for this call only; a round is never
            // answered here, so the handler is never run
            call = call.formElicitation(request -> Mono.error(new IllegalStateException(
                    "Ikanos answers the questions of an upstream itself, not the Restlet client")));
        }
        Function<McpSchema.ProgressParams, Mono<Void>> progress = progress();
        if (progress != null) {
            call = call.progress(progress);
        }
        // On HeaderMismatch the SDK retries once itself, with a fresh listing
        return result(call.callOnce().contextWrite(context).block(transport.timeout()));
    }

    /**
     * One round of a {@code tools/call} the upstream may run as a task: the result is the tool's,
     * a question left unanswered, or a task, which Ikanos polls itself.
     */
    private JsonNode callToolAsTask(ObjectNode params, Map<String, Object> arguments,
            boolean asks, Context context) {
        String name = params.path("name").asString();
        JsonNode requestState = params.get("requestState");
        JsonNode responses = params.get("inputResponses");
        McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(name,
                arguments == null ? Map.of() : arguments,
                responses != null && responses.isObject() ? JSON.convertValue(responses, MAP)
                        : null,
                requestState != null && requestState.isString() ? requestState.asString() : null,
                trace());
        McpTasksClient tasksClient = asks ? transport.askingTasks() : transport.tasksStarted();
        try {
            return result(tasksClient.callTool(request, definition(name, context))
                    .contextWrite(context).block(transport.timeout()));
        } catch (RuntimeException e) {
            if (!isHeaderMismatch(e)) {
                throw e;
            }
            // The definition kept may predate an x-mcp-header annotation of the tool: as the
            // Streamable HTTP transport asks of a client, list the tools again and retry once.
            // A searched definition is dropped too, so the retry does not repeat it: the tool is
            // then sent with its listed definition, or none when only the search finds it (the
            // next tools list change searches again)
            definitions.remove(name);
            forgetSearched(name);
            return result(tasksClient.callTool(request, definition(name, context))
                    .contextWrite(context).block(transport.timeout()));
        }
    }

    /** Whether the upstream refused a request with {@code HeaderMismatch} ({@code -32020}). */
    static boolean isHeaderMismatch(Throwable error) {
        return Integer.valueOf(McpSchema.ErrorCodes.HEADER_MISMATCH).equals(
                RestletUpstreamTransport.errorCode(reactor.core.Exceptions.unwrap(error)));
    }

    /** {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} of an upstream task. */
    private JsonNode task(String method, ObjectNode params, Context context) {
        String taskId = params.path("taskId").asString();
        McpTasksClient tasksClient = transport.tasksStarted();
        return switch (method) {
            case "tasks/get" -> result(tasksClient.getTask(taskId).contextWrite(context)
                    .block(transport.timeout()).toFields());
            case "tasks/update" -> {
                Map<String, Object> responses =
                        JSON.convertValue(params.path("inputResponses"), MAP);
                tasksClient.updateTask(taskId, responses == null ? Map.of() : responses)
                        .contextWrite(context).block(transport.timeout());
                yield JSON.createObjectNode();
            }
            default -> {
                tasksClient.cancelTask(taskId).contextWrite(context).block(transport.timeout());
                yield JSON.createObjectNode();
            }
        };
    }

    /**
     * One {@code resources/read}, sent once: a result, or the upstream's question as it is, which
     * {@link UpstreamRead} refuses.
     */
    private JsonNode readResource(McpAsyncClient client, ObjectNode params, Context context) {
        McpAsyncClient.ResourceSpec read = client.resource(params.path("uri").asString())
                .meta(trace());
        Function<McpSchema.ProgressParams, Mono<Void>> progress = progress();
        if (progress != null) {
            read = read.progress(progress);
        }
        return result(read.readOnce().contextWrite(context).block(transport.timeout()));
    }

    /** One {@code prompts/get}, sent once, as {@link #readResource} is. */
    private JsonNode getPrompt(McpAsyncClient client, ObjectNode params, Context context) {
        McpAsyncClient.PromptSpec get = client.prompt(params.path("name").asString())
                .arguments(stringArguments(params)).meta(trace());
        Function<McpSchema.ProgressParams, Mono<Void>> progress = progress();
        if (progress != null) {
            get = get.progress(progress);
        }
        return result(get.getOnce().contextWrite(context).block(transport.timeout()));
    }

    /**
     * One {@code completion/complete}: {@code ref} names a prompt ({@code ref/prompt}, by name)
     * or a resource template ({@code ref/resource}, by URI template), {@code argument} the
     * argument and what was typed of it, and {@code context.arguments} the values of the others.
     */
    private JsonNode complete(McpAsyncClient client, ObjectNode params, Context context) {
        JsonNode ref = params.path("ref");
        McpSchema.CompleteReference reference =
                McpSchema.PromptReference.TYPE.equals(ref.path("type").asString())
                        ? new McpSchema.PromptReference(ref.path("name").asString())
                        : new McpSchema.ResourceReference(ref.path("uri").asString());
        JsonNode argument = params.path("argument");
        McpAsyncClient.CompletionSpec completion = client.completion(reference,
                argument.path("name").asString(), argument.path("value").asString(""))
                .meta(trace());
        JsonNode others = params.path("context").path("arguments");
        if (others.isObject() && !others.isEmpty()) {
            Map<String, String> values = new LinkedHashMap<>();
            others.properties().forEach(entry -> values.put(entry.getKey(),
                    entry.getValue().asString()));
            completion = completion.context(values);
        }
        return result(completion.complete().contextWrite(context).block(transport.timeout()));
    }

    /** Where the upstream's progress goes, read on the caller's thread, or {@code null}. */
    private Function<McpSchema.ProgressParams, Mono<Void>> progress() {
        return UpstreamRelay.progress(transport.namespace());
    }

    /**
     * The definition of a tool, which the tasks client reads the {@code x-mcp-header} arguments
     * from: listed when none is kept, then kept for the listing's {@code ttlMs} or until a call
     * gets {@code HeaderMismatch}. A tool the upstream does not list has none.
     */
    private McpSchema.Tool definition(String name, Context context) {
        McpSchema.Tool found = searched(name);
        if (found != null) {
            return found;
        }
        long now = System.currentTimeMillis();
        Kept known = definitions.get(name);
        if (known != null && known.expiresAt() > now) {
            return known.tool();
        }
        McpAsyncClient client = transport.modern();
        Map<String, McpSchema.Tool> listed = new LinkedHashMap<>();
        long ttlMs = Long.MAX_VALUE;
        String cursor = null;
        Set<String> seen = new HashSet<>();
        for (int page = 0; page < McpClientAdapter.MAX_LIST_PAGES; page++) {
            McpSchema.ListToolsResult result = client.tools().cursor(cursor).meta(trace())
                    .list().contextWrite(context).block(transport.timeout());
            if (result == null || result.tools() == null) {
                break;
            }
            result.tools().forEach(tool -> listed.put(tool.name(), tool));
            ttlMs = Math.min(ttlMs, result.ttlMs() == null ? 0 : result.ttlMs());
            cursor = result.nextCursor();
            if (listed.containsKey(name) || cursor == null || !seen.add(cursor)) {
                break;
            }
        }
        if (ttlMs > 0 && ttlMs != Long.MAX_VALUE) {
            long expiresAt = now + ttlMs;
            listed.forEach((tool, definition) -> definitions.put(tool,
                    new Kept(definition, expiresAt)));
            definitions.putIfAbsent(name, new Kept(null, expiresAt));
        }
        return listed.get(name);
    }

    /** Whether a definition of {@code name} is kept now, for the tests. */
    boolean keeps(String name) {
        Kept known = definitions.get(name);
        return known != null && known.expiresAt() > System.currentTimeMillis();
    }

    /** The W3C trace context of the current span, as the {@code _meta} of the request. */
    static Map<String, Object> trace() {
        ObjectNode meta = JSON.createObjectNode();
        TelemetryBootstrap.get().getOpenTelemetry().getPropagators().getTextMapPropagator()
                .inject(OtelRestletBridge.currentContext(), meta, META_SETTER);
        Map<String, Object> carried = new LinkedHashMap<>();
        meta.properties().forEach(entry -> carried.put(entry.getKey(), entry.getValue().asString()));
        return carried;
    }

    /** The result as it is on the wire: written by the SDK's own mapper, read by Ikanos's. */
    static JsonNode result(Object value) {
        if (value == null) {
            throw new McpClientException("Upstream MCP returned no result");
        }
        try {
            return JSON.readTree(McpJsonDefaults.getMapper().writeValueAsString(value));
        } catch (IOException | IllegalArgumentException | JacksonException e) {
            throw new McpClientException("Cannot read the upstream MCP result", e);
        }
    }
}
