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

import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.mcp.McpClientException;
import io.ikanos.engine.consumes.mcp.McpReadResult;
import io.ikanos.engine.consumes.mcp.UpstreamChange;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.mcp.McpServerSkillSpec;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.ServerHost;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchProviders;
import io.ikanos.engine.exposes.mcp.ServerCardBuilder.Template;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.engine.consumes.mcp.UpstreamTasks;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpPromptMessageSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolContentSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.modelcontextprotocol.spec.McpSchema;
import org.restlet.Context;
import org.restlet.Restlet;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.routing.Filter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.time.Clock;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.handler.ToolsCallHandler;
import io.ikanos.engine.exposes.mcp.files.McpFileDownloads;
import io.ikanos.engine.exposes.mcp.files.McpFileUploads;
import io.ikanos.validation.BinarySize;
import io.ikanos.validation.FileInputs;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.consumes.sql.SqlWriteExposure;
import io.ikanos.engine.execution.Elicitation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.ikanos.validation.GuestSharedState;
import io.ikanos.validation.McpResourceIdentifier;
/**
 * MCP Server Adapter implementation.
 * 
 * Supports two transports, selected via the spec's {@code transport} field:
 * <ul>
 * <li>{@code http} (default) — Streamable HTTP, served by Restlet's {@code org.restlet.ext.mcp}</li>
 * <li>{@code stdio} — stdin/stdout JSON-RPC for local IDE integration, served by the same</li>
 * </ul>
 * 
 * In both modes, tool definitions and the {@link ToolHandler}, {@link ResourceHandler},
 * {@link PromptHandler} and {@link SkillHandler} are shared. Only the I/O layer differs.
 */
public class McpServerAdapter extends ServerAdapter {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /**
     * Longest wait for running tasks to reach their next action when the adapter stops. A task
     * still in its action after it is cut short there, and resumed by the next start.
     */
    static final java.time.Duration DRAIN_TIMEOUT = java.time.Duration.ofSeconds(30);

    /** Longest wait, on stop, for the open subscriptions/listen streams to answer their request. */
    static final java.time.Duration SUBSCRIPTIONS_CLOSE_TIMEOUT = java.time.Duration.ofSeconds(2);

    /** Restlet's MCP adapter, which owns the protocol over HTTP and over stdio. */
    private final AtomicReference<org.restlet.ext.mcp.McpServerAdapter> restletServer =
            new AtomicReference<>();

    /** The Restlet server of the stdio connector. */
    private final AtomicReference<org.restlet.Server> stdioServer = new AtomicReference<>();

    /** Completed when the stdio transport has ended: its input closed, its requests answered. */
    private final java.util.concurrent.CompletableFuture<Void> stdioEnded =
            new java.util.concurrent.CompletableFuture<>();

    /** The streams the stdio transport reads and writes, for the tests: else stdin and stdout. */
    private final AtomicReference<Streams> stdioStreams = new AtomicReference<>();

    /** The input and the output of the stdio transport. */
    record Streams(java.io.InputStream input, java.io.OutputStream output) {
    }

    /** OAuth 2.1 restlet, set when the HTTP transport uses {@code oauth2} authentication. */
    private final AtomicReference<McpOAuth2Restlet> oauth2Restlet = new AtomicReference<>();

    /** Server card requests served at once, apart from the MCP endpoint's own limit. */
    static final int CARD_REQUESTS_IN_PROGRESS = 8;

    /** The server card (SEP-2127), set when the HTTP transport declares a card. */
    private final AtomicReference<Template> serverCard = new AtomicReference<>();

    private final ToolHandler toolHandler;
    private final List<McpSchema.Tool> tools;
    private final Map<String, String> toolLabels;
    private final Map<String, List<String>> toolTags;
    private final ToolSearchCatalog toolSearchCatalog;
    private final ResourceHandler resourceHandler;
    private final PromptHandler promptHandler;
    private final SkillHandler skillHandler;
    /** What the adapter re-exposes of the consumed MCP servers, and relays of them. */
    private final ReExposedItems reExposedItems;
    /** Reads the consumed MCP skills re-exposed skills call; made on first use. */
    private final AtomicReference<OperationStepExecutor> skillReads = new AtomicReference<>();
    private final McpTaskService taskService;
    private final McpRequestState requestState;
    private final McpFileDownloads fileDownloads;

    /** Out-of-band uploads through presigned URLs, or {@code null} when no tool takes them. */
    private final McpFileUploads fileUploads;

    /** The task notifications of {@code subscriptions/listen}, or {@code null} without tasks. */
    private final AtomicReference<McpTaskNotifications> taskNotifications =
            new AtomicReference<>();

    /** The warning logged when this adapter started, or {@code null}; for the tests. */
    private final AtomicReference<String> startupWarning = new AtomicReference<>();

    private static final Logger LOGGER = Logger.getLogger(McpServerAdapter.class.getName());

    /** The tools that take a file: listed only to clients of the files extension. */
    private final Set<String> fileTools;

    /** The inline upload limit of the files extension, {@code 0} when the block declares none. */
    private final long maxInlineBytes;

    public McpServerAdapter(Capability capability, McpServerSpec serverSpec) {
        super(capability, serverSpec);
        inheritConsumedPromptArguments(capability, serverSpec);
        this.reExposedItems = new ReExposedItems(capability, serverSpec);
        this.requestState = McpRequestState.withKey(capability.getSealingKey(),
                capability.getSpecDigest());
        AccessControl.checkAtStartup(serverSpec, serverSpec.isStdio(),
                AccessControl.declaredIn(serverSpec));

        // Files extension (experimental): only when the exposes block declares files
        this.fileDownloads = McpFileDownloads.of(serverSpec, Clock.systemUTC());
        this.maxInlineBytes = serverSpec.getFiles() != null
                ? BinarySize.parse(serverSpec.getFiles().uploadsOrDefault()
                        .maxInlineBytesOrDefault())
                : 0;

        // Create the tool handler first (transport-agnostic): it owns each tool's output
        // contract, which buildMcpTool() advertises as the MCP outputSchema.
        // A tool's declared content may embed a resource of this adapter (#1214), read as
        // resources/read reads it, once the resource handler below exists
        this.toolHandler = new ToolHandler(capability, serverSpec.getTools(),
                serverSpec.getNamespace(), serverSpec.getMaxBinarySize(), fileDownloads,
                maxInlineBytes, this::readEmbeddedResource);
        this.fileTools = fileTools(capability, serverSpec, toolHandler);
        this.fileUploads = McpFileUploads.of(capability, serverSpec,
                toolHandler::getInputParameters, requestState, maxInlineBytes);

        // Build MCP Tool definitions from the spec
        this.tools = new ArrayList<>();
        this.toolLabels = new HashMap<>();
        this.toolTags = new HashMap<>();
        Context.getCurrentLogger().log(Level.INFO, "Building MCP Tool definitions from the spec");

        for (McpServerToolSpec toolSpec : serverSpec.getTools().values()) {
            if (toolSpec == null || toolSpec.getName() == null
                    || toolSpec.getName().isBlank()) {
                Context.getCurrentLogger().warning(
                        "Skipping malformed MCP tool declaration: tool or name is missing");
                continue;
            }

            checkReadOnlyHint(capability, serverSpec, toolSpec);
            this.tools.add(buildMcpTool(toolSpec));
            if (toolSpec.getTitle() != null) {
                this.toolLabels.put(toolSpec.getName(), toolSpec.getTitle());
            }
            this.toolTags.put(toolSpec.getName(), List.copyOf(toolSpec.getTags()));
        }

        // Tool search: validated here, so a bad toolSearch block fails the load. The index itself
        // is only built on the first search, by the provider found on the classpath, if any.
        this.toolSearchCatalog = new ToolSearchCatalog(serverSpec, tools, toolLabels, toolTags,
                ToolSearchProviders.find());

        // Create the resource handler (transport-agnostic)
        this.resourceHandler = new ResourceHandler(capability, serverSpec.getResources(),
                serverSpec.getNamespace(), serverSpec.getMaxBinarySize());

        // MCP Apps: every tool ui.resourceUri must resolve to a declared ui:// view, static or
        // passed through from a consumed MCP server
        McpAppsMetadata.validate(serverSpec.getTools().values(),
                serverSpec.getResources().values(), resourceHandler,
                reExposedItems::passesThrough);

        // Create the prompt handler (transport-agnostic); a message may embed a resource of this
        // adapter, read as resources/read reads it (skill:// files included)
        this.promptHandler = new PromptHandler(serverSpec.getPrompts(),
                this::readEmbeddedResource);
        requireEmbeddedResourcesThatDoNotAsk(serverSpec);

        // Skills (SEP-2640): validated and snapshotted once, here, so a bad skill fails startup;
        // one that re-exposes a consumed MCP skill reads it from the upstream on each read
        this.skillHandler = new SkillHandler(serverSpec.getSkills(), serverSpec.getTools().keySet(),
                serverSpec.getResources().values().stream()
                        .map(McpServerResourceSpec::getUri).toList(), this::readConsumedSkill);

        // Tasks (SEP-2663) need somewhere to keep executions: only in a durable mode.
        Durability durability = capability.getDurability();
        this.taskService = durability != null && durability.isDurable()
                ? new McpTaskService(durability.runner(), Clock.systemUTC(),
                        durability.retentionMs())
                        .whenCancelled(id -> UpstreamTasks.cancelUnder(capability,
                                durability.runner(), id))
                : null;

        // Callers without a credential share one guest owner: say so when they can create state
        // (#1291)
        String guestWarning = GuestSharedState.warning(serverSpec,
                tool -> taskService != null && isTaskTool(tool.getName()),
                fileDownloads != null && fileDownloads.hostsDownloads(),
                tool -> fileUploads != null && fileUploads.takesHostedUploads(tool.getName()));
        if (guestWarning != null) {
            LOGGER.log(Level.WARNING, guestWarning);
        }

        // A prompt's step values must not share a name with what its caller sends (#1307)
        PromptSteps.requireDistinctNames(serverSpec.getPrompts().values());

        if (serverSpec.isStdio() && serverSpec.getCard() != null) {
            throw new IllegalArgumentException("The mcp adapter '" + serverSpec.getNamespace()
                    + "' declares 'card' with transport stdio; server cards are served over"
                    + " HTTP only. Remove 'card'.");
        }

        // An upload retry runs the tool directly: a state that answers an upload request cannot
        // also carry answers to questions. On an adapter that hosts uploads, that is every tool
        // that takes a file
        if (fileUploads != null) {
            for (String tool : fileUploads.tools()) {
                if (mayElicit(tool)) {
                    throw new IllegalArgumentException("MCP tool '" + tool + "' takes files out of"
                            + " band (upload, or files.uploads.hosted) and may ask for input"
                            + " (elicit, sample or roots): it cannot do both");
                }
            }
        }

        if (serverSpec.isStdio()) {
            initStdioTransport();
        } else {
            initHttpTransport(serverSpec);
        }
    }

    /**
     * The tools that take a file: through their own inputs, or through the flow of their
     * {@code ref}, even when they declare inputs of their own, since the flow checks its file
     * inputs whatever the tool declares. A file input needs the files extension, so a tool that
     * takes one on an adapter without {@code files} fails the load: no client could send it a
     * file.
     */
    static Set<String> fileTools(Capability capability, McpServerSpec serverSpec,
            ToolHandler toolHandler) {
        Set<String> names = new HashSet<>();
        for (McpServerToolSpec tool : serverSpec.getTools().values()) {
            if (tool != null && tool.getName() != null && (FileInputs.takesFiles(
                    toolHandler.getInputParameters(tool.getName()))
                    || (tool.getRef() != null && FileInputs.takesFiles(
                            capability.lookupFlow(tool.getRef()).getInputParameters())))) {
                if (serverSpec.getFiles() == null) {
                    throw new IllegalArgumentException("MCP tool '" + tool.getName()
                            + "' takes a file (type: file), which needs 'files' on its exposes"
                            + " block '" + serverSpec.getNamespace() + "'");
                }
                names.add(tool.getName());
            }
        }
        return Set.copyOf(names);
    }

    /**
     * Initialize the Streamable HTTP transport (Restlet's MCP adapter).
     */
    private void initHttpTransport(McpServerSpec serverSpec) {
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(this);

        Context context = new Context();
        context.getAttributes().put("dispatcher", dispatcher);

        org.restlet.ext.mcp.McpServerAdapter mcp =
                RestletMcpServer.create(this, dispatcher, context);
        this.restletServer.set(mcp);
        // DnsRebindingFilter, outermost, has already checked Origin against the adapter's
        // allowed origins (#1209); Restlet's own check admits no Origin by default, so a
        // browser client the filter lets through would be refused again: drop the header here.
        Restlet checked = new Filter(context, mcp) {
            @Override
            protected int beforeHandle(Request request, Response response) {
                request.getHeaders().removeAll("Origin", true);
                return CONTINUE;
            }
        };
        // The hosted links and upload targets of the files extension sit under the MCP address
        Restlet endpoint = limitRequestsInProgress(McpFilesResource.routeAhead(context,
                RestletMcpServer.unbufferedStreams(context, checked)));

        // Server card (SEP-2127): public by default, so it is routed ahead of the trusted peer
        // check and the authentication chain. With card.authenticated, only its CORS preflight
        // is: GET goes through the authentication chain when the adapter declares one, else
        // through the trusted peer check in forwarded mode, so it is restricted like the rest.
        ServerCardRestlet cardRestlet = buildServerCardRestlet(context, serverSpec,
                dispatcher.getIdentityResolver());
        boolean cardRestricted = cardRestlet != null
                && ServerCardBuilder.isRestricted(serverSpec);
        Restlet limitedCard = cardRestlet != null
                ? limitSideRequestsInProgress(CARD_REQUESTS_IN_PROGRESS, "server-card",
                        cardRestlet) : null;
        if (cardRestricted && serverSpec.getAuthentication() != null) {
            // Behind authentication, the card also takes the adapter's authorization, as every
            // MCP request does on the MCP server, so a token the endpoint refuses gets a 403
            endpoint = new ServerCardRoute(context, serverSpec.getPath(),
                    authorizeCard(context, serverSpec, limitedCard), false, endpoint);
        }

        Restlet chain = buildServerChain(endpoint);
        AgentIdentityResolver identityResolver = dispatcher.getIdentityResolver();
        if (cardRestricted && serverSpec.getAuthentication() == null) {
            // Forwarded mode without authentication: the trusted peer check is the boundary.
            chain = new ServerCardRoute(context, serverSpec.getPath(), limitedCard, false, chain);
        }
        if (identityResolver.isForwarded()) {
            // The gateway is the authentication boundary: refuse other peers before anything else.
            chain = new TrustedPeerFilter(context, identityResolver, chain);
        }
        Predicate<String> cardPath = path -> false;
        if (limitedCard != null) {
            ServerCardRoute route = new ServerCardRoute(context, serverSpec.getPath(), limitedCard,
                    cardRestricted, chain);
            cardPath = route::isCardPath;
            chain = route;
        }
        // Outermost, in front of the server card and authentication, so a rebound request gets
        // no card and no challenge (#1209).
        HostOriginPolicy policy = HostOriginPolicy.of(serverSpec,
                ServerHost.resolveHosts(this, getCapability().getBindings()));
        chain = new DnsRebindingFilter(context, policy, serverSpec.getNamespace(), cardPath, chain);

        String address = serverSpec.getAddress() != null ? serverSpec.getAddress() : "localhost";
        initServer(address, serverSpec.getPort(), chain);
    }

    /** The misbound-resource warning this adapter logged at startup, or {@code null}. */
    String startupWarning() {
        return startupWarning.get();
    }

    /**
     * Wraps an authenticated card in the adapter-level {@code authorization} check, with the
     * same insufficient_scope challenge the MCP endpoint answers (the OAuth2 restlet in front
     * turns the denial into it). A request let through without a credential
     * ({@code authentication.required: false}, #1291) gets the authentication's challenge
     * instead: {@code card.authenticated: true} asks for a credential whatever the adapter's
     * {@code access}.
     */
    static Restlet authorizeCard(Context context, McpServerSpec serverSpec, Restlet card) {
        AuthorizationSpec requirement = AccessControl.effective(serverSpec, null);
        Set<String> stillRequired = requirement == null ? Set.of()
                : AccessControl.requiredScopes(AccessControl.declaredIn(serverSpec));
        return new Filter(context, card) {
            @Override
            protected int beforeHandle(Request request, Response response) {
                if (AccessControl.isAnonymous(request)) {
                    AccessControl.requireCredential(response);
                    return STOP;
                }
                return AccessControl.enforce(requirement, stillRequired, request, response)
                        ? CONTINUE : STOP;
            }
        };
    }

    /**
     * Build the server card when the spec declares one, else {@code null}. A card that cannot
     * be built fails the load. Its URL takes the forwarded headers of a peer that
     * {@code trust: forwarded} trusts only.
     */
    private ServerCardRestlet buildServerCardRestlet(Context context, McpServerSpec serverSpec,
            AgentIdentityResolver identityResolver) {
        if (serverSpec.getCard() == null) {
            return null;
        }
        Template card = ServerCardBuilder.build(serverSpec,
                getCapability().getSpec().getInfo(), ProtocolDispatcher.SERVED_PROTOCOL_VERSIONS,
                getCapability().getBindings());
        this.serverCard.set(card);
        boolean authenticated = ServerCardBuilder.isRestricted(serverSpec);
        return new ServerCardRestlet(context, card, authenticated,
                credentialsHeader(serverSpec.getAuthentication()),
                request -> trustsForwardedHeaders(identityResolver, request));
    }

    /**
     * Whether {@code request} comes from a peer whose forwarded headers are trusted: only in
     * {@code forwarded} mode, from a peer inside {@code trustedNetworks}.
     */
    static boolean trustsForwardedHeaders(AgentIdentityResolver identityResolver,
            Request request) {
        return identityResolver.isForwarded() && identityResolver.isTrustedPeer(
                request.getClientInfo() != null ? request.getClientInfo().getAddress() : null);
    }

    /**
     * The request header a client authenticates with, which a browser must be allowed to send in
     * an authenticated card's CORS preflight, or {@code null} when credentials go in the query.
     */
    static String credentialsHeader(AuthenticationSpec authentication) {
        if (authentication == null || authentication.getType() == null) {
            return null;
        }
        if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
            return apiKey.isQueryPlacement() ? null : apiKey.getKey();
        }
        return "Authorization";
    }

    /** The server card, or {@code null} when the adapter publishes none. */
    public Template getServerCard() {
        return serverCard.get();
    }

    @Override
    protected Restlet createOAuth2Restlet(OAuth2AuthenticationSpec oauth2, Restlet next) {
        McpOAuth2Restlet restlet = new McpOAuth2Restlet(oauth2, next);
        this.oauth2Restlet.set(restlet);
        String warning = McpResourceIdentifier.warning(getMcpServerSpec());
        this.startupWarning.set(warning);
        if (warning != null) {
            LOGGER.log(Level.WARNING, warning);
        }
        return restlet;
    }

    /**
     * The Protected Resource Metadata path (RFC 9728) sits under {@code /.well-known/}, outside
     * any prefix this adapter is mounted under, so a shared listener must route it here.
     */
    @Override
    public List<String> getWellKnownPaths() {
        McpOAuth2Restlet restlet = oauth2Restlet.get();
        return restlet != null ? List.of(restlet.getMetadataPath()) : List.of();
    }

    /**
     * Initialize the stdio transport (stdin/stdout JSON-RPC).
     */
    private void initStdioTransport() {
        // stdio has no authentication chain: refuse awsSigV4 and mtls here, as buildServerChain
        // does
        refuseConsumedOnlyAuthentication();
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(this);
        Context context = new Context();
        context.getAttributes().put("dispatcher", dispatcher);
        org.restlet.ext.mcp.McpServerAdapter server =
                RestletMcpServer.create(this, dispatcher, context);
        // The HTTP chain's limit on requests in progress is not in front of stdio, so the same
        // limit bounds the calls Restlet's connector runs at once
        server.setMaxConcurrentCalls(maxRequestsInProgress());
        this.restletServer.set(server);
    }

    /**
     * Makes the stdio transport read and write these streams rather than stdin and stdout, for
     * the tests. Call it before {@link #start()}.
     */
    public void useStdioStreams(java.io.InputStream input, java.io.OutputStream output) {
        stdioStreams.set(new Streams(input, output));
    }

    /**
     * Build an MCP Tool from a tool spec. Converts input parameters to a JSON Schema map for the
     * tool's inputSchema.
     */
    private McpSchema.Tool buildMcpTool(McpServerToolSpec toolSpec) {
        // The same input parameters as tools/call: tool-level, else the aggregate flow's
        List<InputParameterSpec> inputParams = toolHandler.getInputParameters(toolSpec.getName());

        Map<String, Object> inputSchema = McpToolInputSchema.forParameters(inputParams);

        // Build ToolAnnotations from spec hints and label
        McpSchema.ToolAnnotations annotations = buildToolAnnotations(toolSpec);

        // Advertise the output contract (if any) as the MCP outputSchema
        McpToolOutputSchema.Contract contract = toolHandler.getOutputContract(toolSpec.getName());

        return McpSchema.Tool.builder(toolSpec.getName(), inputSchema)
                .description(toolSpec.getDescription())
                .outputSchema(contract != null ? contract.schema() : null)
                .annotations(annotations).meta(McpAppsMetadata.toolMeta(toolSpec.getUi()))
                .build();
    }

    /**
     * Build MCP ToolAnnotations from the tool's resolved hints and label. Each hint comes from the
     * tool (already merged over its flow's semantics for a {@code ref}), else from the server's
     * default {@code hints}. Returns null if neither hints nor label are present.
     */
    McpSchema.ToolAnnotations buildToolAnnotations(McpServerToolSpec toolSpec) {
        McpToolHintsSpec hints = getMcpServerSpec().resolveToolHints(toolSpec);
        String title = toolSpec.getTitle();

        if (hints == null && title == null) {
            return null;
        }

        return new McpSchema.ToolAnnotations(title,
                hints != null ? hints.getReadOnly() : null,
                hints != null ? hints.getDestructive() : null,
                hints != null ? hints.getIdempotent() : null,
                hints != null ? hints.getOpenWorld() : null, null);
    }

    /** The task service, or {@code null} when the capability runs under {@code none}. */
    public McpTaskService getTaskService() {
        return taskService;
    }

    /**
     * Starts again the unfinished tasks of this adapter's tools that the durable store kept, such
     * as those of the {@code local} mode after a restart. A task belongs to this adapter when its
     * entry names the adapter's namespace; one whose tool no longer exists fails when called. On
     * a store several replicas share, a task another replica runs is left to it.
     *
     * @return the number of tasks started again
     */
    public int resumeTasks() {
        if (taskService == null) {
            return 0;
        }
        return taskService.resume(taskWork());
    }

    /**
     * The tool call of a task of this adapter, from the task's entry and recorded arguments, or
     * {@code null} for an entry of another adapter: what a resumed or answered task runs.
     */
    public BiFunction<String, JsonNode, Callable<JsonNode>> taskWork() {
        String prefix = "mcp:" + getMcpServerSpec().getNamespace() + "/";
        return (entry, arguments) -> {
            if (!entry.startsWith(prefix)) {
                return null;
            }
            String toolName = entry.substring(prefix.length());
            @SuppressWarnings("unchecked")
            Map<String, Object> callArguments = arguments == null || !arguments.isObject()
                    ? new HashMap<>() : JSON.convertValue(arguments, Map.class);
            // The caller's claims are not recorded with the task (#998). A tasks/update answer
            // runs it with the claims of the request that answered, validated by the transport;
            // a task resumed at startup has none, so a template that reads {{auth.claims...}}
            // fails as a missing claim rather than run without them, until #1115 restores them.
            Map<String, Object> caller = CallerClaims.current();
            boolean anonymous = CallerClaims.isAnonymous();
            return () -> CallerClaims.runAs(caller, anonymous,
                    () -> ToolsCallHandler.callTool(this, toolName, callArguments));
        };
    }

    /**
     * Refuse a tool advertised to clients as read-only, by its own {@code hints}, its flow's
     * semantics or the exposes block's default {@code hints}, that reaches a SQL procedure
     * declared {@code readOnly: false}: a client would call it without asking, and it writes.
     */
    static void checkReadOnlyHint(Capability capability, McpServerSpec serverSpec,
            McpServerToolSpec toolSpec) {
        McpToolHintsSpec hints = serverSpec.resolveToolHints(toolSpec);
        if (hints == null || !Boolean.TRUE.equals(hints.getReadOnly())) {
            return;
        }
        String write = SqlWriteExposure.writeReached(capability, toolSpec.getRef(),
                toolSpec.getCall(), toolSpec.getSteps());
        if (write != null) {
            throw new IllegalArgumentException("MCP tool '" + toolSpec.getName()
                    + "' of namespace '" + serverSpec.getNamespace() + "' resolves"
                    + " hints.readOnly: true, declared or inherited from the exposes block, but"
                    + " reaches the SQL write procedure '" + write + "'; declare"
                    + " hints.readOnly: false on the tool");
        }
    }

    /**
     * Whether the tool's flow may ask its caller for input: it has an {@code elicit},
     * {@code sample} or {@code roots} step, or calls a flow that may, at any depth.
     */
    public boolean mayElicit(String toolName) {
        return !elicitationModes(toolName).isEmpty();
    }

    /**
     * What the tool's flow may ask its caller for: the elicitation modes {@code form} and
     * {@code url}, {@code sampling} and {@code roots}; empty when it cannot ask.
     */
    public java.util.Set<String> elicitationModes(String toolName) {
        McpServerToolSpec toolSpec = getMcpServerSpec().getTools().get(toolName);
        return toolSpec == null ? java.util.Set.of()
                : Elicitation.modes(getCapability(), toolSpec.getRef(), toolSpec.getCall(),
                        toolSpec.getSteps());
    }

    /**
     * Whether the resource that serves {@code uri} may ask its caller for input: the first one
     * whose URI, or URI template, matches it, as {@code resources/read} picks it: a static
     * resource also serves the files under its URI ({@link ResourceHandler#matchesStatic}).
     */
    public boolean resourceMayElicit(String uri) {
        return !resourceElicitationModes(uri).isEmpty();
    }

    /**
     * The elicitation modes the resource that serves {@code uri} may ask its caller in, picked
     * as {@link #resourceMayElicit} picks it; empty when it cannot ask.
     */
    public java.util.Set<String> resourceElicitationModes(String uri) {
        for (McpServerResourceSpec resource : getMcpServerSpec().getResources().values()) {
            if (resource.isStatic()) {
                if (ResourceHandler.matchesStatic(resource.getUri(), uri)) {
                    return java.util.Set.of();
                }
            } else if (ResourceHandler.matchTemplate(resource.getUri(), uri) != null) {
                return Elicitation.modes(getCapability(), resource.getRef(),
                        resource.getCall(), resource.getSteps());
            }
        }
        return java.util.Set.of();
    }

    /**
     * The elicitation modes the steps of the prompt named {@code name} may ask its caller in
     * (#1307); empty when it cannot ask, as for a prompt without steps.
     */
    public java.util.Set<String> promptElicitationModes(String name) {
        io.ikanos.spec.exposes.mcp.McpServerPromptSpec prompt = promptHandler.find(name);
        return prompt == null ? java.util.Set.of()
                : Elicitation.modes(getCapability(), null, null, prompt.getSteps());
    }

    /**
     * Whether the tool's flow declares {@code semantics.interaction.mode: task}. Only a tool that
     * references a flow with {@code ref:} can: inline steps carry no flow contract.
     */
    public boolean isTaskTool(String toolName) {
        McpServerToolSpec toolSpec = getMcpServerSpec().getTools().get(toolName);
        if (toolSpec == null || toolSpec.getRef() == null) {
            return false;
        }
        AggregateFlow flow = getCapability().lookupFlow(toolSpec.getRef());
        return flow != null && flow.getSemantics() != null
                && flow.getSemantics().getInteraction() != null
                && flow.getSemantics().getInteraction().isTask();
    }

    /** Seals and opens the {@code requestState} of multi round-trip requests. */
    public McpRequestState getRequestState() {
        return requestState;
    }

    /**
     * The {@code semantics.interaction.expectedDurationMs} of the tool's flow, or {@code null}
     * when it declares none.
     */
    public Long expectedDurationMs(String toolName) {
        McpServerToolSpec toolSpec = getMcpServerSpec().getTools().get(toolName);
        if (toolSpec == null || toolSpec.getRef() == null) {
            return null;
        }
        AggregateFlow flow = getCapability().lookupFlow(toolSpec.getRef());
        return flow != null && flow.getSemantics() != null
                && flow.getSemantics().getInteraction() != null
                        ? flow.getSemantics().getInteraction().getExpectedDurationMs()
                        : null;
    }

    /** Sets the task notifications Restlet's MCP adapter serves, as it is built. */
    void setTaskNotifications(McpTaskNotifications notifications) {
        taskNotifications.set(notifications);
    }

    /** The task notifications, or {@code null} when the adapter serves no tasks; for the tests. */
    McpTaskNotifications getTaskNotifications() {
        return taskNotifications.get();
    }

    /** Whether tasks can be served: a durable mode and at least one task tool. */
    public boolean servesTasks() {
        return taskService != null
                && getMcpServerSpec().getTools().keySet().stream().anyMatch(this::isTaskTool);
    }

    public McpServerSpec getMcpServerSpec() {
        return (McpServerSpec) getSpec();
    }

    public ToolHandler getToolHandler() {
        return toolHandler;
    }

    /**
     * @return the download side of the MCP files extension, or {@code null} when the exposes
     *         block declares no {@code files}
     */
    public McpFileDownloads getFileDownloads() {
        return fileDownloads;
    }

    /**
     * @return the out-of-band upload side of the MCP files extension, or {@code null} when no
     *         exposed tool takes files out of band: none whose flow declares {@code upload}, and
     *         none that takes a file on an adapter that hosts uploads (or the block declares no
     *         {@code files})
     */
    public McpFileUploads getFileUploads() {
        return fileUploads;
    }

    /**
     * The requirement a direct {@link ToolHandler#handleToolCall} of a tool must meet, for an
     * application that embeds the engine and checks it itself with
     * {@link AccessControl#check(AuthorizationSpec, Map)} (#1126): the tool's {@code authorization},
     * else the adapter's, as {@code tools/call} over HTTP. The tool is found by the name
     * {@code handleToolCall} receives, which is not always its key in {@code tools}: a tool with a
     * {@code ref} and no {@code name} takes its flow's name. An unknown tool gets the adapter's
     * requirement. {@link ProtocolDispatcher} finds a {@code tools/call}'s requirement through
     * this method too, so the HTTP check and the embedded check always pick the same tool.
     *
     * @return the requirement, or {@code null} when nothing is required
     */
    public AuthorizationSpec requirementFor(String toolName) {
        return AccessControl.effective(getMcpServerSpec(), toolHandler.toolSpec(toolName));
    }

    /**
     * The URIs of the resources the declared {@code content} of a tool embeds, filled from the
     * declared arguments ({@link ToolHandler#embeddedUris}), for the requirements of a
     * {@code tools/call} ({@link ProtocolDispatcher#requirementsFor}).
     */
    List<String> embeddedToolUris(String toolName, Map<String, Object> arguments) {
        return toolHandler.embeddedUris(toolName, arguments);
    }

    /**
     * The requirement a {@code resources/read} of {@code uri} must meet: the {@code authorization}
     * of the resource that serves it, as {@link ResourceHandler#find} picks it, else the adapter's.
     * A {@code skill://} URI that the skills serve ({@link #servesSkill}) answers to the adapter's,
     * even when a resource template also matches it ({@code {scheme}://{name}}), since that
     * resource never serves it.
     *
     * @return the requirement, or {@code null} when nothing is required
     */
    public AuthorizationSpec resourceRequirementFor(String uri) {
        return AccessControl.effectiveForResource(getMcpServerSpec(),
                resourceHandler != null && !servesSkill(uri) ? resourceHandler.find(uri) : null);
    }

    /**
     * Whether a read of {@code uri} is served by the skills rather than by a declared resource:
     * {@code skill://} URIs are reserved for skills (SEP-2640) whenever the adapter has any.
     */
    public boolean servesSkill(String uri) {
        return SkillHandler.isSkillUri(uri) && skillHandler != null && !skillHandler.isEmpty();
    }

    /**
     * The requirement a {@code prompts/get} of {@code name} must meet: the prompt's
     * {@code authorization}, else the adapter's.
     *
     * @return the requirement, or {@code null} when nothing is required
     */
    public AuthorizationSpec promptRequirementFor(String name) {
        return AccessControl.effectiveForPrompt(getMcpServerSpec(),
                promptHandler != null ? promptHandler.find(name) : null);
    }

    public ResourceHandler getResourceHandler() {
        return resourceHandler;
    }

    public PromptHandler getPromptHandler() {
        return promptHandler;
    }

    /**
     * A prompt that calls a consumed MCP prompt and declares no argument takes that prompt's
     * arguments, so that {@code prompts/list} advertises them and {@code prompts/get} passes them
     * on. Done before the server lists its prompts; an unknown {@code call} is left to the load
     * checks ({@code ConsumedReferenceValidator}).
     */
    static void inheritConsumedPromptArguments(Capability capability, McpServerSpec serverSpec) {
        if (capability == null || capability.getSpec() == null
                || capability.getSpec().getCapability() == null) {
            return;
        }
        for (McpServerPromptSpec prompt : serverSpec.getPrompts().values()) {
            io.ikanos.validation.QualifiedName target = prompt == null || prompt.getCall() == null
                    || !prompt.getArguments().isEmpty() ? null
                    : io.ikanos.validation.QualifiedName.parse(prompt.getCall());
            if (target == null) {
                continue;
            }
            for (io.ikanos.spec.consumes.ClientSpec consumed
                    : capability.getSpec().getCapability().getConsumes()) {
                if (consumed instanceof io.ikanos.spec.consumes.mcp.McpClientSpec mcp
                        && target.namespace().equals(mcp.getNamespace())
                        && mcp.getPrompts().containsKey(target.name())) {
                    prompt.setArguments(mcp.getPrompts().get(target.name()).getArguments());
                }
            }
        }
    }

    /**
     * Refuse to load a prompt, or a tool's declared {@code content} (#1214), that embeds, by a
     * literal URI, a resource whose steps may ask for input: every {@code prompts/get} of the
     * prompt would fail (#1307), and every call of the tool would return an error result. A URI
     * with a placeholder is only known at render time, where {@link #readEmbeddedResource}
     * refuses it.
     */
    void requireEmbeddedResourcesThatDoNotAsk(McpServerSpec serverSpec) {
        for (McpServerToolSpec tool : serverSpec.getTools().values()) {
            if (tool == null) {
                continue;
            }
            for (McpToolContentSpec item : tool.getContent()) {
                if (item != null && literalUriMayAsk(item.getResource())) {
                    throw new IllegalStateException("MCP tool '" + tool.getName()
                            + "' embeds resource '" + item.getResource() + "', which may ask"
                            + " for input: a tool result cannot ask for it");
                }
            }
        }
        for (McpServerPromptSpec prompt : serverSpec.getPrompts().values()) {
            if (prompt == null) {
                continue;
            }
            for (McpPromptMessageSpec message : prompt.getTemplate()) {
                String uri = message.getResource();
                if (literalUriMayAsk(uri)) {
                    throw new IllegalStateException("MCP prompt '" + prompt.getName()
                            + "' embeds resource '" + uri + "', which may ask for input:"
                            + " the questions of a resource belong to a read of that resource,"
                            + " which the rounds of a prompts/get do not carry");
                }
            }
        }
    }

    /** Whether {@code uri} is a literal URI (no placeholder) of a resource that may ask. */
    private boolean literalUriMayAsk(String uri) {
        return uri != null && !uri.contains("{{") && !SkillHandler.isSkillUri(uri)
                && resourceMayElicit(uri);
    }

    /**
     * Read a resource a prompt message or a tool's declared {@code content} embeds: a
     * {@code skill://} file from the skills snapshot when this adapter publishes skills,
     * otherwise a declared resource, as {@code resources/read} does. A resource whose steps may
     * ask for input is refused: its questions belong to a read of that resource, which neither
     * the rounds of a {@code prompts/get} nor a tool result built after the tool ran carry
     * (#1307).
     *
     * <p>The caller must also meet the resource's own {@code authorization} (else the adapter's,
     * which a {@code skill://} file answers to), as for a {@code resources/read} of the URI. This
     * check applies the whole rule to every URI read, against the validated claims of the request
     * being dispatched and whether it carried a credential, so it covers a URI a prompt step or a
     * tool's output produced as well as one the HTTP transport checked before the prompt ran
     * ({@link ProtocolDispatcher#requirementsFor}), which only refuses it sooner, with the
     * challenge. It does not apply over stdio, which carries no token.</p>
     *
     * @throws EmbeddedResourceDeniedException when the caller may not read the resource
     */
    List<ResourceHandler.ResourceContent> readEmbeddedResource(String uri) throws Exception {
        // Before the skills: a skill:// file answers to the adapter's requirement
        requireReadableByCaller(uri);
        if (SkillHandler.isSkillUri(uri) && skillHandler != null && !skillHandler.isEmpty()) {
            return List.of(skillHandler.read(uri));
        }
        if (resourceMayElicit(uri)) {
            throw new IllegalStateException("Resource '" + uri
                    + "' may ask for input, which a prompt or tool result that embeds it"
                    + " cannot do");
        }
        return resourceHandler.read(uri);
    }

    /**
     * Refuses to read {@code uri} for a caller that a {@code resources/read} of it would refuse
     * ({@link #resourceRequirementFor}), whether or not the transport checked the URI before:
     * a request without a credential ({@link CallerClaims#isAnonymous}) reads only a resource
     * with {@code access: anonymous}, as {@link ProtocolDispatcher#allowsAnonymous} lets it, and
     * a caller with one must meet the scopes and claims the resource asks for. Nothing is checked
     * over stdio.
     */
    private void requireReadableByCaller(String uri) {
        if (getMcpServerSpec().isStdio()) {
            return;
        }
        AuthorizationSpec requirement = resourceRequirementFor(uri);
        if (CallerClaims.isAnonymous()) {
            if (requirement == null || !requirement.isAnonymous()) {
                throw new EmbeddedResourceDeniedException(uri);
            }
            return;
        }
        if (requirement == null || !requirement.requiresClaims()) {
            return;
        }
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        if (AccessControl.check(requirement, claims) != null) {
            throw new EmbeddedResourceDeniedException(uri);
        }
    }

    public SkillHandler getSkillHandler() {
        return skillHandler;
    }

    /**
     * The {@code SKILL.md} of the consumed MCP skill that {@code skill}'s {@code call} names, as
     * the upstream serves it, fetched as a step's {@code call} fetches it, with the caller's
     * validated claims for the credential templates.
     *
     * @throws ResourceNotFoundException when the upstream has no such skill
     */
    String readConsumedSkill(McpServerSkillSpec skill) {
        OperationStepExecutor reads = skillReads.updateAndGet(made -> made != null ? made
                : new OperationStepExecutor(getCapability(), getMcpServerSpec().getNamespace()));
        String uri = SkillHandler.SCHEME + skill.getName() + "/" + SkillHandler.SKILL_FILE;
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, CallerClaims.current());
        ConsumedResult found;
        try {
            found = reads.execute(new ServerCallSpec(skill.getCall()), null,
                    parameters, "Skill '" + skill.getName() + "'");
        } catch (McpClientException e) {
            if (StepOutcomes.NOT_FOUND.equals(e.stepOutcome())) {
                throw new ResourceNotFoundException(uri, e.getMessage());
            }
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        if (!(found instanceof McpReadResult read)
                || !read.isSkill()) {
            throw new IllegalArgumentException("Skill '" + skill.getName() + "' calls "
                    + skill.getCall() + ", which is not a consumed MCP skill");
        }
        return read.markdown();
    }

    /**
     * The variable of the URI template of the consumed MCP resource that {@code template} reads,
     * which its own variable {@code variable} fills, or {@code null} when it reads none, or none
     * of a URI template, or that variable fills none.
     */
    public String consumedTemplateVariable(McpServerResourceSpec template, String variable) {
        io.ikanos.spec.consumes.mcp.McpClientResourceSpec read =
                reExposedItems.consumedResource(template);
        return read == null || !read.isTemplate() || !template.isTemplate() ? null
                : ReExposedItems.consumedVariable(template, read, variable);
    }

    /**
     * The {@code context.arguments} of the forwarded completion of the variable {@code target}
     * of the consumed URI template {@code template} reads: every other variable of it, by its
     * upstream name, valued as a read of {@code template} would value it. A variable its own URI
     * fills has the value {@code given} holds for it, when it holds one; a variable its
     * {@code with} fills, from the caller's claims, a constant or another variable, has the
     * value that {@code with} renders, the caller unable to give another, so the upstream is
     * asked within the same scope as a read.
     *
     * @param given the values the client gave, by the names of {@code template}'s own variables
     * @return the context, or {@code null} when a variable that {@code with} fills renders to
     *         nothing: the completion is then not asked for
     */
    public Map<String, String> consumedTemplateContext(McpServerResourceSpec template,
            String target, Map<String, String> given) {
        io.ikanos.spec.consumes.mcp.McpClientResourceSpec read =
                reExposedItems.consumedResource(template);
        if (read == null || !read.isTemplate() || !template.isTemplate()) {
            return new HashMap<>();
        }
        return ReExposedItems.consumedContext(template, read, target, given,
                CallerClaims.current(), getMcpServerSpec().getNamespace());
    }

    /**
     * The arguments the consumed MCP prompt {@code prompt} calls declares, or {@code null} when
     * it calls none.
     */
    public Set<String> consumedPromptArguments(McpServerPromptSpec prompt) {
        io.ikanos.spec.consumes.mcp.McpClientPromptSpec consumed =
                reExposedItems.consumedPrompt(prompt);
        return consumed == null ? null : Set.copyOf(consumed.getArguments().keySet());
    }

    /** @return what this adapter re-exposes of the consumed MCP servers */
    ReExposedItems getReExposedItems() {
        return reExposedItems;
    }

    /**
     * @return whether this adapter serves {@code completion/complete}: a prompt argument or a
     *         resource template declares completions, or a prompt or resource template that
     *         re-exposes a consumed one asks the upstream for them
     */
    public boolean servesCompletions() {
        return io.ikanos.engine.exposes.mcp.handler.CompletionCompleteHandler
                .servesCompletions(getMcpServerSpec()) || reExposedItems.forwardsCompletions();
    }

    /** @return whether the subscribers of a resource get the updates of a consumed one */
    public boolean relaysResourceUpdates() {
        return !reExposedItems.relayedUris().isEmpty();
    }

    /**
     * @param feature {@code tools}, {@code resources} or {@code prompts}
     * @return whether this adapter relays the list changes of a consumed MCP server for that list
     */
    public boolean relaysListChanges(String feature) {
        return switch (feature) {
            case "tools" -> reExposedItems.relaysTools(null);
            case "resources" -> reExposedItems.relaysResources(null);
            case "prompts" -> reExposedItems.relaysPrompts(null);
            default -> false;
        };
    }

    /**
     * Relays a change of a consumed MCP server to the clients of this adapter, on their
     * {@code subscriptions/listen} streams: an update of a subscribed consumed resource to the
     * subscribers of the resources that read it, a list change to the streams that listen for the
     * changes of that list when this adapter re-exposes an item of it. Never blocks.
     */
    public void relayUpstreamChange(UpstreamChange change) {
        org.restlet.ext.mcp.McpServerAdapter server = restletServer.get();
        if (server == null || change == null) {
            return;
        }
        McpChangeBroadcaster changes = server.getChanges();
        String namespace = change.namespace();
        switch (change.kind()) {
            case RESOURCE_UPDATED -> reExposedItems.updatedUris(change).forEach(uri ->
                    changes.broadcast(new ServerChange.ResourceUpdated(uri)));
            case TOOLS_LIST_CHANGED -> {
                if (reExposedItems.relaysTools(namespace)) {
                    changes.broadcast(new ServerChange.ToolsListChanged());
                }
            }
            case RESOURCES_LIST_CHANGED -> {
                if (reExposedItems.relaysResources(namespace)) {
                    changes.broadcast(new ServerChange.ResourcesListChanged());
                }
            }
            case PROMPTS_LIST_CHANGED -> {
                if (reExposedItems.relaysPrompts(namespace)) {
                    changes.broadcast(new ServerChange.PromptsListChanged());
                }
            }
        }
    }

    public List<McpSchema.Tool> getTools() {
        return tools;
    }

    /** @return the declared inputs of the tool, its own or its flow's, or an empty list */
    public List<InputParameterSpec> getToolInputParameters(String toolName) {
        return toolHandler.getInputParameters(toolName);
    }

    /**
     * The declared tags of each tool, by tool name. A tool without tags maps to an empty list.
     *
     * @return the tags by tool name
     */
    public Map<String, List<String>> getToolTags() {
        return toolTags;
    }

    /**
     * @return whether the tool takes a file ({@code type: file}): it is listed only to a client
     *         that declares the files extension
     */
    public boolean takesFiles(String toolName) {
        return fileTools.contains(toolName);
    }

    /**
     * @return the largest total decoded size of the inline files of one {@code tools/call}, as
     *         {@code server/discover} advertises it, or {@code 0} without a {@code files} block
     */
    public long getMaxInlineBytes() {
        return maxInlineBytes;
    }

    /** @return this endpoint's tool search: its modes, meta-tools, pinned tools and index */
    public ToolSearchCatalog getToolSearchCatalog() {
        return toolSearchCatalog;
    }

    public Map<String, String> getToolLabels() {
        return toolLabels;
    }

    /** @return whether Restlet's MCP server is started */
    boolean isRestletServerStarted() {
        org.restlet.ext.mcp.McpServerAdapter server = restletServer.get();
        return server.isStarted();
    }

    @Override
    public void start() throws Exception {
        // Before Restlet's server starts and builds its tools feature with the SDK's validator
        McpSchemaValidation.install();
        if (fileUploads != null) {
            fileUploads.start();
        }
        // Unfinished tasks kept by a durable store run again before new calls are served.
        int resumed = resumeTasks();
        if (resumed > 0) {
            Context.getCurrentLogger().log(Level.INFO, "Resumed " + resumed + " MCP task(s)"
                    + " (namespace: " + getMcpServerSpec().getNamespace() + ")");
        }
        // On a store several replicas share, the tasks of a replica that stopped are taken over
        // once their lease expires.
        if (taskService != null) {
            taskService.takeOverPeriodically(taskWork());
        }
        if (getMcpServerSpec().isStdio()) {
            org.restlet.ext.mcp.McpServerAdapter server = restletServer.get();
            Streams streams = stdioStreams.get();
            server.start();
            stdioServer.set(RestletMcpServer.serveStdio(server,
                    streams != null ? streams.input() : System.in,
                    streams != null ? streams.output() : System.out, taskNotifications.get(),
                    () -> stdioEnded.complete(null)));
            System.err.println("MCP Server started on stdio" + " (namespace: "
                    + getMcpServerSpec().getNamespace() + ")");
            Context.getCurrentLogger().log(Level.INFO, "MCP Server started on stdio"
                    + " (namespace: " + getMcpServerSpec().getNamespace() + ")");
        } else {
            org.restlet.ext.mcp.McpServerAdapter server = restletServer.get();
            // Started here too: on a shared listener super.start() leaves the chain alone.
            server.start();
            try {
                super.start();
            } catch (Exception | Error e) {
                // Don't leave Restlet's adapter started, with its executors, when the listener
                // can't start (e.g. its port is bound).
                try {
                    server.stop();
                } catch (Exception stopFailure) {
                    e.addSuppressed(stopFailure);
                }
                throw e;
            }
            System.out.println("MCP Server started on " + getMcpServerSpec().getAddress() + ":"
                    + getMcpServerSpec().getPort() + " (namespace: "
                    + getMcpServerSpec().getNamespace() + ")");
            Context.getCurrentLogger().log(Level.INFO,
                    "MCP Server started on " + getMcpServerSpec().getAddress() + ":"
                            + getMcpServerSpec().getPort() + " (namespace: "
                            + getMcpServerSpec().getNamespace() + ")");
        }
    }

    @Override
    public void stop() throws Exception {
        // First, while the upstream clients and the store are still open: running tasks finish
        // their action in flight and stop, unfinished, for the next process to resume.
        if (taskService != null) {
            int cutShort = taskService.drain(DRAIN_TIMEOUT);
            if (cutShort > 0) {
                Context.getCurrentLogger().log(Level.WARNING, cutShort + " MCP task(s) still "
                        + "running after " + DRAIN_TIMEOUT.toSeconds() + " s; the next start "
                        + "resumes them (namespace: " + getMcpServerSpec().getNamespace() + ")");
            }
        }
        // Then, while the transport is still open: each subscriptions/listen stream answers its
        // request, the graceful end a client tells apart from a dropped stream.
        McpTaskNotifications notifications = taskNotifications.get();
        if (notifications != null) {
            notifications.endAll(SUBSCRIPTIONS_CLOSE_TIMEOUT);
        }
        if (fileUploads != null) {
            fileUploads.stop();
        }
        if (fileDownloads != null) {
            fileDownloads.dropLinksOf(getMcpServerSpec().getNamespace());
        }
        if (getMcpServerSpec().isStdio()) {
            org.restlet.Server connector = stdioServer.getAndSet(null);
            if (connector != null) {
                try {
                    // A read of the real stdin may not be released by closing it, and Restlet
                    // then joins its reader for 30 s: wait no longer than the default handler did
                    stopWithin(() -> {
                        connector.stop();
                        return null;
                    }, java.time.Duration.ofSeconds(5), "MCP stdio connector");
                } catch (Exception e) {
                    // A read of the real stdin may not be released by closing it: the connector
                    // reports it after its timeout, and the adapter stops all the same
                    Context.getCurrentLogger().log(Level.WARNING,
                            "MCP stdio connector did not stop cleanly: " + e.getMessage());
                } finally {
                    restletServer.get().stop();
                }
                Context.getCurrentLogger().log(Level.INFO, "MCP Server stopped on stdio");
            }
        } else {
            org.restlet.ext.mcp.McpServerAdapter server = restletServer.get();
            try {
                super.stop();
            } finally {
                if (server != null) {
                    // Restlet waits for running calls up to its request timeout, a day: give up
                    // waiting after the drain timeout
                    stopWithin(() -> {
                        server.stop();
                        return null;
                    }, DRAIN_TIMEOUT, "Restlet MCP server");
                }
            }
            Context.getCurrentLogger().log(Level.INFO, "MCP Server stopped on "
                    + getMcpServerSpec().getAddress() + ":" + getMcpServerSpec().getPort());
        }
    }

    /**
     * Completed when the stdio transport has ended, its input closed and the requests it read
     * answered: MCP 2026-07-28 asks a stdio server to exit promptly then. Never completed on HTTP.
     *
     * @return the end of the stdio transport
     */
    public java.util.concurrent.CompletableFuture<Void> stdioEnded() {
        return stdioEnded;
    }

    /**
     * Runs a stop that may block, on a virtual thread, and waits for it at most {@code timeout}:
     * past it the stop goes on in the background and a warning says so, so a call that ignores
     * interruption can't hold the process's shutdown.
     *
     * @param stop the stop
     * @param timeout how long to wait for it
     * @param what what is stopped, for the warning
     * @return whether the stop ended within {@code timeout}
     * @throws Exception what the stop threw, when it ended within {@code timeout}
     */
    static boolean stopWithin(java.util.concurrent.Callable<?> stop, java.time.Duration timeout,
            String what) throws Exception {
        java.util.concurrent.CompletableFuture<Void> done =
                new java.util.concurrent.CompletableFuture<>();
        Thread.ofVirtual().name("mcp-stop").start(() -> {
            try {
                stop.call();
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        try {
            done.get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (java.util.concurrent.TimeoutException e) {
            Context.getCurrentLogger().log(Level.WARNING, what + " still stopping after "
                    + timeout.toMillis() + " ms; no longer waiting for it");
            return false;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw (Error) e.getCause();
        }
    }

}
