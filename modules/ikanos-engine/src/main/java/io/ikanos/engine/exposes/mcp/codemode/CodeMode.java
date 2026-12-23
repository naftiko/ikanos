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

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.ErrorReference;
import io.ikanos.engine.exposes.mcp.McpToolJson;
import io.ikanos.engine.exposes.mcp.files.UploadClaims;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchIndexFactory;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.engine.exposes.mcp.search.ToolSearchQuery;
import io.ikanos.engine.exposes.mcp.search.ToolSearchUnavailableException;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.JsonPathLimits;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolCodeModeSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.ikanos.spec.exposes.mcp.McpToolSearchSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.SubmittedFlow;
import io.ikanos.validation.SubmittedFlowValidator;
import io.modelcontextprotocol.spec.McpSchema;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Code mode on one MCP endpoint: the {@code search-tools}, {@code get-schema} and
 * {@code run-flow} meta-tools, over the tools of the endpoint a flow may call.
 *
 * <p>An agent finds tools with {@code search-tools}, reads their schemas with
 * {@code get-schema}, then submits a short flow to {@code run-flow}. The flow is validated as
 * untrusted input ({@link SubmittedFlowValidator}) against the tools this caller may call, and
 * runs over them as the caller ({@link SubmittedFlowRunner}): only its mapped result comes
 * back. A flow that calls a tool needing approval, or moves data from a source tool to a sink
 * tool, is shown to the caller first, in one {@code input_required} round, before any tool
 * runs; the {@code requestState} of that round is bound to the caller and the flow, expires,
 * and runs the flow once.</p>
 *
 * <p>This class holds no transport: the {@code tools/call} handler routes the meta-tools here
 * and turns an {@link Answer} into its response.</p>
 */
public final class CodeMode {

    private static final Logger LOGGER = LoggerFactory.getLogger(CodeMode.class);
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The most tools one {@code get-schema} call describes. */
    static final int MAX_SCHEMA_TOOLS = 10;

    /** The {@code inputRequests} key of the approval question. */
    public static final String APPROVAL_KEY = "approve-flow";

    /** The longest parameterized flow a run span carries, in characters. */
    static final int MAX_SPAN_FLOW = 8192;

    /** How long one hourly window of {@code maxRunsPerHour} lasts. */
    static final long HOUR_MS = 3_600_000L;

    private final String namespace;
    private final McpCodeModeSpec spec;
    private final boolean codeOnly;
    private final CodeModeFlag flag;
    private final Map<String, Candidate> candidates;
    private final ToolSearchCatalog search;
    private final SubmittedFlowToolInvoker invoker;
    private final SecretScrubber scrubber;
    private final AuthorizationSpec requirement;
    private final Function<String, AuthorizationSpec> toolRequirement;
    private final List<McpSchema.Tool> metaTools;
    private final Clock clock;
    private final UploadClaims approvals;
    private final boolean embedded;
    private final Approver approver;
    private final JsonPathLimits jsonPathLimits;
    private final Map<String, Integer> inProgress = new ConcurrentHashMap<>();
    private final Map<String, long[]> hourly = new ConcurrentHashMap<>();

    /**
     * A tool a flow may call, before the caller's rights are checked.
     *
     * @param tool its MCP definition, as {@code tools/list} gives it
     * @param spec its declaration
     * @param hints its effective hints, or {@code null} when it has none
     */
    record Candidate(McpSchema.Tool tool, McpServerToolSpec spec, McpToolHintsSpec hints) {

        String dataFlow() {
            return McpToolCodeModeSpec.dataFlow(spec.getCodeMode());
        }

        boolean source() {
            String flow = dataFlow();
            return McpToolCodeModeSpec.DATA_FLOW_SOURCE.equals(flow)
                    || McpToolCodeModeSpec.DATA_FLOW_BOTH.equals(flow);
        }

        boolean sink() {
            String flow = dataFlow();
            return McpToolCodeModeSpec.DATA_FLOW_SINK.equals(flow)
                    || McpToolCodeModeSpec.DATA_FLOW_BOTH.equals(flow);
        }

        /**
         * Whether a call from a flow needs approval: always or never as the author says, else
         * when the tool is destructive or says nothing of it.
         */
        boolean needsApproval() {
            String approval = McpToolCodeModeSpec.approval(spec.getCodeMode());
            if (McpToolCodeModeSpec.APPROVAL_ALWAYS.equals(approval)) {
                return true;
            }
            if (McpToolCodeModeSpec.APPROVAL_NEVER.equals(approval)) {
                return false;
            }
            if (hints == null) {
                return true;
            }
            if (Boolean.TRUE.equals(hints.getReadOnly())) {
                return false;
            }
            return !Boolean.FALSE.equals(hints.getDestructive());
        }
    }

    /**
     * What the endpoint offers code mode, read once at load.
     *
     * @param namespace the endpoint's namespace
     * @param spec the endpoint's declaration
     * @param tools the endpoint's tool definitions, in authored order
     * @param toolSpec the declaration of a tool, by name
     * @param hints the effective hints of a tool
     * @param excluded the tools no flow may call whatever they declare: those that may ask their
     *        caller for input, run as a task, are app-only or take a file
     * @param toolRequirement the authorization a call of a tool requires, by name
     * @param invoker the front door the runner calls tools through
     * @param bindings the capability's resolved binds, which the scrubber removes from answers
     * @param searchProvider the installed tool search provider
     * @param jsonPathLimits the engine's limits of each JSONPath evaluation, which those of a
     *        submitted flow never pass: the capability's {@code management.jsonPath}
     */
    public record Endpoint(String namespace, McpServerSpec spec, List<McpSchema.Tool> tools,
            Function<String, McpServerToolSpec> toolSpec,
            Function<McpServerToolSpec, McpToolHintsSpec> hints, Predicate<String> excluded,
            Function<String, AuthorizationSpec> toolRequirement,
            SubmittedFlowToolInvoker invoker, Map<String, Object> bindings,
            java.util.Optional<ToolSearchIndexFactory> searchProvider,
            JsonPathLimits jsonPathLimits) {
    }

    /**
     * Approves a flow before any of its tools runs, in embedded use: the harness asks its user,
     * where a server asks the caller in an {@code input_required} round.
     */
    @FunctionalInterface
    public interface Approver {

        /**
         * @param request what the flow will do
         * @return whether the flow may run, once
         */
        boolean approve(ApprovalRequest request);
    }

    /**
     * A flow that needs approval, as the harness shows it to its user.
     *
     * @param flow the flow as the agent wrote it
     * @param inputs the inputs the agent gave it, which fill its templates: empty when none
     * @param flowHash the SHA-256 of its canonical form
     * @param reasons why it needs approval: tools that need it, and source-to-sink paths
     * @param tools the tools it may call
     * @param worstCaseToolCalls the most tool calls it may make
     */
    public record ApprovalRequest(String flow, Map<String, Object> inputs, String flowHash,
            List<String> reasons, List<String> tools, int worstCaseToolCalls) {
    }

    private CodeMode(Endpoint endpoint, CodeModeFlag flag, Clock clock, boolean embedded,
            Approver approver) {
        McpServerSpec server = endpoint.spec();
        this.embedded = embedded;
        this.approver = approver;
        this.namespace = endpoint.namespace();
        this.spec = server.getCodeMode();
        this.jsonPathLimits = jsonPathLimits(spec, endpoint.jsonPathLimits(), namespace);
        this.codeOnly = McpCodeModeSpec.MODE_CODE.equals(spec.modeOrDefault());
        this.flag = flag;
        this.clock = clock;
        this.approvals = new UploadClaims(clock);
        this.invoker = endpoint.invoker();
        this.scrubber = SecretScrubber.ofBindings(endpoint.bindings());
        this.toolRequirement = endpoint.toolRequirement();
        this.requirement = AuthorizationSpec.nearest(server.getAuthorization(),
                spec.getAuthorization());

        Set<String> metaNames = Set.of(spec.searchToolNameOrDefault(),
                spec.schemaToolNameOrDefault(), spec.runToolNameOrDefault());
        Map<String, Candidate> found = new LinkedHashMap<>();
        for (McpSchema.Tool tool : endpoint.tools()) {
            McpServerToolSpec toolSpec = endpoint.toolSpec().apply(tool.name());
            if (toolSpec == null || metaNames.contains(tool.name())
                    || !McpToolCodeModeSpec.callable(toolSpec.getCodeMode())
                    || endpoint.excluded().test(tool.name())) {
                continue;
            }
            found.put(tool.name(), new Candidate(tool, toolSpec,
                    endpoint.hints().apply(toolSpec)));
        }
        this.candidates = Map.copyOf(found);

        // Search reuses tool search over the callable tools only, every one searchable
        McpServerSpec searchSpec = new McpServerSpec();
        searchSpec.setNamespace(namespace);
        searchSpec.setDescription(server.getDescription());
        McpToolSearchSpec searchSettings = new McpToolSearchSpec();
        searchSettings.setDeferDestructive(true);
        searchSettings.setSearchToolName(spec.searchToolNameOrDefault());
        searchSettings.setCallToolName(spec.runToolNameOrDefault());
        searchSettings.setClientSelectable(false);
        searchSpec.setToolSearch(searchSettings);
        List<McpSchema.Tool> callable = new ArrayList<>();
        found.values().forEach(candidate -> callable.add(candidate.tool()));
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, List<String>> tags = new LinkedHashMap<>();
        found.values().forEach(candidate -> {
            if (candidate.spec().getTitle() != null) {
                labels.put(candidate.tool().name(), candidate.spec().getTitle());
            }
            tags.put(candidate.tool().name(), List.copyOf(candidate.spec().getTags()));
        });
        this.search = new ToolSearchCatalog(searchSpec, callable, labels, tags,
                endpoint.searchProvider());
        this.metaTools = List.of(searchTool(), schemaTool(), runTool(found.values()));
    }

    /**
     * Code mode for an endpoint, checked: {@code null} when the endpoint does not declare it
     * on.
     *
     * @throws IllegalArgumentException when code mode cannot be served safely: no flag on the
     *         control port, a control port without authentication, no tool search provider,
     *         stdio, no authentication on the endpoint, anonymous access to {@code run-flow},
     *         deferred tool search, or a meta-tool named like a tool
     */
    public static CodeMode of(Endpoint endpoint, CodeModeFlag flag) {
        return of(endpoint, flag, Clock.systemUTC());
    }

    static CodeMode of(Endpoint endpoint, CodeModeFlag flag, Clock clock) {
        McpServerSpec server = endpoint.spec();
        McpCodeModeSpec spec = server.getCodeMode();
        if (spec == null || !spec.isOn()) {
            return null;
        }
        String where = "codeMode on the mcp adapter '" + endpoint.namespace() + "'";
        if (!flag.isDeclared()) {
            throw new IllegalArgumentException(where + " needs the code mode flag: declare"
                    + " management.codeMode on the control port");
        }
        if (!flag.isControlAuthenticated()) {
            throw new IllegalArgumentException(where + " needs authentication on the control"
                    + " port, which turns code mode on and off");
        }
        if (endpoint.searchProvider().isEmpty()) {
            throw new IllegalArgumentException(where + " needs a tool search provider: add the"
                    + " ikanos-tool-search module to the classpath");
        }
        if (server.isStdio()) {
            throw new IllegalArgumentException(where + " needs the HTTP transport: a flow runs"
                    + " as an authenticated caller, and stdio has none");
        }
        if (server.getAuthentication() == null
                || !server.getAuthentication().requiresCredential()) {
            throw new IllegalArgumentException(where + " needs authentication, required for"
                    + " every request: a flow runs as an authenticated caller");
        }
        AuthorizationSpec runRequirement = AuthorizationSpec.nearest(server.getAuthorization(),
                spec.getAuthorization());
        if (runRequirement != null && runRequirement.isAnonymous()) {
            throw new IllegalArgumentException(where + " cannot allow anonymous access: set"
                    + " codeMode.authorization to scopes or claims, or remove access: anonymous");
        }
        if (server.getToolSearch() != null && ToolSearchMode.DEFERRED == ToolSearchMode.parse(
                server.getToolSearch().modeOrDefault())) {
            throw new IllegalArgumentException(where + " replaces deferred tool search, which"
                    + " has its own search-tools: remove toolSearch.mode: deferred");
        }
        checkMetaToolNames(endpoint, where, "Rename the tool, or set codeMode.searchToolName,"
                + " schemaToolName or runToolName.");
        CodeMode codeMode = new CodeMode(endpoint, flag, clock, false, null);
        if (flag.isEnabled()) {
            LOGGER.warn("Code mode is on for the mcp adapter '{}' ({}): authenticated callers"
                    + " may run flows they write over {} of its tools", endpoint.namespace(),
                    spec.modeOrDefault(), codeMode.candidates.size());
        } else {
            LOGGER.info("Code mode is declared on the mcp adapter '{}' but the flag is off:"
                    + " run-flow refuses every flow until it is turned on",
                    endpoint.namespace());
        }
        return codeMode;
    }

    /**
     * Code mode in the harness's own process, over the tools of embedded capabilities: no
     * transport, no control port and no flag but {@code flag}, which the harness turns off to
     * stop it. Every call runs as the claims the harness sets ({@link CallerClaims#runAs}), and
     * a flow that needs approval runs only once {@code approver} approves it; without one, such a
     * flow is refused.
     *
     * @param endpoint the tools, named as the harness shows them, with what code mode reads of
     *        each; its spec declares the limits and the meta-tool names
     * @param flag turned off, every call is refused and running flows stop
     * @param approver asks the harness's user; {@code null} to refuse every flow that needs it
     * @throws IllegalArgumentException when no tool search provider is installed, or a meta-tool
     *         takes the name of a tool
     */
    public static CodeMode embedded(Endpoint endpoint, CodeModeFlag flag, Approver approver) {
        String where = "Embedded code mode";
        if (endpoint.searchProvider().isEmpty()) {
            throw new IllegalArgumentException(where + " needs a tool search provider: add the"
                    + " ikanos-tool-search module to the classpath");
        }
        checkMetaToolNames(endpoint, where, "Rename the tool, or show the catalog's tools under"
                + " a prefix: EmbeddedToolCatalog.Builder.toolNamePrefix.");
        return new CodeMode(endpoint, flag, Clock.systemUTC(), true, approver);
    }

    /** @param remedy what the user can change, as the caller declares the names */
    private static void checkMetaToolNames(Endpoint endpoint, String where, String remedy) {
        McpCodeModeSpec spec = endpoint.spec().getCodeMode();
        List<String> names = List.of(spec.searchToolNameOrDefault(),
                spec.schemaToolNameOrDefault(), spec.runToolNameOrDefault());
        if (new LinkedHashSet<>(names).size() != names.size()) {
            throw new IllegalArgumentException(where + " gives two meta-tools the same name");
        }
        for (McpSchema.Tool tool : endpoint.tools()) {
            if (names.contains(tool.name())) {
                throw new IllegalArgumentException("Tool '" + tool.name() + "' on '"
                        + endpoint.namespace() + "' uses a meta-tool name of code mode. "
                        + remedy);
            }
        }
    }

    /** @return whether {@code tools/list} lists the meta-tools only */
    public boolean isCodeOnly() {
        return codeOnly;
    }

    /** @return the meta-tools: search, schema and run, in that order */
    public List<McpSchema.Tool> metaTools() {
        return metaTools;
    }

    /** @return whether {@code name} is one of the meta-tools */
    public boolean isMetaTool(String name) {
        return spec.searchToolNameOrDefault().equals(name)
                || spec.schemaToolNameOrDefault().equals(name)
                || spec.runToolNameOrDefault().equals(name);
    }

    /**
     * @return the authorization a call of a meta-tool requires: {@code codeMode.authorization},
     *         else the endpoint's; {@code null} for any authenticated caller
     */
    public AuthorizationSpec requirement() {
        return requirement;
    }

    /** @return the namespace of the endpoint */
    public String namespace() {
        return namespace;
    }

    /** @return the endpoint's code mode declaration */
    public McpCodeModeSpec spec() {
        return spec;
    }

    /**
     * @return the limits of each JSONPath evaluation of a submitted flow: {@code codeMode}'s
     *         {@code maxJsonPathNodes} and {@code maxJsonPathResults}, each lowered to the
     *         engine's where the engine's is lower
     */
    public JsonPathLimits jsonPathLimits() {
        return jsonPathLimits;
    }

    /**
     * The JSONPath limits of submitted flows: those {@code spec} declares, within
     * {@code engine}'s. A declared limit above the engine's is lowered to it, and said once at
     * load, so a run never reads more than an authored mapping may.
     */
    static JsonPathLimits jsonPathLimits(McpCodeModeSpec spec, JsonPathLimits engine,
            String namespace) {
        JsonPathLimits declared;
        try {
            declared = new JsonPathLimits(spec.maxJsonPathNodesOrDefault(),
                    spec.maxJsonPathResultsOrDefault());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("codeMode on the mcp adapter '" + namespace
                    + "': maxJsonPathNodes and maxJsonPathResults must be positive", e);
        }
        JsonPathLimits cap = engine != null ? engine : JsonPathLimits.DEFAULT;
        JsonPathLimits effective = declared.within(cap);
        if ((spec.getMaxJsonPathNodes() != null && declared.maxNodes() > cap.maxNodes())
                || (spec.getMaxJsonPathResults() != null
                        && declared.maxResults() > cap.maxResults())) {
            LOGGER.warn("codeMode on the mcp adapter '{}' declares JSONPath limits above the"
                    + " engine's (management.jsonPath on the control port): submitted flows run"
                    + " with {} nodes and {} values at most", namespace, effective.maxNodes(),
                    effective.maxResults());
        }
        return effective;
    }

    /** @return the names of the tools a flow may call, whoever the caller */
    public Set<String> callableTools() {
        return candidates.keySet();
    }

    /**
     * What a meta-tool call answers: a tool result, or the need for a client capability the
     * request did not declare.
     *
     * @param result the tool result ({@code complete} or {@code input_required}), or
     *        {@code null} when the request lacks form elicitation
     */
    public record Answer(ObjectNode result) {

        /** @return whether the request must declare form elicitation to get an answer */
        public boolean needsElicitation() {
            return result == null;
        }
    }

    /**
     * Answers a call of a meta-tool.
     *
     * @param name the meta-tool's name
     * @param params the {@code tools/call} params: {@code arguments}, and on an approval retry
     *        {@code requestState} and {@code inputResponses}
     * @param principal the caller's principal, which the approval state is bound to
     * @param digest the digest of this request, which the approval state is bound to
     * @param state opens a presented {@code requestState}; throws
     *        {@link IllegalArgumentException} when it fails verification
     * @param seal seals the approval state of this request
     * @param formElicitation whether the request declares form elicitation
     */
    public Answer call(String name, JsonNode params, String principal,
            Function<String, StateContent> state, Sealer seal, boolean formElicitation) {
        JsonNode arguments = params.path("arguments");
        if (!flag.isEnabled()) {
            refused("gate");
            return new Answer(error(RunStoppedException.DISABLED,
                    embedded ? "Code mode is closed."
                            : "Code mode is turned off on this server."));
        }
        // On a server, a flow runs as an authenticated caller; embedded, as the harness's claims.
        // Access checks read the token's claims as validated, not the templates' view of them
        if ((!embedded && CallerClaims.isAnonymous())
                || !allows(requirement, CallerClaims.currentValidatedClaims())) {
            refused("gate");
            return new Answer(error(RunStoppedException.FORBIDDEN,
                    "This caller may not use code mode."));
        }
        if (spec.searchToolNameOrDefault().equals(name)) {
            return new Answer(search(arguments));
        }
        if (spec.schemaToolNameOrDefault().equals(name)) {
            return new Answer(schema(arguments));
        }
        return run(params, principal, state, seal, formElicitation);
    }

    /** The content of an opened {@code requestState}: what it binds, and when it expires. */
    public record StateContent(JsonNode bound, Instant expiresAt) {
    }

    /** Seals the {@code requestState} of an approval round. */
    @FunctionalInterface
    public interface Sealer {

        /**
         * @param bound what the state binds: the flow hash and a nonce
         * @param expiresAt when it expires
         * @return the sealed state
         */
        String seal(JsonNode bound, Instant expiresAt);
    }

    // ---------------------------------------------------------------------------------------
    // search-tools and get-schema

    /**
     * Whether a caller who is not anonymous meets a requirement. On a server, by the rule of
     * {@link AccessControl#enforce}: {@code access} alone is met by any caller the gate lets in,
     * and only scopes or claims are checked against the token's validated claims, which a bearer
     * or API key credential does not have. Embedded, the harness has no credential but its claims,
     * so every requirement is checked against them, as a bridge checks a direct tool call: a
     * caller without claims meets only {@code access: anonymous}.
     */
    boolean allows(AuthorizationSpec requirement, Map<String, Object> validated) {
        if (requirement == null) {
            return true;
        }
        return (!embedded && !requirement.requiresClaims())
                || AccessControl.check(requirement, validated) == null;
    }

    /** The callable tools of this caller, by name: those whose authorization it meets. */
    Map<String, Candidate> callableByCaller() {
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        Map<String, Candidate> allowed = new LinkedHashMap<>();
        candidates.forEach((name, candidate) -> {
            if (allows(toolRequirement.apply(name), claims)) {
                allowed.put(name, candidate);
            }
        });
        return allowed;
    }

    ObjectNode search(JsonNode arguments) {
        String query = arguments.path("query").isString() ? arguments.path("query").asString()
                : null;
        if (query == null || query.isBlank()) {
            return toolError("query is required: describe what you want to do, in a few words.");
        }
        if (query.length() > ToolSearchCatalog.MAX_QUERY_LENGTH) {
            return toolError("query is too long: use at most "
                    + ToolSearchCatalog.MAX_QUERY_LENGTH + " characters.");
        }
        int limit = 10;
        JsonNode limitNode = arguments.get("limit");
        if (limitNode != null && !limitNode.isNull()) {
            if (!limitNode.isIntegralNumber() || limitNode.bigIntegerValue().signum() < 1) {
                return toolError("limit must be a whole number of at least 1.");
            }
            limit = limitNode.canConvertToInt()
                    ? Math.min(limitNode.intValue(), ToolSearchCatalog.MAX_LIMIT)
                    : ToolSearchCatalog.MAX_LIMIT;
        }
        Map<String, Candidate> allowed = callableByCaller();
        List<String> names;
        try {
            names = search.search(new ToolSearchQuery(query, Set.of(), false, limit), Set.of(),
                    allowed::containsKey);
        } catch (ToolSearchUnavailableException e) {
            // As the deferred search answers it: the reference matches the log line
            Span.current().setAttribute(TelemetryBootstrap.ATTR_TOOL_SEARCH_UNAVAILABLE, true);
            String ref = ErrorReference.record(Level.SEVERE,
                    "Code mode tool search is unavailable on '" + namespace + "'", e);
            return toolError(ErrorReference.withReference(
                    "Tool search is unavailable on this endpoint.", ref));
        }
        ObjectNode structured = JSON.createObjectNode();
        ArrayNode tools = structured.putArray("tools");
        for (String toolName : names) {
            Candidate candidate = allowed.get(toolName);
            ObjectNode entry = tools.addObject();
            entry.put("name", toolName);
            if (candidate.spec().getTitle() != null) {
                entry.put("title", candidate.spec().getTitle());
            }
            if (candidate.tool().description() != null) {
                entry.put("description", candidate.tool().description());
            }
            putHints(entry, candidate);
        }
        if (tools.isEmpty()) {
            structured.put("hint", "No tools matched. Try broader keywords.");
        } else {
            structured.put("hint", "Read the schemas of the tools you need with "
                    + spec.schemaToolNameOrDefault() + ", then run them in one flow with "
                    + spec.runToolNameOrDefault() + ".");
        }
        return structuredResult(structured);
    }

    ObjectNode schema(JsonNode arguments) {
        JsonNode requested = arguments.get("tools");
        boolean grammar = arguments.path("grammar").asBoolean(false);
        if ((requested == null || requested.isNull()) && !grammar) {
            return toolError("tools is required: the names of up to " + MAX_SCHEMA_TOOLS
                    + " tools returned by " + spec.searchToolNameOrDefault() + ".");
        }
        if (requested != null && !requested.isNull()
                && (!requested.isArray() || requested.size() > MAX_SCHEMA_TOOLS)) {
            return toolError("tools must be an array of at most " + MAX_SCHEMA_TOOLS
                    + " tool names.");
        }
        Map<String, Candidate> allowed = callableByCaller();
        ObjectNode structured = JSON.createObjectNode();
        ArrayNode tools = structured.putArray("tools");
        ArrayNode unknown = JSON.createArrayNode();
        if (requested != null && requested.isArray()) {
            for (JsonNode nameNode : requested) {
                String toolName = nameNode.isString() ? nameNode.asString() : "";
                Candidate candidate = allowed.get(toolName);
                if (candidate == null) {
                    unknown.add(toolName);
                    continue;
                }
                ObjectNode entry = McpToolJson.write(candidate.tool(), Map.of(), JSON);
                entry.remove("_meta");
                putHints(entry, candidate);
                tools.add(entry);
            }
        }
        if (!unknown.isEmpty()) {
            // A forbidden tool reads as an unknown one
            structured.set("unknown", unknown);
        }
        if (grammar) {
            structured.put("grammar", Grammar.REFERENCE);
        }
        return structuredResult(structured);
    }

    private static void putHints(ObjectNode entry, Candidate candidate) {
        entry.put("dataFlow", candidate.dataFlow());
        entry.put("needsApproval", candidate.needsApproval());
        McpToolHintsSpec hints = candidate.hints();
        if (hints != null) {
            ObjectNode node = entry.putObject("hints");
            putIfSet(node, "readOnly", hints.getReadOnly());
            putIfSet(node, "destructive", hints.getDestructive());
            putIfSet(node, "idempotent", hints.getIdempotent());
            putIfSet(node, "openWorld", hints.getOpenWorld());
        }
    }

    private static void putIfSet(ObjectNode node, String field, Boolean value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    // ---------------------------------------------------------------------------------------
    // run-flow

    private Answer run(JsonNode params, String principal, Function<String, StateContent> state,
            Sealer seal, boolean formElicitation) {
        JsonNode arguments = params.path("arguments");
        JsonNode flowNode = arguments.get("flow");
        if (flowNode == null || !flowNode.isString()) {
            refused("parse");
            return new Answer(toolError("flow is required: a YAML document with steps, and"
                    + " optionally inputParameters and mappings."));
        }
        JsonNode dryRunNode = arguments.get("dryRun");
        if (dryRunNode != null && !dryRunNode.isNull() && !dryRunNode.isBoolean()) {
            return new Answer(toolError("dryRun must be true or false."));
        }
        boolean dryRun = dryRunNode != null && dryRunNode.asBoolean(false);

        String token = params.path("requestState").asString(null);
        boolean retry = token != null && !token.isEmpty();
        // Per-caller limits, before validation spends anything on the flow: every submission
        // counts, dry runs included, except the retry of an approval round, already counted
        StateContent content = null;
        if (retry) {
            try {
                content = state.apply(token);
            } catch (IllegalArgumentException e) {
                // A state that does not open is a new submission
                withinHourlyLimit(principal);
                throw e;
            }
            String presented = content.bound() != null
                    ? content.bound().path("n").asString(null) : null;
            if (presented != null && approvals.isClaimed(presented)) {
                // A used state is refused before validation spends anything, and counted
                withinHourlyLimit(principal);
                throw new IllegalArgumentException("requestState was already used");
            }
        } else if (!withinHourlyLimit(principal)) {
            refused("limit");
            return new Answer(error("too-many-runs", "This caller submitted "
                    + spec.maxRunsPerHourOrDefault() + " flows in the last hour; try later."));
        }

        Map<String, Candidate> allowed = callableByCaller();
        SubmittedFlowValidator.Result validation = SubmittedFlowValidator.validate(
                flowNode.asString(), SubmittedFlowValidator.Limits.of(spec), toolName -> {
                    Candidate candidate = allowed.get(toolName);
                    return candidate == null ? null
                            : new SubmittedFlowValidator.Tool(toolName, candidate.source(),
                                    candidate.sink(), candidate.needsApproval());
                });
        if (!validation.accepted()) {
            chargeRetry(retry, principal);
            useUp(content);
            refused(stageOf(validation.problems()));
            return new Answer(problems("The flow was refused; fix it and submit it again.",
                    validation.problems()));
        }
        SubmittedFlow flow = validation.flow();
        JsonNode inputs = arguments.get("inputs");
        List<SubmittedFlowValidator.Problem> inputProblems = flow.checkInputs(inputs);
        if (!inputProblems.isEmpty()) {
            chargeRetry(retry, principal);
            useUp(content);
            refused("inputs");
            return new Answer(problems("The inputs do not match the flow's inputParameters.",
                    inputProblems));
        }
        if (dryRun) {
            TelemetryBootstrap.get().getMetrics().recordCodeModeRun(namespace, "dry_run", 0);
            return new Answer(structuredResult(plan(flow)));
        }

        if (flow.needsApproval() && embedded) {
            return approvedInProcess(flow, flowNode.asString(), inputs, principal);
        }
        if (flow.needsApproval()) {
            if (!retry) {
                if (!formElicitation) {
                    refused("approval");
                    return new Answer(null);
                }
                return new Answer(approvalRound(flow, seal));
            }
            String nonce = content.bound() != null ? content.bound().path("n").asString(null)
                    : null;
            if (nonce == null
                    || !flow.hash().equals(content.bound().path("h").asString(null))) {
                chargeRetry(retry, principal);
                throw new IllegalArgumentException("requestState does not match this flow");
            }
            JsonNode response = params.path("inputResponses").path(APPROVAL_KEY);
            boolean approved = "accept".equals(response.path("action").asString(null))
                    && response.path("content").path("approve").asBoolean(false);
            if (!approved) {
                // A decline uses the approval up: the same state cannot be accepted later
                if (!approvals.claim(nonce, content.expiresAt())) {
                    chargeRetry(retry, principal);
                    throw new IllegalArgumentException("requestState was already used");
                }
                TelemetryBootstrap.get().getMetrics().recordCodeModeRun(namespace, "declined", 0);
                return new Answer(error("declined", "The caller did not approve the flow; it"
                        + " did not run."));
            }
            // A slot first, so that a refusal for too many runs keeps the approval usable; the
            // refusal is counted, as validation already ran
            if (!acquireSlot(principal)) {
                withinHourlyLimit(principal);
                return new Answer(tooManyRuns());
            }
            boolean claimed;
            try {
                claimed = approvals.claim(nonce, content.expiresAt());
            } catch (RuntimeException e) {
                releaseSlot(principal);
                throw e;
            }
            if (!claimed) {
                releaseSlot(principal);
                chargeRetry(retry, principal);
                throw new IllegalArgumentException("requestState was already used");
            }
        } else if (retry) {
            chargeRetry(retry, principal);
            throw new IllegalArgumentException("requestState does not match this flow");
        } else if (!acquireSlot(principal)) {
            return new Answer(tooManyRuns());
        }
        return new Answer(runAccepted(flow, inputs, principal));
    }

    /**
     * Uses up the approval of a retry the flow's checks refuse, so that its replay is refused
     * before validation spends anything again.
     */
    private void useUp(StateContent content) {
        String nonce = content != null && content.bound() != null
                ? content.bound().path("n").asString(null) : null;
        if (nonce != null) {
            approvals.claim(nonce, content.expiresAt());
        }
    }

    /**
     * Counts a retry of an approval round that neither runs nor declines its flow against the
     * hourly limit, as a new submission: its validation was not free.
     */
    private void chargeRetry(boolean retry, String principal) {
        if (retry) {
            withinHourlyLimit(principal);
        }
    }

    /** Asks the harness's approver, then runs the flow once if it approves. */
    private Answer approvedInProcess(SubmittedFlow flow, String text, JsonNode inputs,
            String principal) {
        if (approver == null) {
            refused("approval");
            return new Answer(error("approval-required", "This flow needs approval ("
                    + String.join("; ", flow.approvals()) + "), and the harness takes none:"
                    + " use tools that need no approval, or keep source and sink tools apart."));
        }
        // A slot first, so that the harness's user never approves a flow that cannot run
        if (!acquireSlot(principal)) {
            return new Answer(tooManyRuns());
        }
        // The slot goes back unless the run takes it, whatever the approver throws
        boolean running = false;
        try {
            boolean approved;
            try {
                approved = approver.approve(new ApprovalRequest(text, inputsOf(inputs),
                        flow.hash(),
                        List.copyOf(flow.approvals()), List.copyOf(flow.tools().keySet()),
                        flow.worstCaseToolCalls()));
            } catch (RuntimeException e) {
                // Named as the run line names it: no hash over a literal reaches the log
                LOGGER.warn("The approval callback failed for flow {}: not run",
                        SubmittedFlowValidator.hash(flow.parameterized()), e);
                approved = false;
            }
            if (!approved) {
                TelemetryBootstrap.get().getMetrics().recordCodeModeRun(namespace, "declined", 0);
                return new Answer(error("declined", "The flow was not approved; it did not run."));
            }
            running = true;
            return new Answer(runAccepted(flow, inputs, principal));
        } finally {
            if (!running) {
                releaseSlot(principal);
            }
        }
    }

    /** Takes one of {@code principal}'s run slots; false when all are taken. */
    private boolean acquireSlot(String principal) {
        boolean[] taken = {false};
        inProgress.compute(principal, (p, running) -> {
            int count = running == null ? 0 : running;
            if (count >= spec.maxRunsInProgressOrDefault()) {
                return running;
            }
            taken[0] = true;
            return count + 1;
        });
        return taken[0];
    }

    /** Gives back a run slot, and forgets a caller with none in use. */
    private void releaseSlot(String principal) {
        inProgress.computeIfPresent(principal, (p, running) -> running <= 1 ? null : running - 1);
    }

    private ObjectNode tooManyRuns() {
        refused("limit");
        return error("too-many-runs", "This caller already runs "
                + spec.maxRunsInProgressOrDefault() + " flows; wait for one to end.");
    }

    /** The inputs of a run as the approver reads them: empty when none. */
    private static Map<String, Object> inputsOf(JsonNode inputs) {
        if (inputs == null || !inputs.isObject()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(JSON.convertValue(inputs,
                new TypeReference<LinkedHashMap<String, Object>>() {
                }));
    }

    /** The {@code input_required} round that shows the caller what the flow will do. */
    private ObjectNode approvalRound(SubmittedFlow flow, Sealer seal) {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        ObjectNode bound = JSON.createObjectNode();
        bound.put("h", flow.hash());
        bound.put("n", HexFormat.of().formatHex(nonce));
        Instant expiresAt = clock.instant().plus(java.time.Duration.ofMinutes(10));

        StringBuilder message = new StringBuilder("An agent asks to run a flow that ");
        message.append(String.join("; ", flow.approvals()));
        message.append(". Tools it may call: ").append(String.join(", ", flow.tools().keySet()));
        message.append(". Approve it to run it once, as you.");

        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "input_required");
        ObjectNode request = result.putObject("inputRequests").putObject(APPROVAL_KEY);
        request.put("method", "elicitation/create");
        ObjectNode requestParams = request.putObject("params");
        requestParams.put("mode", "form");
        requestParams.put("message", message.toString());
        ObjectNode schema = requestParams.putObject("requestedSchema");
        schema.put("type", "object");
        ObjectNode approve = schema.putObject("properties").putObject("approve");
        approve.put("type", "boolean");
        approve.put("title", "Run this flow");
        approve.put("description", "Flow " + flow.hash().substring(0, 12) + ", up to "
                + flow.worstCaseToolCalls() + " tool calls");
        schema.putArray("required").add("approve");
        result.put("requestState", seal.seal(bound, expiresAt));
        return result;
    }

    /** The plan of a flow: what a dry run answers, and what a run's span records. */
    ObjectNode plan(SubmittedFlow flow) {
        ObjectNode plan = JSON.createObjectNode();
        plan.put("hash", flow.hash());
        ArrayNode tools = plan.putArray("tools");
        for (String toolName : flow.tools().keySet()) {
            Candidate candidate = candidates.get(toolName);
            ObjectNode entry = tools.addObject();
            entry.put("name", toolName);
            if (candidate != null) {
                putHints(entry, candidate);
            }
        }
        plan.put("steps", flow.stepCount());
        plan.put("worstCaseToolCalls", flow.worstCaseToolCalls());
        ArrayNode approvalsNode = plan.putArray("approvals");
        flow.approvals().forEach(approvalsNode::add);
        return plan;
    }

    /**
     * Runs an accepted, approved flow in the run slot taken for it, and answers its result.
     */
    private ObjectNode runAccepted(SubmittedFlow flow, JsonNode inputs, String principal) {
        Span span = TelemetryBootstrap.get().startCodeModeRunSpan(namespace);
        long start = System.nanoTime();
        String outcome = "error";
        flag.runStarted();
        try (Scope scope = span.makeCurrent()) {
            JsonNode parameterizedTree = flow.parameterized();
            String parameterized = JSON.writeValueAsString(parameterizedTree);
            // Logs, traces and the registry name a flow by its parameterized form: flows apart
            // only in a literal are one, and no hash of a literal sits next to the text hiding it
            String parameterizedHash = SubmittedFlowValidator.hash(parameterizedTree);
            ObjectNode plan = plan(flow);
            plan.remove("hash");
            span.setAttribute("ikanos.code_mode.flow_hash", parameterizedHash);
            span.setAttribute("ikanos.code_mode.subject", principal);
            span.setAttribute("ikanos.code_mode.plan", JSON.writeValueAsString(plan));
            if (flag.recordsFlows()) {
                flag.flows().record(namespace, parameterizedHash, parameterized,
                        List.copyOf(flow.tools().keySet()), principal);
            }
            span.setAttribute("ikanos.code_mode.flow", parameterized.length() > MAX_SPAN_FLOW
                    ? parameterized.substring(0, MAX_SPAN_FLOW) : parameterized);
            ObjectNode result;
            try {
                result = execute(flow, inputs);
                outcome = "success";
            } catch (RunStoppedException e) {
                outcome = "stopped";
                result = error(e.getCode(), scrubber.scrub(e.getMessage()));
            } catch (SubmittedFlowRunner.RunFailedException e) {
                result = runError(e);
            }
            span.setAttribute("ikanos.code_mode.outcome", outcome);
            LOGGER.info("Code mode run on '{}': flow {} by {}, {} ({} ms); flow: {}", namespace,
                    parameterizedHash, principal, outcome, (System.nanoTime() - start) / 1_000_000,
                    parameterized);
            return result;
        } catch (RuntimeException e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            releaseSlot(principal);
            flag.runEnded();
            TelemetryBootstrap.endSpan(span);
            TelemetryBootstrap.get().getMetrics().recordCodeModeRun(namespace, outcome,
                    (System.nanoTime() - start) / 1_000_000_000.0);
        }
    }

    private ObjectNode execute(SubmittedFlow flow, JsonNode inputs) {
        // Every tool runs as this caller, on whatever thread a parallel track takes
        Map<String, Object> caller = CallerClaims.current();
        Map<String, Object> validated = CallerClaims.currentValidatedClaims();
        boolean anonymous = CallerClaims.isAnonymous();
        SubmittedFlowToolInvoker asCaller = (toolName, arguments) -> {
            // Still allowed now: the same rule as at validation, with the caller's claims
            if (!candidates.containsKey(toolName)
                    || !allows(toolRequirement.apply(toolName), validated)) {
                throw new RunStoppedException(RunStoppedException.FORBIDDEN,
                        "The caller may no longer call tool '" + toolName + "'.");
            }
            try {
                return CallerClaims.runAs(caller, anonymous, () -> {
                    try {
                        return invoker.call(toolName, arguments);
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new Checked(e);
                    }
                });
            } catch (Checked e) {
                throw (Exception) e.getCause();
            }
        };
        int steps = (int) Math.min(Integer.MAX_VALUE,
                (long) spec.maxStepsOrDefault() * Math.max(1, spec.maxLoopItemsOrDefault()));
        RunBudget budget = new RunBudget(steps, spec.maxToolCallsOrDefault(),
                spec.maxToolResultSizeOrDefault(), spec.timeoutMsOrDefault(), flag);
        SubmittedFlowRunner runner = new SubmittedFlowRunner(namespace, asCaller, budget,
                spec.maxResultSizeOrDefault(), jsonPathLimits);
        JsonNode result = runner.run(flow, inputs);
        ObjectNode structured = JSON.createObjectNode();
        structured.set("result", result != null ? scrubber.scrub(result) : JSON.nullNode());
        return structuredResult(structured);
    }

    /** A checked exception of a tool call, carried through {@link CallerClaims#runAs}. */
    private static final class Checked extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Checked(Exception cause) {
            super(cause);
        }
    }

    private ObjectNode runError(SubmittedFlowRunner.RunFailedException e) {
        ObjectNode result = error("step-failed", scrubber.scrub(e.getMessage()));
        if (e.stepName() != null) {
            ((ObjectNode) result.get("structuredContent")).put("step", e.stepName());
        }
        return result;
    }

    /** Counts one run of {@code principal} in the current hour; false past the limit. */
    private boolean withinHourlyLimit(String principal) {
        long now = clock.millis();
        long[] count = {0};
        hourly.compute(principal, (p, current) -> {
            long[] window = current == null || now - current[0] >= HOUR_MS
                    ? new long[] {now, 0} : current;
            window[1]++;
            // Read inside the update: a concurrent submission cannot change it after
            count[0] = window[1];
            return window;
        });
        if (hourly.size() > 100_000) {
            hourly.entrySet().removeIf(e -> now - e.getValue()[0] >= HOUR_MS);
        }
        return count[0] <= spec.maxRunsPerHourOrDefault();
    }

    private void refused(String stage) {
        flag.refused();
        TelemetryBootstrap.get().getMetrics().recordCodeModeRefusal(namespace, stage);
    }

    /** The refusal stage of a validation result, from its first problem's code. */
    static String stageOf(Collection<SubmittedFlowValidator.Problem> problems) {
        String code = problems.isEmpty() ? "" : problems.iterator().next().code();
        return switch (code) {
            case SubmittedFlowValidator.FLOW_TOO_LARGE -> "size";
            case SubmittedFlowValidator.INVALID_DOCUMENT -> "parse";
            case SubmittedFlowValidator.NOT_ALLOWED -> "allowlist";
            case SubmittedFlowValidator.DUPLICATE_NAME, SubmittedFlowValidator.UNKNOWN_TOOL,
                    SubmittedFlowValidator.UNKNOWN_STEP, SubmittedFlowValidator.MISPLACED_STEP ->
                "references";
            case SubmittedFlowValidator.TOO_COSTLY -> "cost";
            default -> "expressions";
        };
    }

    // ---------------------------------------------------------------------------------------
    // Results

    private static ObjectNode structuredResult(ObjectNode structured) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("content").addObject().put("type", "text")
                .put("text", JSON.writeValueAsString(structured));
        result.set("structuredContent", structured);
        result.put("isError", false);
        result.put("resultType", "complete");
        return result;
    }

    private static ObjectNode toolError(String message) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", message);
        result.put("isError", true);
        result.put("resultType", "complete");
        return result;
    }

    /** A tool error with a code an agent can branch on. */
    static ObjectNode error(String code, String message) {
        ObjectNode structured = JSON.createObjectNode();
        structured.put("code", code);
        structured.put("message", message);
        ObjectNode result = structuredResult(structured);
        result.put("isError", true);
        return result;
    }

    private static ObjectNode problems(String message,
            List<SubmittedFlowValidator.Problem> problems) {
        ObjectNode structured = JSON.createObjectNode();
        structured.put("message", message);
        ArrayNode list = structured.putArray("problems");
        for (SubmittedFlowValidator.Problem problem : problems) {
            list.addObject().put("path", problem.path()).put("code", problem.code())
                    .put("message", problem.message());
        }
        ObjectNode result = structuredResult(structured);
        result.put("isError", true);
        return result;
    }

    // ---------------------------------------------------------------------------------------
    // Meta-tool definitions

    private McpSchema.Tool searchTool() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", Map.of("type", "string", "description",
                "What you want to do, in a few words."));
        properties.put("limit", Map.of("type", "integer", "minimum", 1, "maximum",
                ToolSearchCatalog.MAX_LIMIT, "description", "The most tools to return."));
        return McpSchema.Tool.builder(spec.searchToolNameOrDefault(),
                schemaOf(properties, List.of("query")))
                .description("Finds the tools of this server you can combine in a flow: names,"
                        + " descriptions and hints. Read their schemas with "
                        + spec.schemaToolNameOrDefault() + ", then run them with "
                        + spec.runToolNameOrDefault() + ".")
                .annotations(new McpSchema.ToolAnnotations("Search tools", true, false, true,
                        false, null))
                .build();
    }

    private McpSchema.Tool schemaTool() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("tools", Map.of("type", "array", "maxItems", MAX_SCHEMA_TOOLS, "items",
                Map.of("type", "string"), "description", "The names of the tools."));
        properties.put("grammar", Map.of("type", "boolean", "description",
                "Also return the reference of the flow grammar " + spec.runToolNameOrDefault()
                        + " accepts."));
        return McpSchema.Tool.builder(spec.schemaToolNameOrDefault(),
                schemaOf(properties, List.of()))
                .description("Returns the input and output schemas, hints and data flow of up"
                        + " to " + MAX_SCHEMA_TOOLS + " tools, and on request the grammar of"
                        + " the flows " + spec.runToolNameOrDefault() + " runs.")
                .annotations(new McpSchema.ToolAnnotations("Get tool schemas", true, false,
                        true, false, null))
                .build();
    }

    private McpSchema.Tool runTool(Collection<Candidate> callable) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("flow", Map.of("type", "string", "description", "The flow, in YAML:"
                + " steps, mappings and inputParameters, as " + spec.schemaToolNameOrDefault()
                + "'s grammar describes."));
        properties.put("inputs", Map.of("type", "object", "description",
                "The values of the flow's inputParameters."));
        properties.put("dryRun", Map.of("type", "boolean", "description",
                "Validate the flow and return its plan without running it."));
        // The most restrictive hints of what a flow may call
        boolean readOnly = !callable.isEmpty();
        boolean destructive = callable.isEmpty();
        boolean openWorld = callable.isEmpty();
        for (Candidate candidate : callable) {
            McpToolHintsSpec hints = candidate.hints();
            readOnly &= hints != null && Boolean.TRUE.equals(hints.getReadOnly());
            destructive |= hints == null || !Boolean.FALSE.equals(hints.getDestructive())
                    && !Boolean.TRUE.equals(hints.getReadOnly());
            openWorld |= hints == null || !Boolean.FALSE.equals(hints.getOpenWorld());
        }
        return McpSchema.Tool.builder(spec.runToolNameOrDefault(),
                schemaOf(properties, List.of("flow")))
                .description("Runs a short flow over the tools of this server, as you, and"
                        + " returns only its mapped result. Use it to chain several tool calls"
                        + " without passing their results through the conversation.")
                .annotations(new McpSchema.ToolAnnotations("Run flow", readOnly,
                        readOnly ? false : destructive, false, openWorld, null))
                .build();
    }

    private static Map<String, Object> schemaOf(Map<String, Object> properties,
            List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return schema;
    }
}
