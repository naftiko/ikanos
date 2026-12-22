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

import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CacheScopes;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.RequestSlot;
import io.ikanos.engine.exposes.mcp.handler.CompletionCompleteHandler;
import io.ikanos.engine.exposes.mcp.handler.McpCallHandler;
import io.ikanos.engine.exposes.mcp.handler.PromptsGetHandler;
import io.ikanos.engine.exposes.mcp.handler.PromptsListHandler;
import io.ikanos.engine.exposes.mcp.handler.ResourcesDirectoryReadHandler;
import io.ikanos.engine.exposes.mcp.handler.ResourcesListHandler;
import io.ikanos.engine.exposes.mcp.handler.ResourcesReadHandler;
import io.ikanos.engine.exposes.mcp.handler.ResourcesTemplatesListHandler;
import io.ikanos.engine.exposes.mcp.handler.ServerDiscoverHandler;
import io.ikanos.engine.exposes.mcp.handler.SkillsGetHandler;
import io.ikanos.engine.exposes.mcp.handler.SkillsListHandler;
import io.ikanos.engine.exposes.mcp.handler.TasksCancelHandler;
import io.ikanos.engine.exposes.mcp.handler.TasksGetHandler;
import io.ikanos.engine.exposes.mcp.handler.TasksUpdateHandler;
import io.ikanos.engine.exposes.mcp.files.McpFileUploads;
import io.ikanos.engine.exposes.mcp.handler.ToolsCallHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.files.McpFiles;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.engine.exposes.mcp.processor.CacheHints;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.spec.InfoSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncNotifier;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpAsyncCompletionHandler;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.ext.mcp.McpBlocking;
import org.restlet.ext.mcp.McpCacheHint;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.StdioServerHelper;
import org.restlet.ext.mcp.McpRequestContext;
import org.restlet.ext.mcp.McpTask;
import org.restlet.ext.mcp.McpTaskStore;
import org.restlet.ext.mcp.McpTaskResult;
import org.restlet.ext.mcp.McpInterceptor;
import org.restlet.ext.mcp.McpJsonResult;
import org.restlet.ext.mcp.McpResource;
import org.restlet.ext.mcp.McpResourceTemplate;
import org.restlet.ext.mcp.McpServerAdapter;
import org.restlet.ext.mcp.McpToolFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP server, on Restlet's {@code org.restlet.ext.mcp} (#838). Restlet's adapter owns the
 * protocol: dispatch, {@code server/discover}, the header checks and the legacy
 * {@code 2025-11-25} edge. Ikanos registers its tools there, each answered by
 * {@link ToolsCallHandler}, within the same span, identity, owner and caller claims, after the
 * {@code authorization} check.
 *
 * <p>It serves tools, resources, resource templates, prompts, completions, Skills, tasks, MCP
 * Apps views and deferred tool search, over HTTP and over stdio ({@link #serveStdio}).</p>
 */
final class RestletMcpServer {

    private static final ObjectMapper JSON = IkanosMappers.json();
    /** The request attribute that says whether its client renders MCP Apps views. */
    private static final String RENDERS_VIEWS = "io.ikanos.mcp.rendersViews";
    /** Request attribute: whether the client declares the files extension. */
    private static final String SUPPORTS_FILES = "io.ikanos.mcp.supportsFiles";
    /**
     * What starts the {@code requestState} of an {@code upload_required} result: Ikanos seals that
     * state itself, as on any server, so {@link #uploadStates} claims it from the SDK's codec on
     * the retry. No state the server issues for an {@code input_required} result starts with it,
     * but a client may send one that does (the codec signs without encrypting, so it can take its
     * own state out of the payload and prefix it): the handler opens a claimed state and refuses
     * one that is not an upload state.
     */
    static final String UPLOAD_STATE_PREFIX = McpFileUploads.UPLOAD_STATE_PREFIX;

    /** JSON-RPC Invalid Request, the answer to a bad tool search mode. */
    static final int INVALID_REQUEST = -32600;

    /** JSON-RPC Internal error. */
    static final int INTERNAL_ERROR = -32603;

    /**
     * The longest a call may run. Ikanos bounds none itself; Restlet's adapter requires a
     * bound, so this one is long enough never to cut a synchronous call short (a flow expected to
     * run longer is a task, answered with the task).
     */
    static final Duration REQUEST_TIMEOUT = Duration.ofDays(1);

    /** The info the {@code requestState} key is derived with from the capability's sealing key. */
    private static final byte[] REQUEST_STATE_KEY_INFO =
            "ikanos/restlet-mcp/request-state".getBytes(StandardCharsets.UTF_8);

    private RestletMcpServer() {
    }

    /**
     * Builds Restlet's MCP adapter for an Ikanos MCP adapter.
     *
     * @param adapter the Ikanos MCP adapter, whose tools are registered
     * @param dispatcher the dispatcher whose handlers, requirements and tracing the tools reuse
     * @param context the Restlet context of the server
     * @return Restlet's adapter, to start before the server and stop after it
     */
    static McpServerAdapter create(io.ikanos.engine.exposes.mcp.McpServerAdapter adapter,
            ProtocolDispatcher dispatcher, Context context) {
        McpServerAdapter server = new McpServerAdapter(context);
        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        server.setServerInfo(serverInfo(adapter));
        // The description plus, with skills, where to find them, as server/discover gives it
        String instructions = instructions(dispatcher);
        if (instructions != null) {
            server.setInstructions(instructions);
        }
        // Ikanos bounds neither the calls in progress here (the chain's limit does, in front of
        // the adapter), nor the time of a call, nor the size of a message; allowedOrigins keeps
        // Restlet's empty default, as DnsRebindingFilter checks Origin and McpServerAdapter drops
        // it before the server sees it (#1209).
        server.setMaxConcurrentCalls(Integer.MAX_VALUE);
        server.setRequestTimeout(REQUEST_TIMEOUT);
        server.setMaxMessageBytes(Integer.MAX_VALUE - 1);
        // Restlet seals the requestState of input_required results again: under the capability's
        // key, as McpRequestState does, so a round can be answered by another replica
        server.setRequestStateKey(requestStateKey(adapter.getCapability().getSealingKey()));
        server.getInterceptors().add(authorization(dispatcher));
        // Ikanos publishes no change of its own: only those of the consumed MCP servers it
        // re-exposes, relayed (UpstreamChange), so a listen stream offers those alone, and
        // server/discover advertises them alone
        ReExposedItems relayed = adapter.getReExposedItems();
        java.util.Set<String> relayedUris = relayed.relayedUris();
        boolean toolsChange = relayed.relaysTools(null);
        boolean resourcesChange = relayed.relaysResources(null);
        boolean promptsChange = relayed.relaysPrompts(null);
        server.setResourceSubscriptions(!relayedUris.isEmpty());
        server.getInterceptors().add(asTheDefaultServerAdvertises(!relayedUris.isEmpty(),
                toolsChange, resourcesChange, promptsChange));
        server.getInterceptors().add(logLevelMustBeALevel());
        server.setSubscriptionRestriction(relayedOnly(relayedUris, toolsChange, resourcesChange,
                promptsChange, (http, uri) -> mayRead(dispatcher, http, uri)));
        // What the endpoint URL asks, read on every request: Restlet answers tools/list itself,
        // so the tag filter is a tool filter there
        ToolSearchCatalog catalog = adapter.getToolSearchCatalog();
        server.getInterceptors().add(requestContext(catalog));
        server.setApplicationRequestStates(uploadStates(adapter));
        server.getInterceptors().add(staticResourceReads(adapter.getResourceHandler()));
        server.getToolFilters().add(toolFilter(servesDeferred(catalog) ? catalog : null,
                adapter.getToolTags()));
        server.getToolFilters().add(appOnlyFilter(appOnlyTools(adapter)));
        server.getToolFilters().add(filesFilter(adapter));
        McpCallHandler calls = dispatcher.getMethodHandler(ToolsCallHandler.METHOD_NAME);
        // The meta-tools of deferred tool search come first, as tools/list writes them, and are
        // listed only to a request in that mode (see toolFilter); the handler answers their calls
        List<io.modelcontextprotocol.spec.McpSchema.Tool> registered = new ArrayList<>();
        if (servesDeferred(catalog)) {
            registered.addAll(catalog.metaTools());
        }
        registered.addAll(adapter.getTools());
        for (io.modelcontextprotocol.spec.McpSchema.Tool tool : registered) {
            // Written by McpToolJson, the tool's title included
            McpSchema.Tool definition = mapper.convertValue(
                    McpToolJson.write(tool, adapter.getToolLabels(), JSON), McpSchema.Tool.class);
            server.getTools().add(McpBlocking.tool(McpSyncTool.of(definition,
                    (ctx, request) -> toolCall(dispatcher, calls, mapper, request))));
        }
        // Completions (#1210): Restlet serves completion/complete itself, and refuses to register
        // it as a method, so every prompt and template gets a completion handler that answers
        // with CompletionCompleteHandler, only when a prompt argument or resource template
        // declares completions. Each prompt and template gets one, so a known one without
        // completions gets an empty list; the authorization interceptor checks the requirement
        // of the prompt or template the ref names (ProtocolDispatcher#requirementsFor).
        McpAsyncCompletionHandler completions = adapter.servesCompletions()
                ? completionHandler(dispatcher, mapper) : null;
        // Resources, templates and prompts, listed from the JSON Ikanos's list handlers write,
        // and read or rendered by its handlers: Ikanos picks which resource serves a URI
        McpCallHandler reads = dispatcher.getMethodHandler(ResourcesReadHandler.METHOD_NAME);
        CacheHints hints = serverHints(adapter.getMcpServerSpec());
        McpAsyncResource read = McpBlocking.resource(McpSyncResource.of(
                (ctx, request) -> McpSyncResponse.result(
                        read(dispatcher, reads, mapper, request, hints))));
        // Each URI and template once, the first declared, as ResourcesReadHandler picks it:
        // Restlet refuses to start with a duplicate
        java.util.Set<String> uris = new java.util.HashSet<>();
        for (JsonNode resource : listed(dispatcher, ResourcesListHandler.METHOD_NAME,
                "resources")) {
            if (uris.add(resource.path("uri").asString())) {
                server.getResources().add(new McpResource(
                        mapper.convertValue(JSON.treeToValue(resource, Map.class),
                                McpSchema.Resource.class), read));
            }
        }
        java.util.Set<String> templates = new java.util.HashSet<>();
        for (JsonNode template : listed(dispatcher, ResourcesTemplatesListHandler.METHOD_NAME,
                "resourceTemplates")) {
            if (templates.add(template.path("uriTemplate").asString())) {
                server.getResourceTemplates().add(new McpResourceTemplate(
                        mapper.convertValue(JSON.treeToValue(template, Map.class),
                                McpSchema.ResourceTemplate.class), read, completions));
            }
        }
        McpCallHandler gets = dispatcher.getMethodHandler(PromptsGetHandler.METHOD_NAME);
        for (JsonNode prompt : listed(dispatcher, PromptsListHandler.METHOD_NAME, "prompts")) {
            McpSchema.Prompt definition = mapper.convertValue(
                    JSON.treeToValue(prompt, Map.class), McpSchema.Prompt.class);
            McpAsyncPrompt served = McpBlocking.prompt(McpSyncPrompt.of(definition,
                    (ctx, request) -> McpSyncResponse.result(
                            prompt(dispatcher, gets, mapper, request))));
            server.getPrompts().add(completions != null
                    ? served.withCompletionHandler(completions) : served);
        }
        // The adapter's cache hints on server/discover and every listing (CacheHints.forServer)
        McpCacheHint hint = new McpCacheHint(hints.ttlMs(),
                CacheScopes.PUBLIC.equals(hints.cacheScope()) ? McpSchema.CacheScope.PUBLIC
                        : McpSchema.CacheScope.PRIVATE);
        for (String method : McpCacheHint.METHODS) {
            server.setCacheHint(method, hint);
        }
        // Skills (SEP-2640): the three methods of the extension, answered by Ikanos's handlers,
        // and its advertisement
        SkillHandler skills = adapter.getSkillHandler();
        if (skills != null && !skills.isEmpty()) {
            for (String method : List.of(SkillsListHandler.METHOD_NAME,
                    SkillsGetHandler.METHOD_NAME, ResourcesDirectoryReadHandler.METHOD_NAME)) {
                McpCallHandler handler = dispatcher.getMethodHandler(method);
                server.getMethods().add(McpBlocking.method(method,
                        (ctx, params) -> McpSyncResponse.result(
                                extension(dispatcher, handler, method, params, mapper, hint))));
            }
            // A skill's SKILL.md is listed as a resource; its other files are read by URI, at any
            // depth, which only a template of the file's depth matches, so they are not listed
            server.getResourceTemplates().addAll(skillFileTemplates(skills, read));
            server.getExtensions().put(SkillHandler.EXTENSION_ID, Map.of("directoryRead", true));
        }
        // Tasks (SEP-2663): Restlet serves tasks/*, over a store that asks Ikanos's handlers,
        // which keep the principal that owns a task; a task tool's call answers with the task
        if (adapter.servesTasks()) {
            server.getInterceptors().add(tasksNeedTheExtension());
            server.setTaskStore(taskStore(dispatcher, mapper));
            server.getExtensions().put(McpTask.EXTENSION_ID, Map.of());
            // Task status notifications on subscriptions/listen streams (#1152): Ikanos agrees
            // to the tasks, and publishes their changes through Restlet's change broadcaster
            McpTaskNotifications notifications = new McpTaskNotifications(
                    adapter.getTaskService(), server.getChanges(), dispatcher,
                    !adapter.getMcpServerSpec().isStdio(),
                    adapter.getMcpServerSpec().getNamespace());
            server.getSubscriptions().add(notifications.subscription());
            server.getInterceptors().add(notifications.interceptor());
            server.setMaxListenStreams(McpTaskNotifications.MAX_LISTEN_STREAMS);
            adapter.setTaskNotifications(notifications);
        }
        // MCP Apps (SEP-1865): advertised when a tool links a ui:// view
        if (McpAppsMetadata.anyToolDeclaresUi(adapter.getMcpServerSpec().getTools().values())) {
            server.getExtensions().put(McpAppsMetadata.EXTENSION_ID, Map.of());
        }
        // OAuth Client Credentials (#1294): listed when the adapter accepts machine clients
        if (McpClientCredentialsExtension.advertisedBy(adapter.getMcpServerSpec())) {
            server.getExtensions().put(McpClientCredentialsExtension.EXTENSION_ID, Map.of());
        }
        // Files (experimental draft): advertised when the adapter opts in with a files block, with
        // the settings ServerDiscoverHandler writes
        if (adapter.getMcpServerSpec().getFiles() != null) {
            server.getExtensions().put(McpFiles.EXTENSION_ID, JSON.convertValue(
                    McpFiles.serverSettings(JSON, adapter.getMaxInlineBytes(),
                            adapter.getFileUploads() != null), Map.class));
        }
        return server;
    }

    /**
     * The templates that make Restlet resolve a read of any file of a served skill: one per file
     * depth, {@code skill://{p1}/{p2}} up to the deepest file. Restlet matches a variable to one
     * path segment only. Every file URI is {@code skill://<name>/<path>}, so a depth below 2 has no
     * file; the files are those snapshotted at startup, so the depths are fixed.
     */
    static List<McpResourceTemplate> skillFileTemplates(SkillHandler skills,
            McpAsyncResource read) {
        int deepest = 1;
        for (SkillManifest skill : skills.list()) {
            for (SkillManifest.SkillFile file : skill.files()) {
                String path = file.uri().substring(SkillHandler.SCHEME.length());
                deepest = Math.max(deepest, path.split("/").length);
            }
        }
        List<McpResourceTemplate> templates = new ArrayList<>();
        for (int depth = 2; depth <= deepest; depth++) {
            StringBuilder uri = new StringBuilder(SkillHandler.SCHEME);
            for (int segment = 1; segment <= depth; segment++) {
                uri.append(segment > 1 ? "/" : "").append("{p").append(segment).append('}');
            }
            templates.add(new McpResourceTemplate(
                    McpSchema.ResourceTemplate.builder(uri.toString(), "skill-file-" + depth)
                            .description("A file of a skill, " + depth + " segments deep (SEP-2640)")
                            .build(), read));
        }
        return templates;
    }

    /**
     * The instructions {@code server/discover} gives, as {@code ServerDiscoverHandler} writes
     * them: the adapter's description, plus where to find the skills.
     */
    static String instructions(ProtocolDispatcher dispatcher) {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION)
                .put("id", 0).put("method", ServerDiscoverHandler.METHOD_NAME);
        body.putObject("params");
        HandlerResult result = dispatcher.getMethodHandler(ServerDiscoverHandler.METHOD_NAME)
                .handle(body);
        return result instanceof HandlerSuccessResult success
                ? success.result().path("instructions").asString(null) : null;
    }

    /**
     * Asks a proxy, such as nginx, not to buffer a {@code subscriptions/listen} stream, as the
     * Streamable HTTP transport asks of every SSE stream: its notifications would otherwise
     * arrive late. Restlet's adapter does not set the header itself.
     */
    static Restlet unbufferedStreams(Context context, Restlet next) {
        return new org.restlet.routing.Filter(context, next) {
            @Override
            protected void afterHandle(Request request, Response response) {
                if (response.getEntity() != null && org.restlet.data.MediaType.TEXT_EVENT_STREAM
                        .equals(response.getEntity().getMediaType(), true)) {
                    response.getHeaders().set("X-Accel-Buffering", "no");
                }
            }
        };
    }

    /**
     * Serves a Restlet MCP adapter on stdio: Restlet's stdio connector reads one message per line
     * of the input and writes the answers to the output, over the adapter's methods, tools and
     * limits. Closing the input releases the read.
     *
     * @param adapter Restlet's adapter, already started
     * @param input the protocol input, such as stdin
     * @param output the protocol output, such as stdout
     * @param notifications the adapter's task notifications, which tell the client a stream ended
     *        (Restlet's connector does not), or {@code null} when the adapter serves no tasks
     * @return the started connector, to stop before the adapter
     */
    static org.restlet.Server serveStdio(McpServerAdapter adapter, java.io.InputStream input,
            java.io.OutputStream output, McpTaskNotifications notifications, Runnable ended)
            throws Exception {
        registerStdioConnector();
        // Restlet stops the stream when the connector ends: at the end of the input, once the
        // requests in flight are answered, or when it is stopped
        org.restlet.util.StreamTransport stream = new org.restlet.util.StreamTransport(input,
                notifications == null ? output : notifications.stdioOutput(output), () -> {
                    try {
                        input.close();
                    } catch (java.io.IOException e) {
                        // best effort: the read is released or the stop reports it
                    } finally {
                        ended.run();
                    }
                });
        if (notifications != null) {
            notifications.stdioTransport(stream);
        }
        Context context = new Context();
        context.getAttributes().put(McpProtocol.STREAM_TRANSPORT_ATTRIBUTE, stream);
        org.restlet.Server server = new org.restlet.Server(context,
                List.of(org.restlet.data.Protocol.STDIO), null, -1, adapter,
                StdioServerHelper.class.getCanonicalName());
        server.start();
        return server;
    }

    /** Makes Restlet's engine know the stdio connector, once. */
    private static synchronized void registerStdioConnector() {
        List<org.restlet.engine.connector.ConnectorHelper<org.restlet.Server>> registered =
                org.restlet.engine.Engine.getInstance().getRegisteredServers();
        if (registered.stream().noneMatch(StdioServerHelper.class::isInstance)) {
            registered.add(new StdioServerHelper(null));
        }
    }

    /**
     * Runs {@code work} with the request of the call current, as in a tool: Restlet calls a task
     * store outside the scope it gives a tool, so the request, which names the caller that owns
     * the task, would be missing, and every task would be read as the anonymous caller's.
     */
    static <T> T asCaller(McpRequestContext context, Callable<T> work) throws Exception {
        return context.withRestletLocals(work);
    }

    /** The methods of a task that only a client declaring the tasks extension may call. */
    static final java.util.Set<String> TASK_METHODS =
            java.util.Set.of("tasks/get", "tasks/update", "tasks/cancel");

    /** JSON-RPC Missing required client capability (MCP 2026-07-28). */
    static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;

    /**
     * Refuses {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} from a client
     * whose {@code clientCapabilities} do not declare the tasks extension, with {@code -32021}
     * naming it in {@code data.requiredCapabilities}, as the Tasks extension asks (ext-tasks,
     * Protocol Errors).
     */
    static McpInterceptor tasksNeedTheExtension() {
        return (message, context, chain) -> {
            if (message instanceof JsonRpc.JSONRPCRequest request
                    && TASK_METHODS.contains(request.method())
                    && !RequestClientCapabilities.from(request.params() == null ? null
                            : JSON.valueToTree(request.params())).supportsTasks()) {
                Map<String, Object> required = Map.of("extensions",
                        Map.of(RequestClientCapabilities.TASKS_EXTENSION, Map.of()));
                return Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                        new JsonRpc.JSONRPCResponse.JSONRPCError(
                                MISSING_REQUIRED_CLIENT_CAPABILITY,
                                request.method() + " needs the tasks extension",
                                Map.of("requiredCapabilities", required))));
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * The store Restlet's {@code tasks/*} methods read and write, answered by Ikanos's task
     * handlers, so a task keeps its owner, its journal and its errors. An unknown task, or one of another principal, is empty or {@code false}, which
     * Restlet answers as a task not found.
     */
    static McpTaskStore taskStore(ProtocolDispatcher dispatcher, McpJsonMapper mapper) {
        McpCallHandler gets = dispatcher.getMethodHandler(TasksGetHandler.METHOD_NAME);
        McpCallHandler updates = dispatcher.getMethodHandler(TasksUpdateHandler.METHOD_NAME);
        McpCallHandler cancels = dispatcher.getMethodHandler(TasksCancelHandler.METHOD_NAME);
        return new McpTaskStore() {
            @Override
            @SuppressWarnings("unchecked")
            public Mono<McpTask> get(String taskId, McpRequestContext context) {
                return Mono.fromCallable(() -> asCaller(context, () -> handle(dispatcher, gets,
                        TasksGetHandler.METHOD_NAME, Map.of("taskId", taskId), mapper)))
                        .flatMap(result -> {
                            if (!(result instanceof HandlerSuccessResult success)) {
                                return Mono.empty();
                            }
                            ObjectNode fields = success.result().deepCopy();
                            fields.remove(McpResultType.FIELD);
                            return Mono.just(McpTask.fromFields(
                                    (Map<String, ?>) JSON.treeToValue(fields, Map.class)));
                        });
            }

            @Override
            public Mono<Boolean> update(String taskId, Map<String, Object> responses,
                    McpRequestContext context) {
                Map<String, Object> params = new java.util.LinkedHashMap<>();
                params.put("taskId", taskId);
                params.put("inputResponses", responses);
                return Mono.fromCallable(() -> asCaller(context, () -> handle(dispatcher,
                        updates, TasksUpdateHandler.METHOD_NAME, params, mapper))
                        instanceof HandlerSuccessResult);
            }

            @Override
            public Mono<Boolean> cancel(String taskId, McpRequestContext context) {
                return Mono.fromCallable(() -> asCaller(context, () -> handle(dispatcher,
                        cancels, TasksCancelHandler.METHOD_NAME, Map.of("taskId", taskId),
                        mapper)) instanceof HandlerSuccessResult);
            }
        };
    }

    /**
     * Answers a method of an extension, such as {@code skills/list}, with the Ikanos handler as
     * {@link #call} does, its complete result carrying the adapter's cache hints.
     */
    static McpJsonResult extension(ProtocolDispatcher dispatcher, McpCallHandler handler,
            String method, Map<String, Object> params, McpJsonMapper mapper, McpCacheHint hint) {
        HandlerResult result = handle(dispatcher, handler, method, params, mapper);
        if (!(result instanceof HandlerSuccessResult success)) {
            throw error(((HandlerFailureResult) result).body());
        }
        ObjectNode fields = success.result().deepCopy();
        fields.remove(McpResultType.FIELD);
        McpJsonResult complete = McpJsonResult.complete(JSON.treeToValue(fields, Map.class));
        return hint != null ? complete.withCacheHint(hint) : complete;
    }

    /** The adapter's cache hints, a negative {@code ttlMs} sent as 0 (SEP-2549). */
    static CacheHints serverHints(McpServerSpec spec) {
        CacheHints hints = CacheHints.forServer(spec);
        return new CacheHints(Math.max(0, hints.ttlMs()), hints.cacheScope());
    }

    /** The entries an Ikanos list handler writes under {@code field}. */
    static List<JsonNode> listed(ProtocolDispatcher dispatcher, String method, String field) {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION)
                .put("id", 0).put("method", method);
        body.putObject("params");
        HandlerResult result = dispatcher.getMethodHandler(method).handle(body);
        if (!(result instanceof HandlerSuccessResult success)) {
            throw new IllegalStateException("Cannot list " + method + " for the Restlet MCP"
                    + " server: " + ((HandlerFailureResult) result).body());
        }
        List<JsonNode> entries = new ArrayList<>();
        success.result().path(field).forEach(entries::add);
        return entries;
    }

    /**
     * The name and version {@code server/discover} gives: the version of the server card
     * (SEP-2127), {@code card.version}, else the capability's {@code info.version}.
     */
    static McpSchema.Implementation serverInfo(
            io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        InfoSpec info = adapter.getCapability().getSpec().getInfo();
        String resolved = ServerCardBuilder.resolveVersion(
                adapter.getMcpServerSpec(), info);
        String version = resolved != null ? resolved : "unspecified";
        return McpSchema.Implementation
                .builder(adapter.getMcpServerSpec().getNamespace(), version).build();
    }

    /**
     * The 32-byte key of Restlet's {@code requestState} codec, derived from the capability's
     * sealing key with HMAC-SHA256 so the two never share a key.
     */
    static byte[] requestStateKey(SecretKey sealingKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sealingKey.getEncoded(), "HmacSHA256"));
            return mac.doFinal(REQUEST_STATE_KEY_INFO);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /**
     * Refuses a request whose token falls short of what it calls requires, before the call: the
     * OAuth2 restlet in front turns the denial into a 403 with the
     * {@code insufficient_scope} challenge (#999), whatever this server answers. A notification
     * answers to the adapter's requirement and gets no response. A
     * request without a credential, let through by {@code authentication.required: false}, may
     * only make the requests {@link ProtocolDispatcher#allowsAnonymous} accepts: any other gets
     * the 401 challenge of the adapter's authentication (#1291).
     */
    static McpInterceptor authorization(ProtocolDispatcher dispatcher) {
        return (message, context, chain) -> {
            Request http = context.transportRequest().orElse(null);
            Response response = context.transportResponse().orElse(null);
            JsonNode body = message instanceof JsonRpc.JSONRPCRequest request
                    ? envelope(request.id(), request.method(), request.params())
                    : message instanceof JsonRpc.JSONRPCNotification notification
                            ? envelope(null, notification.method(), notification.params())
                            : null;
            if (body != null && http != null && response != null
                    && AccessControl.isAnonymous(http)) {
                if (!dispatcher.allowsAnonymous(body, http)) {
                    AccessControl.requireCredential(response);
                    return message instanceof JsonRpc.JSONRPCRequest request
                            ? Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                                    new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                            "Unauthorized")))
                            : Mono.empty();
                }
            } else if (body != null && http != null && response != null) {
                for (AuthorizationSpec requirement : dispatcher.requirementsFor(body, http)) {
                    if (!AccessControl.enforce(requirement, dispatcher.requiredScopes(), http,
                            response)) {
                        return message instanceof JsonRpc.JSONRPCRequest request
                                ? Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                                        new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                                "Forbidden")))
                                : Mono.empty();
                    }
                }
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * Honours none of the {@code subscriptions/listen} fields MCP defines: for an adapter that
     * relays no change of a consumed MCP server ({@link #relayedOnly}).
     */
    static io.modelcontextprotocol.modern.server.SubscriptionRestriction withoutResourceUpdates() {
        return relayedOnly(java.util.Set.of(), false, false, false, (http, uri) -> false);
    }

    /**
     * Whether the caller of {@code http} may read {@code uri}, as the authorization interceptor
     * would let a {@code resources/read} of it through ({@link #authorization}): so a caller
     * learns of the updates of a resource only when it may read the resource. Over stdio, with no
     * HTTP request, it may.
     */
    static boolean mayRead(ProtocolDispatcher dispatcher, Request http, String uri) {
        if (http == null) {
            return true;
        }
        JsonNode read = envelope(null, ResourcesReadHandler.METHOD_NAME, Map.of("uri", uri));
        if (AccessControl.isAnonymous(http)) {
            return dispatcher.allowsAnonymous(read, http);
        }
        for (AuthorizationSpec requirement : dispatcher.requirementsFor(read, http)) {
            if (!AccessControl.allows(requirement, http)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Honours, of the {@code subscriptions/listen} fields MCP defines, only the changes Ikanos
     * relays from the consumed MCP servers it re-exposes ({@link ReExposedItems}): the updates of
     * the resources of {@code uris}, and the list changes of tools, resources or prompts when it
     * relays them. Its own lists never change after start, and it publishes no update of its own,
     * so the acknowledgment must not promise more (MCP 2026-07-28: it reflects the subset the
     * server agreed to honour). Of the resources, only those the caller may read
     * ({@code mayRead}, given the HTTP request of the stream, or {@code null} over stdio) are
     * honoured. Extension fields, such as the tasks stream, stay.
     */
    static io.modelcontextprotocol.modern.server.SubscriptionRestriction relayedOnly(
            java.util.Set<String> uris, boolean tools, boolean resources, boolean prompts,
            BiPredicate<Request, String> mayRead) {
        return (context, requested, honoured) -> {
            Request http = context.transportContext()
                    .get(McpProtocol.CONTEXT_KEY) instanceof McpRequestContext restlet
                            ? restlet.transportRequest().orElse(null) : null;
            List<String> kept = honoured.resourceSubscriptionsOrEmpty().stream()
                    .filter(uri -> uris.contains(uri) && mayRead.test(http, uri)).toList();
            return Mono.just(honoured
                    .with(McpSchema.SubscriptionFilter.RESOURCE_SUBSCRIPTIONS,
                            kept.isEmpty() ? null : kept)
                    .with(McpSchema.SubscriptionFilter.TOOLS_LIST_CHANGED,
                            tools && honoured.wantsToolsListChanged() ? Boolean.TRUE : null)
                    .with(McpSchema.SubscriptionFilter.RESOURCES_LIST_CHANGED,
                            resources && honoured.wantsResourcesListChanged() ? Boolean.TRUE
                                    : null)
                    .with(McpSchema.SubscriptionFilter.PROMPTS_LIST_CHANGED,
                            prompts && honoured.wantsPromptsListChanged() ? Boolean.TRUE : null));
        };
    }

    /**
     * {@link #asTheDefaultServerAdvertises(boolean, boolean, boolean, boolean)}, relaying
     * nothing.
     */
    static McpInterceptor asTheDefaultServerAdvertises() {
        return asTheDefaultServerAdvertises(false, false, false, false);
    }

    /**
     * Advertises only what Ikanos does on {@code server/discover}: Restlet adds
     * {@code listChanged} to tools, resources and prompts, which Ikanos notifies only when it
     * relays the list changes of a consumed MCP server it re-exposes ({@link ReExposedItems}), as
     * its own lists are fixed at start, and has no switch for it. With resource subscriptions
     * turned off, Restlet 3.0.0-m4 still writes {@code subscribe: false}, where Ikanos leaves the
     * field out; it is {@code true} when Ikanos relays the updates of a subscribed resource.
     * The SDK lists the modern version only in {@code supportedVersions}, where Restlet's
     * {@code -32022} also names the legacy one its edge serves: the list is
     * {@link ProtocolDispatcher#SERVED_PROTOCOL_VERSIONS}, as the server card's.
     *
     * @param subscribe whether resource updates are relayed
     * @param tools whether the list changes of tools are relayed
     * @param resources whether the list changes of resources are relayed
     * @param prompts whether the list changes of prompts are relayed
     */
    static McpInterceptor asTheDefaultServerAdvertises(boolean subscribe, boolean tools,
            boolean resources, boolean prompts) {
        Map<String, Boolean> listChanged = Map.of("tools", tools, "resources", resources,
                "prompts", prompts);
        return (message, context, chain) -> chain.proceed(message, context).map(response -> {
            if (message instanceof JsonRpc.JSONRPCRequest request
                    && "server/discover".equals(request.method()) && response.error() == null
                    && response.result() != null) {
                JsonNode result = JSON.valueToTree(response.result());
                boolean changed = false;
                if (result.path("capabilities") instanceof ObjectNode capabilities
                        && !capabilities.has("logging")) {
                    // MCP logging (#73): any request may set io.modelcontextprotocol/logLevel in
                    // its _meta and get the log messages of what it runs before its response
                    capabilities.putObject("logging");
                    changed = true;
                }
                for (String feature : List.of("tools", "resources", "prompts")) {
                    if (result.path("capabilities").path(feature) instanceof ObjectNode advertised) {
                        changed |= advertised.remove("listChanged") != null;
                        changed |= advertised.remove("subscribe") != null;
                        if (listChanged.get(feature)) {
                            advertised.put("listChanged", true);
                        }
                        if (subscribe && "resources".equals(feature)) {
                            advertised.put("subscribe", true);
                        }
                    }
                }
                if (result instanceof ObjectNode fields) {
                    ProtocolDispatcher.putSupportedProtocolVersions(fields, "supportedVersions");
                    changed = true;
                }
                if (changed) {
                    return JsonRpc.JSONRPCResponse.result(response.id(), result);
                }
            }
            return response;
        });
    }

    /**
     * Refuses a request whose {@code io.modelcontextprotocol/logLevel} is no MCP log level with
     * {@code -32602}, whatever its method, as a client configuration error is said rather than
     * ignored (#73).
     */
    static McpInterceptor logLevelMustBeALevel() {
        return (message, context, chain) -> {
            if (message instanceof JsonRpc.JSONRPCRequest request && request.params() != null) {
                try {
                    McpLogging.levelOf(envelope(request.id(), request.method(), request.params()));
                } catch (IllegalArgumentException e) {
                    return Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                            new JsonRpc.JSONRPCResponse.JSONRPCError(
                                    io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS
                                            .getCode(),
                                    "Invalid params: " + e.getMessage(), null)));
                }
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * Refuses a request whose endpoint URL selects an unknown tool search mode, whatever its
     * method: a client configuration error is said loudly rather than answered with every tool.
     */
    static McpInterceptor requestContext(ToolSearchCatalog catalog) {
        return (message, context, chain) -> {
            Request http = context.transportRequest().orElse(null);
            if (message instanceof JsonRpc.JSONRPCRequest request) {
                // What the client renders and fills, for the tool filters, which see no request
                // body
                RequestClientCapabilities capabilities = RequestClientCapabilities.from(
                        request.params() == null ? null : JSON.valueToTree(request.params()));
                context.attributes().put(RENDERS_VIEWS,
                        McpAppsMetadata.rendersViews(capabilities));
                context.attributes().put(SUPPORTS_FILES, capabilities.supportsFiles());
            }
            if (message instanceof JsonRpc.JSONRPCRequest request && http != null) {
                try {
                    io.ikanos.engine.exposes.mcp.model.McpRequestContext.from(http, catalog);
                } catch (IllegalArgumentException e) {
                    return Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                            new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                    "Invalid Request: " + e.getMessage())));
                }
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * Whether a request can be in deferred mode, which is when the meta-tools exist. Without it
     * the catalog keeps the listed mode, and a tool of the capability may be named like a
     * meta-tool: the catalog only warns of that, so neither the registration nor the filter may
     * take the name from the tool.
     */
    static boolean servesDeferred(ToolSearchCatalog catalog) {
        return catalog != null && (catalog.defaultMode() == ToolSearchMode.DEFERRED
                || catalog.isClientSelectable() && catalog.isAvailable());
    }

    /**
     * Lists the tools as {@code ToolsListHandler} does: in deferred tool search mode
     * ({@code ?toolSearch=deferred}), the meta-tools, whatever the tags, then the pinned tools;
     * otherwise every tool but the meta-tools. A tag filter ({@code ?tags=a,b}) keeps the tools
     * that carry one of its tags. The filter limits discovery, not access: {@code tools/call}
     * still calls a tool it leaves out.
     */
    static McpToolFilter toolFilter(ToolSearchCatalog catalog, Map<String, List<String>> tags) {
        Set<String> metaTools = new HashSet<>();
        Set<String> pinned = new HashSet<>();
        if (catalog != null) {
            catalog.metaTools().forEach(tool -> metaTools.add(tool.name()));
            catalog.pinnedTools().forEach(tool -> pinned.add(tool.name()));
        }
        return (context, tool) -> {
            Request http = context.transportRequest().orElse(null);
            io.ikanos.engine.exposes.mcp.model.McpRequestContext request;
            try {
                request = io.ikanos.engine.exposes.mcp.model.McpRequestContext.from(http,
                        catalog);
            } catch (IllegalArgumentException e) {
                return Mono.just(true); // refused by requestContext before listing
            }
            boolean meta = metaTools.contains(tool.name());
            if (request.mode() == ToolSearchMode.DEFERRED) {
                return Mono.just(meta || pinned.contains(tool.name())
                        && request.acceptsTags(tags.getOrDefault(tool.name(), List.of())));
            }
            return Mono.just(!meta
                    && request.acceptsTags(tags.getOrDefault(tool.name(), List.of())));
        };
    }

    /** The names of the tools whose MCP Apps {@code visibility} leaves out {@code model}. */
    static java.util.Set<String> appOnlyTools(
            io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        java.util.Set<String> names = new java.util.HashSet<>();
        adapter.getMcpServerSpec().getTools().values().forEach(tool -> {
            if (McpAppsMetadata.isAppOnly(tool.getUi())) {
                names.add(tool.getName());
            }
        });
        return names;
    }

    /**
     * Lists an app-only tool only to a client whose request declares the MCP Apps extension, as
     * {@code ToolsListHandler} does: a client that renders no views would show it to its model.
     * Like the tag filter, it limits discovery, not access.
     */
    static McpToolFilter appOnlyFilter(java.util.Set<String> appOnly) {
        return (context, tool) -> Mono.just(!appOnly.contains(tool.name())
                || Boolean.TRUE.equals(context.attributes().get(RENDERS_VIEWS)));
    }

    /**
     * Lists a tool that takes a file only to a client whose request declares the files
     * extension, as {@code ToolsListHandler} does: another client could not fill its file
     * argument. Like the tag filter, it limits discovery, not access.
     */
    static McpToolFilter filesFilter(io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        return (context, tool) -> Mono.just(!adapter.takesFiles(tool.name())
                || Boolean.TRUE.equals(context.attributes().get(SUPPORTS_FILES)));
    }

    /** The fields of an {@code upload_required} result, its {@code requestState} marked. */
    static Map<String, Object> uploadRound(Map<String, Object> fields) {
        if (fields.get("requestState") instanceof String state) {
            Map<String, Object> marked = new LinkedHashMap<>(fields);
            marked.put("requestState", UPLOAD_STATE_PREFIX + state);
            return marked;
        }
        return fields;
    }

    /**
     * Claims, from the SDK's codec, the {@code requestState} of a {@code tools/call} that retries
     * an {@code upload_required} round: one that starts with {@link #UPLOAD_STATE_PREFIX}, on a
     * tool that takes files. Restlet then passes it unchanged in {@code params.requestState}, and
     * {@link #handle} gives it to Ikanos's handler, which opens and checks it as on any server
     * (seal, expiry, principal, tool, arguments): the codec checks nothing on a claimed state. Any
     * other {@code requestState} is left to the codec.
     */
    static BiPredicate<io.modelcontextprotocol.modern.server.McpRequestContext, String> uploadStates(
            io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        return (context, state) -> claimsUploadState(context.method(), context.primitiveName(),
                state, adapter::takesFiles);
    }

    /**
     * Whether a {@code requestState} is the state of an upload retry ({@link #uploadStates}): on a
     * {@code tools/call} of a tool that takes files, starting with {@link #UPLOAD_STATE_PREFIX}.
     */
    static boolean claimsUploadState(String method, String tool, String state,
            Predicate<String> takesFiles) {
        return ToolsCallHandler.METHOD_NAME.equals(method) && tool != null && state != null
                && state.startsWith(UPLOAD_STATE_PREFIX) && takesFiles.test(tool);
    }

    /**
     * Answers a {@code resources/read} of a directory or a malformed path under a static
     * resource as the Ikanos handler does: {@code -32602} without {@code data}, as the URI is
     * invalid, not missing (#1309). Restlet registers only the files listed at start, so the SDK
     * answers every other URI with the not-found of SEP-2164 ({@code data.uri}); the not-found
     * stays for a missing file or a path that escapes the location.
     */
    static McpInterceptor staticResourceReads(ResourceHandler resources) {
        return (message, context, chain) -> chain.proceed(message, context).map(response -> {
            if (resources != null && message instanceof JsonRpc.JSONRPCRequest request
                    && ResourcesReadHandler.METHOD_NAME.equals(request.method())
                    && response.error() != null && response.error().data() != null) {
                String uri = JSON.valueToTree(request.params()).path("uri").asString(null);
                if (uri == null || !uri.equals(JSON.valueToTree(response.error().data())
                        .path("uri").asString(null))) {
                    return response;
                }
                try {
                    resources.checkStatic(uri);
                } catch (ResourceNotFoundException | java.io.IOException e) {
                    return response;
                } catch (IllegalArgumentException e) {
                    return JsonRpc.JSONRPCResponse.error(request.id(),
                            new JsonRpc.JSONRPCResponse.JSONRPCError(
                                    io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS
                                            .getCode(),
                                    "Invalid params: " + e.getMessage(), null));
                }
            }
            return response;
        });
    }

    /** A request as the JSON-RPC envelope Ikanos reads. */
    static JsonNode envelope(Object id, String method, Object params) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        if (id != null) {
            envelope.put("id", id);
        }
        envelope.put("method", method);
        envelope.put("params", params);
        return JSON.valueToTree(envelope);
    }

    /**
     * Answers a {@code tools/call} as {@link #call} does, and streams before the result the
     * notifications the request asked for in its {@code _meta}: the log messages of
     * {@code io.modelcontextprotocol/logLevel} (#73) and the progress of its
     * {@code progressToken} (#1213), on the request's own stream, as Restlet writes it (events of
     * an SSE response over HTTP, whose clients must accept {@code text/event-stream}, or lines
     * before the response over stdio). A request that asks for none is answered as a plain
     * result.
     */
    static McpSyncResponse<McpSchema.CallToolOutcome> toolCall(ProtocolDispatcher dispatcher,
            McpCallHandler calls, McpJsonMapper mapper, McpSchema.CallToolRequest request) {
        JsonNode asked = envelope(0, ToolsCallHandler.METHOD_NAME,
                mapper.convertValue(request, Map.class));
        if (!McpNotifications.requested(asked)) {
            return McpSyncResponse.result(call(dispatcher, calls, mapper, request));
        }
        // The request keeps its slot in the adapter's maxRequestsInProgress until the stream
        // ends, not until the response starts (#920)
        Runnable giveBackSlot = RequestSlot.defer(Request.getCurrent());
        return McpSyncResponse.streaming(notifier -> {
            try {
                return McpNotifications.sendingTo(JSON, asked,
                        notification -> forward(notifier, notification),
                        () -> call(dispatcher, calls, mapper, request));
            } finally {
                giveBackSlot.run();
            }
        });
    }

    /**
     * Hands a notification the engine produced to Restlet's notifier of the request: progress as
     * progress, which Restlet keys on the request's token and keeps increasing, any other as the
     * notification of its method.
     */
    static void forward(McpSyncNotifier notifier, ObjectNode notification) {
        JsonNode params = notification.path("params");
        if (McpProgress.METHOD.equals(notification.path("method").asString())) {
            notifier.progress(params.path("progress").asDouble(),
                    params.has("total") ? params.path("total").asDouble() : null,
                    params.path("message").asString(null));
        } else {
            notifier.notify(notification.path("method").asString(),
                    JSON.treeToValue(params, Map.class));
        }
    }

    /**
     * Answers a {@code tools/call} with the Ikanos handler, within the request's span, identity,
     * owner and caller claims.
     */
    static McpSchema.CallToolOutcome call(ProtocolDispatcher dispatcher, McpCallHandler calls,
            McpJsonMapper mapper, McpSchema.CallToolRequest request) {
        return outcome(handle(dispatcher, calls, ToolsCallHandler.METHOD_NAME, request, mapper),
                mapper, McpSchema.CallToolResult.class);
    }

    /**
     * Answers a {@code resources/read} with the Ikanos handler, as {@link #call} does, the
     * adapter's cache hints added where the resource sets none.
     */
    static McpSchema.ReadResourceOutcome read(ProtocolDispatcher dispatcher,
            McpCallHandler reads, McpJsonMapper mapper, McpSchema.ReadResourceRequest request,
            CacheHints hints) {
        HandlerResult result = handle(dispatcher, reads, ResourcesReadHandler.METHOD_NAME,
                request, mapper);
        if (result instanceof HandlerSuccessResult success && McpResultType.COMPLETE
                == McpResultType.fromWire(
                        success.result().path(McpResultType.FIELD).asString(null))) {
            ObjectNode value = success.result();
            if (!value.has("ttlMs")) {
                value.put("ttlMs", hints.ttlMs());
            }
            if (!value.has("cacheScope")) {
                value.put("cacheScope", hints.cacheScope());
            }
        }
        return outcome(result, mapper, McpSchema.ReadResourceResult.class);
    }

    /** Answers a {@code prompts/get} with the Ikanos handler, as {@link #call} does. */
    static McpSchema.GetPromptOutcome prompt(ProtocolDispatcher dispatcher, McpCallHandler gets,
            McpJsonMapper mapper, McpSchema.GetPromptRequest request) {
        return outcome(handle(dispatcher, gets, PromptsGetHandler.METHOD_NAME, request, mapper),
                mapper, McpSchema.GetPromptResult.class);
    }

    /**
     * The completion handler of every prompt and resource template: answers a
     * {@code completion/complete} with {@link CompletionCompleteHandler}, as {@link #call} does,
     * so a completion gets the same values and refusals through either path.
     */
    static McpAsyncCompletionHandler completionHandler(ProtocolDispatcher dispatcher,
            McpJsonMapper mapper) {
        McpCallHandler completions =
                dispatcher.getMethodHandler(CompletionCompleteHandler.METHOD_NAME);
        return McpBlocking.completion((ctx, request) -> outcome(
                handle(dispatcher, completions, CompletionCompleteHandler.METHOD_NAME, request,
                        mapper), mapper, McpSchema.CompleteResult.class));
    }

    /**
     * Runs an Ikanos method handler for an SDK request, within the request's span, identity,
     * owner and caller claims ({@link ProtocolDispatcher#traced}).
     */
    static HandlerResult handle(ProtocolDispatcher dispatcher, McpCallHandler handler,
            String method, Object request, McpJsonMapper mapper) {
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        body.put("id", 0);
        body.put("method", method);
        JsonNode params = JSON.valueToTree(mapper.convertValue(request, Map.class));
        body.set("params", params);
        Request http = Request.getCurrent();
        // The caller's validated claims, for {{auth.claims...}} templates (#998), as the default
        // server binds them around its dispatch
        return CallerClaims.runAs(CallerClaims.of(http), AccessControl.isAnonymous(http),
                () -> dispatcher.traced(body, http, context -> handler.handle(body, context), e -> {
                    throw new McpException(INVALID_REQUEST, "Invalid Request: " + e.getMessage());
                }));
    }

    /**
     * The SDK's form of a handler result: the complete result as {@code complete}, or the input
     * the handler asks for. A handler failure becomes the same JSON-RPC error.
     */
    @SuppressWarnings("unchecked")
    static <O extends McpSchema.Result> O outcome(HandlerResult result, McpJsonMapper mapper,
            Class<? extends O> complete) {
        return switch (result) {
            case HandlerFailureResult failure -> throw error(failure.body());
            case HandlerSuccessResult success -> {
                ObjectNode value = success.result();
                McpResultType type = McpResultType
                        .fromWire(value.path(McpResultType.FIELD).asString(null));
                Map<?, ?> fields = JSON.treeToValue(value, Map.class);
                yield switch (type) {
                    case COMPLETE -> mapper.convertValue(fields, complete);
                    // An input_required result answers every method that may ask for input
                    case INPUT_REQUIRED ->
                            (O) mapper.convertValue(fields, McpSchema.InputRequiredResult.class);
                    // A task tool the request allows to run as a task: Restlet writes the task
                    case TASK -> (O) new McpTaskResult(McpTask.fromFields((Map<String, ?>) fields));
                    // The out-of-band upload round of the files extension, which the SDK has
                    // no type for: written as the handler wrote it
                    case UPLOAD_REQUIRED -> (O) new PassThroughResult(uploadRound(asFields(fields)));
                };
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asFields(Map<?, ?> fields) {
        return (Map<String, Object>) fields;
    }

    /**
     * A tool result the SDK has no type for, such as the {@code upload_required} round of the
     * files extension: its fields are written as they are, {@code resultType} included.
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties({"fields", "resultType", "meta"})
    record PassThroughResult(Map<String, Object> fields) implements McpSchema.CallToolOutcome {

        @Override
        @com.fasterxml.jackson.annotation.JsonAnyGetter
        public Map<String, Object> fields() {
            return fields;
        }

        @Override
        public String resultType() {
            return String.valueOf(fields.get(McpResultType.FIELD));
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> meta() {
            return fields.get("_meta") instanceof Map<?, ?> meta ? (Map<String, Object>) meta
                    : null;
        }
    }

    /** The JSON-RPC error of a failure's response body. */
    static McpException error(ObjectNode body) {
        JsonNode error = body != null ? body.path("error") : JSON.missingNode();
        Object data = error.has("data") ? JSON.treeToValue(error.get("data"), Object.class)
                : null;
        return new McpException(error.path("code").asInt(INTERNAL_ERROR),
                error.path("message").asString("Internal error"), data);
    }
}
