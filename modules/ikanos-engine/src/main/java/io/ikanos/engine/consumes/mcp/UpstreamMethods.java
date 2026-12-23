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
import org.restlet.ext.mcp.McpTask;
import org.restlet.ext.mcp.McpTasksClient;
import io.ikanos.engine.consumes.mcp.RestletUpstreamTransport.CallState;
import io.ikanos.engine.execution.ClientState;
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
 *       them. A read or a get is sent once: a question it answers with goes back as it is.</li>
 * </ul>
 *
 * <p>Each request goes through the transport's call customizer, so credentials,
 * {@code clientInfo} and trace context apply to every method alike. A {@code tools/call},
 * {@code resources/read} or {@code prompts/get} whose caller listens for progress asks the upstream
 * for its own ({@link UpstreamRelay}). A legacy upstream serves tools, resources and prompts only:
 * Restlet's client lists neither resources nor prompts in those revisions, runs no task and passes
 * no progress, and a method it cannot serve fails with a message that says so.</p>
 */
final class UpstreamMethods {

    static final String TOOLS_LIST = "tools/list";
    static final String TOOLS_CALL = "tools/call";
    static final String RESOURCES_LIST = "resources/list";
    static final String RESOURCE_TEMPLATES_LIST = "resources/templates/list";
    static final String RESOURCES_READ = "resources/read";
    static final String PROMPTS_LIST = "prompts/list";
    static final String PROMPTS_GET = "prompts/get";

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TextMapSetter<ObjectNode> META_SETTER =
            (carrier, key, value) -> carrier.put(key, value);

    /** The store entry of the listing: {@code tools}, by name, each {@code tool} and {@code expiresAt}. */
    static final String LISTING_KEY = "mcp/tool-listing";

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
     *
     * <p>Under durability {@code local} or {@code distributed} they are also kept in the durability store ({@link #state}),
     * sealed, as one entry ({@link #LISTING_KEY}: each definition with its own end), written off
     * the call path (#1512), so every replica and the next start share one listing.</p>
     */
    private final Map<String, Kept> definitions = new ConcurrentHashMap<>();

    /** The store of the definitions under {@code local} or {@code distributed}, or null. */
    private volatile ClientState state;

    UpstreamMethods(RestletUpstreamTransport transport) {
        this.transport = transport;
    }

    /** Keeps the definitions in {@code state} rather than in memory; {@code null} for memory. */
    void keepIn(ClientState state) {
        this.state = state;
    }

    /**
     * Forgets what was kept of the upstream in memory, as when the transport stops. What the
     * durability store keeps is every replica's, and expires on its own.
     */
    void clear() {
        definitions.clear();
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
        Context context = Context.of(RestletUpstreamTransport.CALL_STATE, state);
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
            case RESOURCES_LIST, RESOURCE_TEMPLATES_LIST, PROMPTS_LIST ->
                throw new McpClientException(transport.legacyRefusal(
                        "Restlet's MCP client cannot list (" + method + ")"));
            default -> throw notSupported(method);
        };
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
        McpAsyncClient.ToolSpec call = client.tool(params.path("name").asString())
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
            // Streamable HTTP transport asks of a client, list the tools again and retry once
            forget(name);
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
        long now = System.currentTimeMillis();
        Kept known = kept(name, now);
        if (known != null) {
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
            keep(listed, name, now, ttlMs);
        }
        return listed.get(name);
    }

    /**
     * The definition kept of {@code name}, absent included, or {@code null} when none is: kept in
     * memory, as under {@code none}, else in the durability store, where another replica, or this
     * one before a restart, may have kept it.
     */
    private Kept kept(String name, long now) {
        Kept known = definitions.get(name);
        if (known != null && known.expiresAt() > now) {
            return known;
        }
        ClientState store = state;
        if (store == null) {
            return null;
        }
        // The listing another replica, or this one before a restart, kept: each definition
        // still fresh is kept in memory too, so the next calls do not read the store
        Kept found = null;
        for (Map.Entry<String, JsonNode> entry : storedListing(store, now).entrySet()) {
            JsonNode tool = entry.getValue().get("tool");
            Kept kept = new Kept(tool == null || tool.isNull() ? null : McpJsonDefaults.getMapper()
                    .convertValue(JSON.treeToValue(tool, Map.class), McpSchema.Tool.class),
                    entry.getValue().path("expiresAt").asLong());
            // A fresher definition this process listed since wins over the stored one
            definitions.merge(entry.getKey(), kept,
                    (mine, stored) -> stored.expiresAt() > mine.expiresAt() ? stored : mine);
            if (entry.getKey().equals(name)) {
                found = definitions.get(name);
            }
        }
        return found;
    }

    /** The definitions of the stored listing that are still fresh, by tool name. */
    private static Map<String, JsonNode> storedListing(ClientState store, long now) {
        Map<String, JsonNode> fresh = new LinkedHashMap<>();
        store.read(LISTING_KEY).ifPresent(entry -> entry.value().path("tools").properties()
                .forEach(tool -> {
                    if (tool.getValue().path("expiresAt").asLong(0) > now) {
                        fresh.put(tool.getKey(), tool.getValue());
                    }
                }));
        return fresh;
    }

    /**
     * Writes the stored listing: what is still fresh of it (read on the call path), with
     * {@code changes} applied (a {@code null} value drops the tool), living as long as its
     * freshest definition; none left deletes it. {@code later} writes it off the call path, as a
     * listing kept is; a tool dropped is written at once. Two replicas that write at once may lose one
     * another's change: the tool is then listed again on its next call.
     */
    private static void storeListing(ClientState store, long now, Map<String, JsonNode> changes,
            boolean later) {
        Map<String, JsonNode> tools = storedListing(store, now);
        changes.forEach((name, value) -> {
            if (value == null) {
                tools.remove(name);
            } else {
                tools.put(name, value);
            }
        });
        long last = tools.values().stream().mapToLong(tool -> tool.path("expiresAt").asLong())
                .max().orElse(now);
        if (last <= now) {
            store.delete(LISTING_KEY);
            return;
        }
        ObjectNode entry = JSON.createObjectNode();
        ObjectNode listed = entry.putObject("tools");
        tools.forEach(listed::set);
        // Bounded in life and size, as reads are: the upstream picks the ttl and the tools
        java.time.Duration ttl = java.time.Duration.ofMillis(Math.min(last - now,
                McpClientAdapter.MAX_STORED_READ_TTL.toMillis()));
        if (JSON.writeValueAsBytes(entry).length > McpClientAdapter.MAX_STORED_READ_BYTES) {
            store.delete(LISTING_KEY);
            return;
        }
        if (later) {
            store.writeLater(LISTING_KEY, entry, ttl);
        } else {
            store.write(LISTING_KEY, entry, ttl);
        }
    }

    /** Keeps a listing for {@code ttlMs}, and {@code name} as absent when it is not listed. */
    private void keep(Map<String, McpSchema.Tool> listed, String name, long now, long ttlMs) {
        long expiresAt = now + ttlMs;
        listed.forEach((tool, definition) -> definitions.put(tool,
                new Kept(definition, expiresAt)));
        definitions.putIfAbsent(name, new Kept(null, expiresAt));
        ClientState store = state;
        if (store == null) {
            return;
        }
        // The stored copy lives at most as long as the store keeps a listing, however rewritten
        long storedUntil = now + Math.min(ttlMs, McpClientAdapter.MAX_STORED_READ_TTL.toMillis());
        Map<String, JsonNode> changes = new LinkedHashMap<>();
        listed.forEach((tool, definition) -> {
            ObjectNode entry = JSON.createObjectNode();
            entry.set("tool", result(definition));
            entry.put("expiresAt", storedUntil);
            changes.put(tool, entry);
        });
        if (!listed.containsKey(name)) {
            ObjectNode entry = JSON.createObjectNode();
            entry.putNull("tool");
            entry.put("expiresAt", storedUntil);
            changes.put(name, entry);
        }
        storeListing(store, now, changes, true);
    }

    /** Drops what is kept of {@code name}, so the next call lists the tools again. */
    private void forget(String name) {
        definitions.remove(name);
        ClientState store = state;
        if (store != null) {
            Map<String, JsonNode> changes = new LinkedHashMap<>();
            changes.put(name, null);
            // At once: the call lists again right after, and must not read the dropped one. A
            // listing still being written can land after and bring it back: the next call then
            // meets the same header mismatch and drops it again, at the cost of one listing.
            storeListing(store, System.currentTimeMillis(), changes, false);
        }
    }

    /** Whether a definition of {@code name} is kept now, for the tests. */
    boolean keeps(String name) {
        return kept(name, System.currentTimeMillis()) != null;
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
