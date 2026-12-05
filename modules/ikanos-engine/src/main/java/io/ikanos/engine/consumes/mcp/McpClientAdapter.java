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

import static org.restlet.data.Protocol.HTTP;
import static org.restlet.data.Protocol.HTTPS;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.restlet.Client;
import org.restlet.Context;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaException;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.Error;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.engine.util.InputDefaults;
import io.ikanos.engine.util.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.opentelemetry.api.trace.Span;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import tools.jackson.core.JacksonException;

/**
 * Consumed adapter for one upstream MCP server ({@code consumes: type: mcp}).
 *
 * <p>Reached from steps through {@link #prepare(String, Map)} like any consumed adapter. Only
 * declared tools are callable; upstream descriptions and annotations are never forwarded.</p>
 *
 * <ul>
 *   <li><b>Request</b> — {@code params.arguments} holds the tool's declared
 *       {@code inputParameters}, taken from the call parameters by argument name.</li>
 *   <li><b>Response</b> — {@code structuredContent} first; else exactly one text block, parsed as
 *       JSON when possible; anything else fails. {@code isError} and a JSON-RPC error fail the call. An upstream
 *       task is waited on inside a journaled run, and an upstream's questions pass through
 *       when the tool declares {@code mayElicit: true} ({@link UpstreamCall}).</li>
 *   <li><b>Discovery</b> — with {@code discovery: verify}, {@link #start()} lists upstream tools,
 *       fails on a missing tool, an undeclared upstream argument, or an unmet required argument,
 *       and caches each {@code outputSchema} for validation. Upstream schemas are untrusted: only
 *       references inside the schema itself resolve, never a remote {@code $ref}. It also reads
 *       each tool's {@code x-mcp-header} annotations (SEP-2243, {@link McpParamHeaders}): a
 *       {@code tools/call} mirrors the annotated arguments into {@code Mcp-Param-*} headers, and
 *       a tool with an invalid annotation is excluded with a warning, never called.</li>
 * </ul>
 */
public class McpClientAdapter extends ClientAdapter {

    private static final ObjectMapper JSON = IkanosMappers.json();
    /** Strict reader: a text block is JSON only if the whole text is one JSON value. */
    private static final ObjectReader STRICT_JSON =
            JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * Schema registry for upstream {@code outputSchema}s. Its loader blocks every IRI, whatever the
     * scheme ({@code http}, {@code https}, {@code file}, {@code classpath}, ...), so an upstream
     * cannot make the engine fetch or read a schema resource.
     */
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder -> builder.schemaLoader(loader -> loader.block(iri -> true)));

    /** Upper bound on {@code tools/list} pages, so a misbehaving upstream cannot stall start-up. */
    static final int MAX_LIST_PAGES = 100;

    private final Client client;
    /** {@code endpoint} after binding resolution; never resolved from call parameters. */
    private final String endpoint;
    private final McpStreamableHttpTransport transport;
    private final Map<String, Schema> outputSchemas = new ConcurrentHashMap<>();
    /**
     * The {@code x-mcp-header} annotations of each declared tool, as last listed (SEP-2243), or
     * the reason they are invalid: one entry per tool, so a reader never sees half an update.
     */
    private final Map<String, ParamHeaderState> paramHeaders = new ConcurrentHashMap<>();

    /**
     * A listed tool's annotations, or the reason they are invalid when {@code rejected} is set:
     * such a tool is never called.
     */
    private record ParamHeaderState(McpParamHeaders headers, String rejected) {
    }

    public McpClientAdapter(Capability capability, McpClientSpec spec) {
        this(capability, spec, newClient(spec));
    }

    /**
     * The client of an adapter. It runs on {@link IkanosHttpClientHelper}, which honors
     * {@link IkanosHttpClientHelper#NO_REDIRECTS}: a token request must not follow a redirect to
     * another origin with its credentials (#260), and authorization discovery must not follow one
     * away from the URLs it checked (#1220).
     */
    static Client newClient(McpClientSpec spec) {
        IkanosHttpClientHelper.ensureRegistered();
        return new Client(ConsumedAuthentication.clientContext(spec.getAuthentication()),
                List.of(HTTP, HTTPS), HttpClientAdapter.HTTP_CLIENT_HELPER_CLASS_NAME);
    }

    /**
     * The issuer the adapter's credentials belong to, resolved against the bindings, or
     * {@code null} when none is declared (discovery then fails, naming the missing field).
     */
    private static String issuer(String namespace, ConsumedOAuth2AuthenticationSpec oauth2,
            Map<String, Object> bindings) {
        return oauth2.getIssuer() == null ? null : ConsumedAuthentication.render(
                oauth2.getIssuer(), bindings == null ? Map.of() : bindings,
                namespace + " oauth2 issuer");
    }

    /** Constructor with an injectable Restlet client, for tests. */
    McpClientAdapter(Capability capability, McpClientSpec spec, Client client) {
        super(capability, spec);
        if (spec.getEndpoint() == null || spec.getEndpoint().isBlank()) {
            throw new IllegalArgumentException(
                    "consumes type mcp '" + spec.getNamespace() + "' requires an endpoint");
        }
        this.client = client;
        this.endpoint = resolveEndpoint(spec.getNamespace(), spec.getEndpoint(),
                capability != null ? capability.getBindings() : null);
        OAuth2TokenManager tokens = null;
        if (spec.getAuthentication() instanceof ConsumedOAuth2AuthenticationSpec oauth2) {
            String resource = oauth2.getResource() != null ? oauth2.getResource()
                    : canonicalResource(endpoint);
            // No tokenEndpoint: found through the server's Protected Resource Metadata (#1220)
            TokenEndpointDiscovery discovery =
                    oauth2.getTokenEndpoint() == null || oauth2.getTokenEndpoint().isBlank()
                            ? new McpAuthorizationDiscovery(client, endpoint,
                                    issuer(spec.getNamespace(), oauth2,
                                            capability != null ? capability.getBindings() : null))
                            : null;
            tokens = new OAuth2TokenManager(spec.getNamespace(), oauth2,
                    capability != null ? capability.getBindings() : null, resource, client,
                    discovery);
        }
        this.transport = new McpStreamableHttpTransport(client, endpoint,
                spec.getAuthentication(), tokens);
    }

    /**
     * The MCP server's canonical URI, sent as the RFC 8707 {@code resource} of every token
     * request when {@code resource} is left out (#260): the endpoint with a lowercase scheme and
     * host, no query, no fragment and no trailing slash, as the MCP authorization spec defines it
     * (RFC 8707 §2: a resource indicator "SHOULD NOT include a query component").
     *
     * @param endpoint the resolved endpoint
     * @return the canonical URI, or the endpoint unchanged when it does not parse
     */
    static String canonicalResource(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            return endpoint;
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            return endpoint;
        }
        StringBuilder canonical = new StringBuilder()
                .append(uri.getScheme().toLowerCase(Locale.ROOT)).append("://")
                .append(uri.getHost().toLowerCase(Locale.ROOT));
        if (uri.getPort() != -1) {
            canonical.append(':').append(uri.getPort());
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        canonical.append(path);
        return canonical.toString();
    }

    /**
     * Resolve {@code endpoint} against the capability bindings, once, when the adapter is built,
     * as for an HTTP {@code baseUri} (see {@link #resolveUriFromBindings}). Unlike a
     * {@code baseUri}, the endpoint is used as written, so a trailing {@code /} is kept.
     *
     * <p>A resolved value must use {@code https://} unless it targets the loopback interface:
     * the {@code ikanos-mcp-consumes-endpoint-https} lint rule only sees the placeholder, and a
     * consumed MCP server receives tool arguments and an upstream credential on every call. A
     * literal endpoint is left to that lint rule.</p>
     */
    static String resolveEndpoint(String namespace, String endpoint,
            Map<String, Object> bindings) {
        String resolved = resolveUriFromBindings(namespace, "endpoint", endpoint, bindings);
        if (resolved != null && !resolved.equals(endpoint) && !isHttpsOrLoopback(resolved)) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "' endpoint must resolve to an https:// URI unless it targets localhost");
        }
        return resolved;
    }

    private static boolean isHttpsOrLoopback(String uri) {
        return SecureUris.isHttpsOrLoopback(uri);
    }

    public McpClientSpec getMcpClientSpec() {
        return (McpClientSpec) getSpec();
    }

    /**
     * @return the {@code endpoint} with its binding placeholders resolved at load time
     */
    public String getEndpoint() {
        return endpoint;
    }

    /**
     * The {@code Mcp-Param-*} annotations of a declared tool, as the last {@code tools/list}
     * gave them: {@link McpParamHeaders#NONE} when the tool was never listed (with
     * {@code discovery: off}, until the upstream refuses a call with {@code HeaderMismatch}).
     *
     * @throws McpClientException when the upstream's annotations of that tool are invalid: such
     *         a tool is excluded, and nothing is sent
     */
    McpParamHeaders paramHeaders(String toolName) {
        ParamHeaderState state = paramHeaders.get(toolName);
        if (state == null) {
            return McpParamHeaders.NONE;
        }
        if (state.rejected() != null) {
            throw new McpClientException("Upstream MCP tool " + getNamespace() + "." + toolName
                    + " is excluded: its inputSchema has an invalid " + McpParamHeaders.KEYWORD
                    + " (" + state.rejected() + ")");
        }
        return state.headers();
    }

    /**
     * Lists the upstream tools again and reads a declared tool's annotations anew, after the
     * upstream refused a call with {@code HeaderMismatch}: its {@code inputSchema} may have
     * changed since it was listed, or never been listed (SEP-2243 asks the client to list the
     * tools and retry).
     *
     * @param sent the annotations the refused call was sent with: compared with the listed ones,
     *        not with the stored ones, which a concurrent refused call may already have updated
     * @return whether the listed annotations differ from {@code sent}, so a retry may succeed
     */
    boolean relearnParamHeaders(String toolName, McpParamHeaders sent) {
        for (JsonNode upstream : listTools()) {
            if (toolName.equals(upstream.path("name").asString())) {
                McpParamHeaders listed = learnParamHeaders(toolName, upstream);
                return listed != null && !sent.paths().equals(listed.paths());
            }
        }
        return false;
    }

    /**
     * Reads the {@code x-mcp-header} annotations of a listed tool. Invalid ones exclude the tool
     * with a warning naming it and the reason, as SEP-2243 requires, so one malformed tool does
     * not stop the others from being used.
     *
     * @return the tool's annotations, or {@code null} when the tool is excluded
     */
    McpParamHeaders learnParamHeaders(String toolName, JsonNode upstream) {
        try {
            McpParamHeaders headers = McpParamHeaders.of(upstream.get("inputSchema"));
            paramHeaders.put(toolName, new ParamHeaderState(headers, null));
            return headers;
        } catch (IllegalArgumentException invalid) {
            paramHeaders.put(toolName, new ParamHeaderState(null, invalid.getMessage()));
            Context.getCurrentLogger().warning("MCP tool " + getNamespace() + "." + toolName
                    + " is excluded: the upstream's inputSchema has an invalid "
                    + McpParamHeaders.KEYWORD + " (" + invalid.getMessage() + ")");
            return null;
        }
    }

    /** @return the cached upstream output schema for a tool, or {@code null} */
    Schema outputSchema(String toolName) {
        return outputSchemas.get(toolName);
    }

    /**
     * Only declared tools are callable ({@link #prepare(String, Map)}), so a {@code call:} to any
     * other tool name is rejected when the capability loads (#827).
     */
    @Override
    public boolean declaresOperation(String operationName) {
        return getMcpClientSpec().getTools().containsKey(operationName);
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        McpClientToolSpec tool = getMcpClientSpec().getTools().get(operationName);
        if (tool == null) {
            return null;
        }
        // The declared defaults when the calling step leaves an argument out (#979), applied
        // before anything reads the parameters: the arguments and the credential templates see
        // the same values
        Map<String, Object> effective = InputDefaults.apply(tool.getInputParameters(), parameters);
        ObjectNode arguments = JSON.createObjectNode();
        for (InputParameterSpec param : tool.getInputParameters()) {
            Object value = effective != null ? effective.get(param.getName()) : null;
            if (value instanceof CallerRoot) {
                // The caller root is no call parameter: sent as an argument, it would hand every
                // claim of the token upstream (#998)
                value = null;
            }
            if (value == null) {
                if (param.isRequired()) {
                    throw new IllegalArgumentException("Missing required argument '"
                            + param.getName() + "' for MCP tool " + getNamespace() + "."
                            + operationName);
                }
                continue;
            }
            arguments.set(param.getName(), JSON.valueToTree(value));
        }
        ConsumedOperationView view = ConsumedOperationView.of(tool, null, null);
        Map<String, Object> templates = ConsumedAuthentication.withBindings(effective,
                getCapability() != null ? getCapability().getBindings() : null);
        return new McpInvocation(this, operationName, arguments, view, templates);
    }

    /**
     * The invocation parameters this upstream's credential templates use, such as a
     * {@code {{token}}} taken from a step's input, sealed for this adapter
     * ({@link SealedCredentials}): journaled with an upstream task, they let a cancel with no
     * worker left authenticate. Bindings are left out, as they resolve again.
     *
     * @param templates the invocation's template parameters, merged with the bindings
     * @return the sealed parameters, or {@code null} when the credentials use none
     */
    String sealCredentials(Map<String, Object> templates) {
        Capability capability = getCapability();
        if (capability == null || templates == null) {
            return null;
        }
        Map<String, Object> bindings =
                capability.getBindings() != null ? capability.getBindings() : Map.of();
        Map<String, Object> used = new LinkedHashMap<>();
        for (String template : ConsumedAuthentication
                .credentials(getMcpClientSpec().getAuthentication(), "").values()) {
            // Every name the template may read, inside a section too ({{#auth}}{{token}}{{/auth}}).
            for (String name : Resolver.referencedNames(template)) {
                if (!bindings.containsKey(name) && templates.get(name) != null) {
                    used.put(name, templates.get(name));
                    if (templates.get(name) instanceof CallerRoot) {
                        // Opened, it is a plain map: say it was the caller root (#998)
                        used.put(SEALED_CALLER_ROOT, Boolean.TRUE);
                    }
                }
            }
        }
        return used.isEmpty() ? null
                : SealedCredentials.seal(capability.getSealingKey(), getNamespace(), used);
    }

    /**
     * Key of the sealed parameters that says the {@link Resolver#CALLER_ROOT} entry was the
     * engine's {@link CallerRoot}. It is no template name, so no template reads it, and only the
     * engine seals it: the sealed parameters are authenticated under the capability's key.
     */
    static final String SEALED_CALLER_ROOT = "@callerRoot";

    /**
     * Opens what {@link #sealCredentials} sealed, with the caller root a {@link CallerRoot} again,
     * so a credential that reads {@code {{auth.claims...}}} authenticates the cancel as it did the
     * call (#998). Only the sealed mark makes it one: an input named {@code auth} stays a map.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> openCredentials(Capability capability, String credentials) {
        Map<String, Object> parameters =
                SealedCredentials.open(capability.getSealingKey(), getNamespace(), credentials);
        // Only a map read from the payload holds the mark; one that failed to open is Map.of()
        if (parameters != null && parameters.containsKey(SEALED_CALLER_ROOT)
                && Boolean.TRUE.equals(parameters.remove(SEALED_CALLER_ROOT))
                && parameters.get(Resolver.CALLER_ROOT) instanceof Map<?, ?> root) {
            parameters.put(Resolver.CALLER_ROOT, new CallerRoot((Map<String, Object>) root));
        }
        return parameters;
    }

    /**
     * Cancels a task of this upstream, best effort: it may have ended, or be unreachable, and
     * either way nothing more can be done.
     *
     * @param credentials the invocation parameters its credentials use, as
     *        {@link #sealCredentials} sealed them, or {@code null}: the bindings alone then
     */
    void cancelTask(String taskId, String credentials) {
        Capability capability = getCapability();
        Map<String, Object> parameters = credentials == null || capability == null ? null
                : openCredentials(capability, credentials);
        Map<String, Object> templates = ConsumedAuthentication.withBindings(parameters,
                capability != null ? capability.getBindings() : null);
        ObjectNode params = JSON.createObjectNode();
        params.put("taskId", taskId);
        try {
            transport.call("tasks/cancel", taskId, params, templates);
        } catch (RuntimeException e) {
            // Ended or unreachable: nothing more to do.
        }
    }

    /** Execute {@code tools/call} and select the response body. Called inside the client span. */
    ConsumedResult callTool(String toolName, ObjectNode arguments, ConsumedOperationView view,
            Map<String, Object> templates) {
        McpClientToolSpec tool = getMcpClientSpec().getTools().get(toolName);
        // A task or a question from the upstream is handled there; what comes back is complete.
        JsonNode result = new UpstreamCall(this, transport, toolName, arguments, templates,
                tool != null && tool.mayElicit()).run();
        if (result.path("isError").asBoolean(false)) {
            throw new McpClientException("Upstream MCP tool " + getNamespace() + "." + toolName
                    + " reported an error: " + firstText(result));
        }

        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isNull()) {
            validate(toolName, structured);
        }
        return selectBody(result, view);
    }

    /**
     * Select the response document. Package-private for tests.
     *
     * <ol>
     *   <li>{@code structuredContent} present → it is the document;</li>
     *   <li>exactly one text block that parses as JSON → the parsed value;</li>
     *   <li>exactly one text block, not JSON → the raw string;</li>
     *   <li>anything else → failure naming the content types.</li>
     * </ol>
     */
    static ConsumedResult selectBody(JsonNode result, ConsumedOperationView view) {
        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isNull()) {
            return new McpConsumedResult(view, structured, null);
        }
        JsonNode content = result.path("content");
        if (content.isArray() && content.isEmpty()) {
            return new McpConsumedResult(view, null, null);
        }
        if (content.isArray() && content.size() == 1
                && "text".equals(content.get(0).path("type").asString())) {
            String text = content.get(0).path("text").asString("");
            try {
                JsonNode parsed = STRICT_JSON.readTree(text);
                if (parsed != null && !parsed.isMissingNode()) {
                    return new McpConsumedResult(view, parsed, text);
                }
            } catch (JacksonException notJson) {
                // fall through to the raw string
            }
            return new McpConsumedResult(view, JSON.getNodeFactory().stringNode(text), text);
        }
        List<String> types = new ArrayList<>();
        content.forEach(block -> types.add(block.path("type").asString("?")));
        throw new McpClientException("Unsupported MCP tool result content " + types
                + "; v1 accepts structuredContent or a single text block");
    }

    private static String firstText(JsonNode result) {
        for (JsonNode block : result.path("content")) {
            if ("text".equals(block.path("type").asString())) {
                return block.path("text").asString("");
            }
        }
        return "(no text content)";
    }

    /** Validate {@code structuredContent} against the cached upstream output schema. */
    void validate(String toolName, JsonNode structured) {
        Schema schema = outputSchemas.get(toolName);
        McpClientToolSpec tool = getMcpClientSpec().getTools().get(toolName);
        if (schema == null || tool == null
                || McpClientToolSpec.VALIDATE_OFF.equals(tool.validationMode())) {
            return;
        }
        List<Error> errors = schema.validate(structured);
        if (errors.isEmpty()) {
            return;
        }
        String detail = errors.stream().map(error -> error.getMessage()).sorted()
                .collect(Collectors.joining("; "));
        if (McpClientToolSpec.VALIDATE_WARN.equals(tool.validationMode())) {
            Span.current().addEvent("mcp.output_schema.violation: " + detail);
            Context.getCurrentLogger().warning("MCP tool " + getNamespace() + "." + toolName
                    + " returned structuredContent violating its outputSchema: " + detail);
            return;
        }
        throw new McpClientException("MCP tool " + getNamespace() + "." + toolName
                + " returned structuredContent violating its outputSchema: " + detail);
    }

    @Override
    public void start() throws Exception {
        client.start();
        if (getMcpClientSpec().isDiscoveryVerify()) {
            verify(listTools());
        }
    }

    @Override
    public void stop() throws Exception {
        client.stop();
    }

    /**
     * List all upstream tools, following {@code nextCursor}. Stops with an error when a cursor
     * repeats or after {@link #MAX_LIST_PAGES} pages.
     */
    List<JsonNode> listTools() {
        List<JsonNode> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        Map<String, Object> templates = ConsumedAuthentication.withBindings(null,
                getCapability() != null ? getCapability().getBindings() : null);
        // Listing has no call parameters: a credential that takes its value from one cannot be
        // rendered here, so tools/list goes without it rather than with a half-rendered one (#843)
        boolean withCredential =
                ConsumedAuthentication.canRender(getMcpClientSpec().getAuthentication(), templates);
        do {
            if (++pages > MAX_LIST_PAGES) {
                throw new McpClientException("Upstream MCP server " + getEndpoint()
                        + " returned more than " + MAX_LIST_PAGES + " tools/list pages");
            }
            ObjectNode params = JSON.createObjectNode();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result =
                    transport.call("tools/list", null, params, templates, withCredential);
            result.path("tools").forEach(tools::add);
            JsonNode next = result.get("nextCursor");
            cursor = next != null && !next.isNull() && !next.asString().isEmpty()
                    ? next.asString() : null;
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new McpClientException("Upstream MCP server " + getEndpoint()
                        + " repeated tools/list cursor '" + cursor + "'");
            }
        } while (cursor != null);
        return tools;
    }

    /**
     * Check declared tools against the upstream listing and cache output schemas. Package-private
     * for tests.
     *
     * @throws IllegalStateException naming every mismatch
     */
    void verify(List<JsonNode> upstreamTools) {
        Map<String, JsonNode> byName = new ConcurrentHashMap<>();
        upstreamTools.forEach(t -> byName.put(t.path("name").asString(), t));
        List<String> problems = new ArrayList<>();

        for (McpClientToolSpec tool : getMcpClientSpec().getTools().values()) {
            JsonNode upstream = byName.get(tool.getName());
            if (upstream == null) {
                problems.add("tool '" + tool.getName() + "' not found upstream");
                continue;
            }
            if (learnParamHeaders(tool.getName(), upstream) == null) {
                // Excluded with a warning, not a failure: the other tools stay usable
                continue;
            }
            JsonNode inputProps = upstream.path("inputSchema").path("properties");
            List<String> declared = tool.getInputParameters().stream()
                    .map(parameter -> parameter.getName()).toList();
            for (String name : declared) {
                if (inputProps.isObject() && !inputProps.has(name)) {
                    problems.add("tool '" + tool.getName() + "' declares argument '" + name
                            + "' unknown upstream");
                }
            }
            for (Iterator<JsonNode> it = upstream.path("inputSchema").path("required")
                    .iterator(); it.hasNext();) {
                String required = it.next().asString();
                if (!declared.contains(required)) {
                    problems.add("tool '" + tool.getName() + "' does not declare required"
                            + " upstream argument '" + required + "'");
                }
            }
            warnOnHintMismatch(tool, upstream.path("annotations"));
            JsonNode outputSchema = upstream.get("outputSchema");
            if (outputSchema != null && outputSchema.isObject()) {
                try {
                    Schema schema = SCHEMAS.getSchema(outputSchema);
                    schema.initializeValidators();
                    outputSchemas.put(tool.getName(), schema);
                } catch (SchemaException | IllegalArgumentException | IllegalStateException e) {
                    problems.add("tool '" + tool.getName() + "' has an unusable outputSchema ("
                            + e.getMessage() + ")");
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("consumes type mcp '" + getNamespace() + "' ("
                    + getEndpoint() + ") failed discovery: " + String.join("; ", problems));
        }
    }

    private void warnOnHintMismatch(McpClientToolSpec tool, JsonNode annotations) {
        if (tool.getHints() == null || annotations == null || annotations.isMissingNode()) {
            return;
        }
        Boolean localReadOnly = tool.getHints().getReadOnly();
        JsonNode upstreamReadOnly = annotations.get("readOnlyHint");
        if (Boolean.TRUE.equals(localReadOnly) && upstreamReadOnly != null
                && !upstreamReadOnly.asBoolean()) {
            Context.getCurrentLogger().warning("MCP tool " + getNamespace() + "."
                    + tool.getName() + " is declared readOnly locally but the upstream reports"
                    + " readOnlyHint=false");
        }
    }
}
