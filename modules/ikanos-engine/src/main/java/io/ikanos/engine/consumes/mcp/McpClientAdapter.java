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
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.ext.mcp.McpProtocol;
import reactor.core.scheduler.Schedulers;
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
import io.ikanos.engine.exposes.mcp.files.McpFiles;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.validation.InputDefaults;
import io.ikanos.validation.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientPromptSpec;
import io.ikanos.spec.consumes.mcp.McpClientResourceSpec;
import io.ikanos.spec.consumes.mcp.McpClientSkillSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.opentelemetry.api.trace.Span;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import tools.jackson.core.JacksonException;

/**
 * Consumed adapter for one upstream MCP server ({@code consumes: type: mcp}).
 *
 * <p>Reached from steps through {@link #prepare(String, Map)} like any consumed adapter. Only
 * declared tools, resources, prompts and skills are reachable, each by its name, unique across the
 * four; upstream descriptions and annotations are never forwarded. A resource is read
 * ({@code resources/read}, {@link UpstreamRead}), a prompt got ({@code prompts/get}) and a skill
 * fetched (the {@code resources/read} of its {@code SKILL.md}, {@link McpSkills}) as a tool is
 * called, and their result is a {@link McpReadResult}. A resource read the upstream gives a
 * {@code ttlMs} for, with {@code cacheScope: public}, is kept that long, keyed by its URI.</p>
 *
 * <p>An {@link UpstreamListener} listens to the upstream's changes (MCP {@code 2026-07-28} only)
 * when the adapter subscribes to a resource ({@code subscribe: true}) or an exposed MCP adapter
 * re-exposes one of its items: each change drops what is kept of the upstream and is relayed to
 * the exposed adapters ({@link UpstreamChange}). A re-exposed prompt or resource template asks the
 * upstream for completions ({@link #complete}).</p>
 *
 * <ul>
 *   <li><b>Request</b> — {@code params.arguments} holds the tool's declared
 *       {@code inputParameters}, taken from the call parameters by argument name.</li>
 *   <li><b>Response</b> — {@code structuredContent} first; else exactly one text block, parsed as
 *       JSON when possible; anything else fails. {@code isError} and a JSON-RPC error fail the call. An upstream
 *       task is waited on inside a journaled run, and an upstream's requests pass through
 *       when the tool declares {@code mayElicit}, {@code maySample} or {@code mayListRoots}
 *       ({@link UpstreamCall}). With {@code files} (experimental), a single URL download target
 *       is the document ({@link #downloadDocument}).</li>
 *   <li><b>Discovery</b> — with {@code discovery: verify}, {@link #start()} lists upstream tools,
 *       fails on a missing tool, an undeclared upstream argument, or an unmet required argument,
 *       and caches each {@code outputSchema} for validation. Upstream schemas are untrusted: only
 *       references inside the schema itself resolve, never a remote {@code $ref}. It then lists
 *       the upstream's resources, resource templates and prompts, when it declares any, and fails
 *       on a missing one, or a prompt argument the upstream requires and the prompt does not
 *       declare. It fetches each declared skill, and fails on a missing one, one whose frontmatter
 *       names another skill, or one of another version than its {@code pin}. A legacy upstream
 *       is checked for its tools and skills only: Restlet's client lists neither resources nor
 *       prompts in those revisions, and fails on a resource that subscribes, as it opens no listen
 *       stream. With {@code discovery: search}, each declared tool is found with the upstream's
 *       search meta-tool instead of a full listing ({@link #searchTools}).</li>
 *   <li><b>Server card</b> — {@code discovery.card} is read when the adapter is built
 *       ({@link McpServerCards}): its first {@code streamable-http} remote gives the endpoint
 *       when none is declared, and its revisions the one {@code protocolVersion: auto} speaks.</li>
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

    /** The time limit of a request of the Restlet client. */
    private static final java.time.Duration RESTLET_REQUEST_TIMEOUT =
            java.time.Duration.ofSeconds(30);

    /** Upper bound on {@code tools/list} pages, so a misbehaving upstream cannot stall start-up. */
    static final int MAX_LIST_PAGES = 100;

    /** The most resource reads kept at once ({@link #reads}). */
    static final int MAX_KEPT_READS = 256;

    /** A resource read kept: its result, when it came and when it stops being fresh. */
    private record KeptRead(tools.jackson.databind.JsonNode result, long receivedAt,
            long expiresAt) {
    }

    private final Client client;
    /** {@code endpoint} after binding resolution; never resolved from call parameters. */
    private final String endpoint;
    /** The transport to the upstream, on Restlet's MCP client: started and stopped with the adapter. */
    private final RestletUpstreamTransport transport;
    private final Map<String, Schema> outputSchemas = new ConcurrentHashMap<>();
    /**
     * The resource reads the upstream said are public and fresh for a while ({@code ttlMs}),
     * keyed by URI: a later read of the same URI within that time is answered from here.
     */
    private final Map<String, KeptRead> reads = new ConcurrentHashMap<>();
    /**
     * Bumped by every change of the upstream that drops reads: a read sent before it is not kept
     * when it comes back, since the upstream may have answered it before the change.
     */
    private final AtomicLong generation = new AtomicLong();
    /** Counts the refreshes of the output schemas: only the latest one applies its listing. */
    private final AtomicLong schemaRefreshes = new AtomicLong();
    /**
     * Whether a search started by a refused call of a searched tool is running
     * ({@code discovery: search}): calls refused meanwhile start no other.
     */
    private final AtomicBoolean searchingAgain = new AtomicBoolean();
    /** The upstream's listen stream, or {@code null} when nothing listens to it. */
    private final AtomicReference<UpstreamListener> listener = new AtomicReference<>();
    /** Whether the listen stream connected once: a later connection may have missed changes. */
    private final AtomicBoolean subscribedOnce = new AtomicBoolean();
    /** Whether the empty completions of a legacy upstream were logged. */
    private final AtomicBoolean legacyCompletionsWarned = new AtomicBoolean();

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
        Context context = ConsumedAuthentication.clientContext(spec.getAuthentication());
        // Restlet's MCP client takes a connector that does not follow redirects
        context.getParameters().set("followRedirects", "false");
        return new Client(context, List.of(HTTP, HTTPS),
                HttpClientAdapter.HTTP_CLIENT_HELPER_CLASS_NAME);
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
        requireDistinctNames(spec);
        requireFixedSubscriptions(spec);
        // Refuses an unknown protocolVersion before anything is started
        protocol(spec, null);
        Map<String, Object> bindings = capability != null ? capability.getBindings() : null;
        this.client = client;
        String cardUrl = spec.getDiscoveryCard() == null ? null
                : resolveUriFromBindings(spec.getNamespace(), "discovery.card",
                        spec.getDiscoveryCard(), bindings);
        McpServerCards.Card card = cardUrl == null ? null
                : readCard(spec.getNamespace(), client, cardUrl);
        this.endpoint = endpointOf(spec, card, cardUrl, bindings);
        this.transport = transport(capability, spec, card, bindings);
        // Files extension (experimental): declared on every request only when files is set
        this.transport.declareFiles(spec.getFiles() != null);
        if (spec.isDiscoverySearch()) {
            // A searched definition has no expiry: one the upstream refuses is searched again
            this.transport.methods().onSearchedStale(this::searchAgainAfterRefusal);
        }
    }

    /**
     * The declared endpoint, or the one the server card gives. A credential is sent only to the
     * card's own origin: a card may name any server, and the operator's credential must not
     * follow it there.
     */
    private static String endpointOf(McpClientSpec spec, McpServerCards.Card card,
            String cardUrl, Map<String, Object> bindings) {
        String declared = spec.getEndpoint() != null && !spec.getEndpoint().isBlank()
                ? spec.getEndpoint() : null;
        if (declared == null && card != null) {
            if (spec.getAuthentication() != null && !sameOrigin(card.endpoint(), cardUrl)) {
                throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                        + "': its server card names an endpoint of another origin than the card"
                        + " (" + card.endpoint() + "), which would receive its credential:"
                        + " declare endpoint");
            }
            declared = card.endpoint();
        }
        if (declared == null) {
            throw new IllegalArgumentException("consumes type mcp '" + spec.getNamespace()
                    + "' requires an endpoint, or a discovery.card that gives one");
        }
        return resolveEndpoint(spec.getNamespace(), declared, bindings);
    }

    /** Whether two URLs share their scheme, host and port. */
    static boolean sameOrigin(String one, String other) {
        try {
            java.net.URI a = java.net.URI.create(one);
            java.net.URI b = java.net.URI.create(other);
            return a.getScheme() != null && a.getHost() != null
                    && a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && port(a) == port(b);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int port(java.net.URI uri) {
        return uri.getPort() >= 0 ? uri.getPort()
                : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** The transport to the upstream, with the token manager of an oauth2 credential. */
    private RestletUpstreamTransport transport(Capability capability, McpClientSpec spec,
            McpServerCards.Card card, Map<String, Object> bindings) {
        if (card != null && card.asksForCredential() && spec.getAuthentication() == null) {
            Context.getCurrentLogger().warning("consumes '" + spec.getNamespace() + "': its"
                    + " server card asks for a credential, and it declares no authentication");
        }
        OAuth2TokenManager tokens = null;
        if (spec.getAuthentication() instanceof ConsumedOAuth2AuthenticationSpec oauth2) {
            String resource = oauth2.getResource() != null ? oauth2.getResource()
                    : canonicalResource(endpoint);
            if (oauth2.allowsLoopbackHttpDiscovery() && !SecureUris.isLoopback(endpoint)) {
                // The load checks say so first; this holds whatever built the spec (#1337)
                throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                        + "': allowLoopbackHttpDiscovery is only for an endpoint on the loopback"
                        + " interface (localhost, 127.0.0.0/8, [::1])");
            }
            // No tokenEndpoint: found through the server's Protected Resource Metadata (#1220)
            TokenEndpointDiscovery discovery =
                    oauth2.getTokenEndpoint() == null || oauth2.getTokenEndpoint().isBlank()
                            ? new McpAuthorizationDiscovery(client, endpoint,
                                    issuer(spec.getNamespace(), oauth2,
                                            capability != null ? capability.getBindings() : null),
                                    oauth2.allowsLoopbackHttpDiscovery())
                            : null;
            tokens = new OAuth2TokenManager(spec.getNamespace(), oauth2,
                    capability != null ? capability.getBindings() : null, resource, client,
                    discovery);
        }
        return new RestletUpstreamTransport(client, spec.getNamespace(), endpoint,
                spec.getAuthentication(), ConsumedAuthentication.withBindings(null, bindings),
                tokens, RESTLET_REQUEST_TIMEOUT, protocol(spec, card));
    }

    /**
     * Fails when a name is declared twice across {@code tools}, {@code resources},
     * {@code prompts} and {@code skills}: a step's {@code what: namespace.name} must reach one of
     * them only.
     */
    static void requireDistinctNames(McpClientSpec spec) {
        Map<String, String> kinds = new LinkedHashMap<>();
        Map<String, java.util.Collection<String>> blocks = new LinkedHashMap<>();
        blocks.put("tools", spec.getTools().keySet());
        blocks.put("resources", spec.getResources().keySet());
        blocks.put("prompts", spec.getPrompts().keySet());
        blocks.put("skills", spec.getSkills().keySet());
        blocks.forEach((kind, names) -> {
            for (String name : names) {
                String other = kinds.putIfAbsent(name, kind);
                if (other != null) {
                    throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                            + "' declares '" + name + "' under both " + other + " and " + kind
                            + ": a name is unique across tools, resources, prompts and skills");
                }
            }
        });
    }

    /**
     * Fails when a resource of a URI template subscribes: an upstream subscription names a URI,
     * and which ones a template would need is known only when they are read.
     */
    static void requireFixedSubscriptions(McpClientSpec spec) {
        for (McpClientResourceSpec resource : spec.getResources().values()) {
            if (resource.isSubscribe() && resource.isTemplate()) {
                throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                        + "': resource '" + resource.getName() + "' subscribes, and its uri is a"
                        + " URI template (" + resource.getUri() + "): only a fixed URI can"
                        + " subscribe");
            }
        }
    }

    /**
     * The server card {@code discovery.card} names, read now through the adapter's client: the
     * card gives what the adapter is built with. A card that cannot be read fails the load. The
     * client is started for the read only and stopped once it is done: {@link #start()} starts
     * it again, and a capability rejected later in its load never stops its adapters.
     */
    private static McpServerCards.Card readCard(String namespace, Client client, String url) {
        try {
            client.start();
            return McpServerCards.read(client, namespace, url);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "' cannot read its server card: " + e.getMessage(), e);
        } finally {
            try {
                client.stop();
            } catch (Exception stopFailure) {
                Context.getCurrentLogger().fine("consumes '" + namespace
                        + "': stopping the client after reading its server card failed: "
                        + stopFailure.getMessage());
            }
        }
    }

    /**
     * The revision Restlet is asked to speak: {@code protocolVersion}'s, or, for {@code auto}
     * with a server card, the one the card says the server supports, which spares the probe.
     */
    static String protocol(McpClientSpec spec, McpServerCards.Card card) {
        String declared = spec.protocol();
        switch (declared) {
            case McpClientSpec.PROTOCOL_MODERN:
                return McpProtocol.MODERN_VERSION;
            case McpClientSpec.PROTOCOL_LEGACY:
                return McpProtocol.VERSION;
            case McpClientSpec.PROTOCOL_AUTO:
                break;
            default:
                throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                        + "' protocolVersion must be modern, legacy or auto, not '" + declared
                        + "'");
        }
        if (card != null && !card.versions().isEmpty()) {
            if (card.versions().contains(McpProtocol.MODERN_VERSION)) {
                return McpProtocol.MODERN_VERSION;
            }
            // Restlet offers only VERSION when asked for it: an earlier legacy revision is
            // reached by AUTO, whose legacy handshake offers them all
            if (card.versions().contains(McpProtocol.VERSION)) {
                return McpProtocol.VERSION;
            }
        }
        return McpProtocol.AUTO;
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

    /** The transport to the upstream, for the tests. */
    RestletUpstreamTransport transport() {
        return transport;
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
        McpClientSpec spec = getMcpClientSpec();
        return spec.getTools().containsKey(operationName)
                || spec.getResources().containsKey(operationName)
                || spec.getPrompts().containsKey(operationName)
                || spec.getSkills().containsKey(operationName);
    }

    /** Whether this adapter declares a skill named {@code name}. */
    public boolean declaresSkill(String name) {
        return getMcpClientSpec().getSkills().containsKey(name);
    }

    /** Whether this adapter declares a prompt named {@code name}. */
    public boolean declaresPrompt(String name) {
        return getMcpClientSpec().getPrompts().containsKey(name);
    }

    /**
     * The arguments the declared prompt {@code name} requires, or {@code null} when none is
     * declared under that name.
     */
    public java.util.List<String> requiredPromptArguments(String name) {
        McpClientPromptSpec prompt = getMcpClientSpec().getPrompts().get(name);
        return prompt == null ? null : prompt.getArguments().entrySet().stream()
                .filter(argument -> argument.getValue() != null
                        && argument.getValue().isRequired())
                .map(Map.Entry::getKey).toList();
    }

    /** Whether this adapter declares a resource named {@code name}. */
    public boolean declaresResource(String name) {
        return getMcpClientSpec().getResources().containsKey(name);
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        McpClientToolSpec tool = getMcpClientSpec().getTools().get(operationName);
        if (tool == null) {
            McpClientResourceSpec resource = getMcpClientSpec().getResources().get(operationName);
            if (resource != null) {
                return prepareRead(resource, parameters);
            }
            McpClientSkillSpec skill = getMcpClientSpec().getSkills().get(operationName);
            if (skill != null) {
                return prepareFetch(skill, parameters);
            }
            McpClientPromptSpec prompt = getMcpClientSpec().getPrompts().get(operationName);
            return prompt == null ? null : prepareGet(prompt, parameters);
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
     * A {@code resources/read} of a declared resource: each {@code {variable}} of its URI is filled
     * from the parameter of the same name, percent-encoded as a URI template's simple expansion
     * does (RFC 6570), an escape already in the value kept as it is.
     *
     * @throws IllegalArgumentException when a variable has no value
     */
    private ConsumedInvocation prepareRead(McpClientResourceSpec resource,
            Map<String, Object> parameters) {
        String uri = expand(resource, parameters);
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", uri);
        return new McpReadInvocation(this, UpstreamMethods.RESOURCES_READ, resource.getName(),
                params, ConsumedOperationView.of(resource, null, null),
                ConsumedAuthentication.withBindings(parameters,
                        getCapability() != null ? getCapability().getBindings() : null));
    }

    /** The fetch of a declared skill: the {@code resources/read} of its {@code SKILL.md}. */
    private ConsumedInvocation prepareFetch(McpClientSkillSpec skill,
            Map<String, Object> parameters) {
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", skill.skillUri());
        return new McpReadInvocation(this, UpstreamMethods.RESOURCES_READ, skill.getName(),
                params, ConsumedOperationView.of(skill, null, null),
                ConsumedAuthentication.withBindings(parameters,
                        getCapability() != null ? getCapability().getBindings() : null));
    }

    /** The URI of a read of {@code resource}, its template's variables filled. */
    String expand(McpClientResourceSpec resource, Map<String, Object> parameters) {
        String uri = resource.getUri();
        java.util.regex.Matcher variable =
                McpClientResourceSpec.TEMPLATE_VARIABLE.matcher(uri);
        StringBuilder expanded = new StringBuilder();
        while (variable.find()) {
            Object value = parameters != null ? parameters.get(variable.group(1)) : null;
            if (value instanceof CallerRoot || value == null) {
                throw new IllegalArgumentException("Missing required argument '"
                        + variable.group(1) + "' for MCP resource " + getNamespace() + "."
                        + resource.getName());
            }
            String text = decode(String.valueOf(value));
            if (isDotSegment(text)) {
                throw new IllegalArgumentException("Argument '" + variable.group(1)
                        + "' of MCP resource " + getNamespace() + "." + resource.getName()
                        + " is a dot segment ('.' or '..'), which would leave its URI");
            }
            variable.appendReplacement(expanded,
                    java.util.regex.Matcher.quoteReplacement(encode(text)));
        }
        variable.appendTail(expanded);
        return expanded.toString();
    }

    /**
     * {@code value} percent-encoded but for the unreserved characters of RFC 3986, as a URI
     * template's simple expansion does: a {@code %} is encoded too, so the value reaches the
     * upstream as it was given, once {@link #decode decoded}.
     */
    static String encode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte raw : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int b = raw & 0xFF;
            boolean unreserved = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
                    || (b >= '0' && b <= '9') || b == '-' || b == '.' || b == '_' || b == '~';
            if (unreserved) {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(String.format("%02X", b));
            }
        }
        return encoded.toString();
    }

    /**
     * {@code value} with its valid {@code %XX} escapes decoded (UTF-8), others kept as they are: a
     * value taken from an exposed URI comes encoded, and is encoded once more by {@link #encode}
     * only after this, so it is never encoded twice.
     */
    static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        byte[] raw = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '%' && i + 2 < raw.length && isHex(raw[i + 1]) && isHex(raw[i + 2])) {
                bytes.write(Integer.parseInt(new String(raw, i + 1, 2,
                        java.nio.charset.StandardCharsets.US_ASCII), 16));
                i += 2;
            } else {
                bytes.write(raw[i]);
            }
        }
        return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Whether a value is, or holds, a dot segment ({@code .} or {@code ..} between slashes): an
     * upstream that resolves its URIs as paths would read it as leaving the declared one.
     */
    static boolean isDotSegment(String value) {
        for (String segment : value.split("[/\\\\]", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHex(byte b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    /**
     * A {@code prompts/get} of a declared prompt, with its declared arguments only, each as a
     * string (JSON for a value that is not one), as {@code prompts/get} takes them.
     *
     * @throws IllegalArgumentException when a required argument has no value
     */
    private ConsumedInvocation prepareGet(McpClientPromptSpec prompt,
            Map<String, Object> parameters) {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", prompt.getName());
        ObjectNode arguments = params.putObject("arguments");
        for (McpPromptArgumentSpec argument : prompt.getArguments().values()) {
            Object value = parameters != null ? parameters.get(argument.getName()) : null;
            if (value instanceof CallerRoot) {
                // The caller root is no call parameter (#998)
                value = null;
            }
            if (value == null) {
                if (argument.isRequired()) {
                    throw new IllegalArgumentException("Missing required argument '"
                            + argument.getName() + "' for MCP prompt " + getNamespace() + "."
                            + prompt.getName());
                }
                continue;
            }
            arguments.put(argument.getName(), value instanceof String text ? text
                    : JSON.valueToTree(value).toString());
        }
        return new McpReadInvocation(this, UpstreamMethods.PROMPTS_GET, prompt.getName(), params,
                ConsumedOperationView.of(prompt, null, null),
                ConsumedAuthentication.withBindings(parameters,
                        getCapability() != null ? getCapability().getBindings() : null));
    }

    /**
     * Sends {@code resources/read}, or answers from a read kept, and returns its result. Called
     * inside the client span.
     */
    ConsumedResult readResource(String name, ObjectNode params, ConsumedOperationView view,
            Map<String, Object> templates) {
        KeptRead read = read(name, params, templates);
        return McpReadResult.resource(view, read.result(), read.receivedAt());
    }

    /**
     * Fetches a skill: reads its {@code SKILL.md}, or answers from a read kept, and checks it.
     * Called inside the client span.
     *
     * @throws McpClientException when it is no skill of that name, or not of its pinned version
     */
    ConsumedResult fetchSkill(String name, ObjectNode params, ConsumedOperationView view,
            Map<String, Object> templates) {
        KeptRead read = read(name, params, templates);
        return McpReadResult.skill(view, read.result(), read.receivedAt(), McpSkills.document(
                getNamespace(), getMcpClientSpec().getSkills().get(name), read.result()));
    }

    /** One {@code resources/read}, or a read kept, with when it came. */
    private KeptRead read(String name, ObjectNode params, Map<String, Object> templates) {
        String uri = params.path("uri").asString();
        long now = System.currentTimeMillis();
        // A journaled run reads through its journal, which restores what it read on a restart,
        // maybe long ago: neither the reads kept nor the journal's content mix with the other
        boolean journaled = DurableScope.isJournaled();
        KeptRead kept = journaled ? null : reads.get(uri);
        if (kept != null && kept.expiresAt() > now) {
            return kept;
        }
        long before = generation.get();
        JsonNode result = new UpstreamRead(this, transport, UpstreamMethods.RESOURCES_READ, name,
                params, templates).run();
        if (!journaled && generation.get() == before) {
            keep(uri, result, now);
            if (generation.get() != before) {
                // A change came while it was kept: it may have been dropped before it was
                reads.remove(uri);
            }
        }
        return new KeptRead(result, now, now);
    }

    /** Keeps a read the upstream says is public and fresh for a while, within the bound. */
    private void keep(String uri, JsonNode result, long receivedAt) {
        long ttlMs = result.path("ttlMs").asLong(0);
        if (ttlMs <= 0 || !"public".equals(result.path("cacheScope").asString(null))) {
            reads.remove(uri);
            return;
        }
        if (reads.size() >= MAX_KEPT_READS) {
            reads.values().removeIf(read -> read.expiresAt() <= receivedAt);
            if (reads.size() >= MAX_KEPT_READS) {
                return;
            }
        }
        reads.put(uri, new KeptRead(result, receivedAt, receivedAt + ttlMs));
    }

    /** Sends {@code prompts/get} and returns its result. Called inside the client span. */
    ConsumedResult getPrompt(String name, ObjectNode params, ConsumedOperationView view,
            Map<String, Object> templates) {
        return McpReadResult.prompt(view, new UpstreamRead(this, transport,
                UpstreamMethods.PROMPTS_GET, name, params, templates).run());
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
                UpstreamCall.Asks.of(tool)).run();
        if (result.path("isError").asBoolean(false)) {
            throw new McpClientException("Upstream MCP tool " + getNamespace() + "." + toolName
                    + " reported an error: " + firstText(result));
        }

        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isNull()) {
            validate(toolName, structured);
        }
        if (getMcpClientSpec().getFiles() != null) {
            JsonNode download = downloadDocument(result, getNamespace() + "." + toolName);
            if (download != null) {
                return new McpConsumedResult(view, download, null);
            }
        }
        return selectBody(result, view);
    }

    /**
     * The response document of a result that lists download targets (files extension,
     * experimental), or {@code null} when it lists none: its single target, a URL sent with no
     * credential, as {@code {url, size, mimeType, name, digest, expiresAt}}, the shape an exposed
     * tool's {@code download} reads. The target wins over {@code structuredContent} and the text
     * content, which only describe it. A target that needs the upstream's credential
     * ({@code credentials: include}, a {@code path} under its address) or headers cannot be
     * handed to anyone else, and Ikanos fetches no bytes itself, so it fails the call, as do
     * several targets. Package-private for tests.
     *
     * @param tool the tool, {@code namespace.tool}, named in a failure
     */
    static JsonNode downloadDocument(JsonNode result, String tool) {
        JsonNode downloads = McpFiles.downloadsOf(result);
        if (downloads.isMissingNode() || downloads.isNull()
                || downloads.isArray() && downloads.isEmpty()) {
            return null;
        }
        String failure = "Upstream MCP tool " + tool + " returned ";
        if (!downloads.isArray()) {
            throw new McpClientException(failure + "download targets that are not a list");
        }
        if (downloads.size() > 1) {
            throw new McpClientException(failure + downloads.size() + " download targets; a"
                    + " consumed tool gives one file per call");
        }
        JsonNode target = downloads.get(0);
        if (!target.isObject() || !target.path("url").isString() || target.has("path")) {
            throw new McpClientException(failure + "a download target without a url: one under"
                    + " the upstream's own address (path) is not fetched by Ikanos");
        }
        if (!isPassableUrl(target.path("url").asString())) {
            throw new McpClientException(failure + "a download target whose url is not an"
                    + " absolute https URL (or http on a loopback host)");
        }
        String credentials = target.path("credentials").asString("");
        if ("include".equals(credentials)) {
            throw new McpClientException(failure + "a download target that needs the"
                    + " upstream's credential (credentials: include), which Ikanos does not"
                    + " pass on and does not fetch");
        }
        if (!"omit".equals(credentials)) {
            throw new McpClientException(failure + "a download target whose credentials is"
                    + " neither omit nor include, as the files extension requires");
        }
        JsonNode headers = target.get("headers");
        if (headers != null && !headers.isNull() && !(headers.isObject() && headers.isEmpty())) {
            throw new McpClientException(failure + "a download target that needs headers,"
                    + " which an exposed download target cannot pass on");
        }
        ObjectNode document = JSON.createObjectNode();
        for (String field : List.of("url", "size", "mimeType", "name", "digest", "expiresAt")) {
            if (target.has(field) && !target.get(field).isNull()) {
                document.set(field, target.get(field).deepCopy());
            }
        }
        return document;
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
        if (getMcpClientSpec().getAuthentication() instanceof ConsumedOAuth2AuthenticationSpec o
                && o.allowsLoopbackHttpDiscovery()) {
            // Names the namespace only: no URL, client id or secret
            Context.getCurrentLogger().warning("consumes '" + getNamespace()
                    + "': allowLoopbackHttpDiscovery is on, so authorization server discovery"
                    + " follows http:// URLs on the loopback interface. For local test"
                    + " harnesses only.");
        }
        client.start();
        // Started by the first call, unless discovery verifies the tools now: with discovery
        // off, the upstream may be unreachable when the capability starts
        transport.open();
        McpClientSpec spec = getMcpClientSpec();
        if (spec.isDiscoveryVerify()) {
            discover(spec);
        }
        // Verify has connected, so the era is known; with discovery off, only a declared one
        if (spec.isDiscoveryVerify() ? transport.isLegacy()
                : McpClientSpec.PROTOCOL_LEGACY.equals(spec.getProtocolVersion())) {
            warnOfPerRequestDeclarations(spec);
        }
        startListener();
    }

    /**
     * Warns that a legacy upstream reads none of what Ikanos declares in each request's
     * {@code _meta}: the files extension and the {@code sampling} and {@code roots} opt-ins. It
     * negotiates its capabilities once, at {@code initialize}.
     */
    private void warnOfPerRequestDeclarations(McpClientSpec spec) {
        List<String> declared = new ArrayList<>();
        if (spec.getFiles() != null) {
            declared.add("files");
        }
        spec.getTools().forEach((name, tool) -> {
            if (tool.maySample()) {
                declared.add(name + ".maySample");
            }
            if (tool.mayListRoots()) {
                declared.add(name + ".mayListRoots");
            }
        });
        if (!declared.isEmpty()) {
            Context.getCurrentLogger().warning("consumes '" + getNamespace() + "': the upstream"
                    + " speaks a legacy revision, which reads no capability declared per"
                    + " request, so " + String.join(", ", declared) + " has no effect there");
        }
    }

    /**
     * Whether a download target's {@code url} may be handed on: an absolute {@code https} URL,
     * or {@code http} on a loopback host, as upload targets allow; checked here, so a bad target
     * fails the call however its result is exposed.
     */
    static boolean isPassableUrl(String url) {
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null) {
                return false;
            }
            // The one definition of a loopback host: localhost, 127.0.0.0/8, ::1
            return SecureUris.isHttpsOrLoopback(url);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * {@code discovery: verify}: checks the declared tools, resources, prompts and skills against
     * the upstream, and that it can be listened to when a resource subscribes.
     *
     * @throws IllegalStateException naming every mismatch
     */
    private void discover(McpClientSpec spec) {
        boolean reads = !spec.getResources().isEmpty() || !spec.getPrompts().isEmpty()
                || !spec.getSkills().isEmpty();
        if (spec.isDiscoverySearch()) {
            // Progressive discovery: each declared tool found with the upstream's search
            if (!spec.getTools().isEmpty()) {
                verify(searchTools());
            }
        } else if (!spec.getTools().isEmpty() || !reads) {
            verify(listTools());
        }
        if (!reads) {
            return;
        }
        List<String> problems = new ArrayList<>();
        verifySkills(problems);
        if (transport.isLegacy()) {
            if (!spec.getResources().isEmpty() || !spec.getPrompts().isEmpty()) {
                Context.getCurrentLogger().info("consumes '" + getNamespace() + "': the upstream"
                        + " speaks a legacy revision, whose resources and prompts Restlet's MCP"
                        + " client cannot list: they are checked by their first read or get");
            }
            spec.getResources().values().stream().filter(McpClientResourceSpec::isSubscribe)
                    .forEach(resource -> problems.add("resource '" + resource.getName()
                            + "' subscribes: " + transport.legacyRefusal(
                                    "opens no listen stream")));
        } else {
            verifyResources(problems);
            verifyPrompts(problems);
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("consumes type mcp '" + getNamespace() + "' ("
                    + getEndpoint() + ") failed discovery: " + String.join("; ", problems));
        }
    }

    @Override
    public void stop() throws Exception {
        UpstreamListener stopped = listener.getAndSet(null);
        if (stopped != null) {
            stopped.stop();
        }
        subscribedOnce.set(false);
        transport.stop();
        reads.clear();
        client.stop();
    }

    /**
     * Fetches each declared skill, as a step would, outside any call: it must be there, named as
     * declared, and of its {@code pin} version.
     */
    void verifySkills(List<String> problems) {
        Map<String, Object> templates = ConsumedAuthentication.withBindings(null,
                getCapability() != null ? getCapability().getBindings() : null);
        boolean withCredential =
                ConsumedAuthentication.canRender(getMcpClientSpec().getAuthentication(), templates);
        for (McpClientSkillSpec skill : getMcpClientSpec().getSkills().values()) {
            ObjectNode params = JSON.createObjectNode();
            params.put("uri", skill.skillUri());
            try {
                McpSkills.document(getNamespace(), skill, transport.call(
                        UpstreamMethods.RESOURCES_READ, skill.getName(), params, templates,
                        withCredential));
            } catch (McpClientException e) {
                problems.add(StepOutcomes.NOT_FOUND
                        .equals(e.stepOutcome())
                        ? "skill '" + skill.getName() + "' (" + skill.skillUri()
                                + ") not found upstream"
                        : "skill '" + skill.getName() + "': " + e.getMessage());
            }
        }
    }

    /**
     * Opens the upstream's listen stream when something uses it ({@link #listenFilter()}): it is
     * opened in the background, so a start with {@code discovery: off} does not wait for it.
     */
    void startListener() {
        UpstreamListener.Filter filter = listenFilter();
        if (filter.isEmpty()) {
            return;
        }
        if (McpClientSpec.PROTOCOL_LEGACY.equals(getMcpClientSpec().protocol())) {
            // Declared legacy: no listen stream to open, and nothing relayed is advertised
            Context.getCurrentLogger().info("consumes '" + getNamespace() + "' is declared"
                    + " legacy, which has no listen stream: its changes are not relayed");
            return;
        }
        Map<String, Object> templates = ConsumedAuthentication.withBindings(null,
                getCapability() != null ? getCapability().getBindings() : null);
        if (!ConsumedAuthentication.canRender(getMcpClientSpec().getAuthentication(),
                templates)) {
            // The stream belongs to no call: a credential that needs a call's parameters or a
            // caller's claims cannot go with it, and the upstream would refuse it forever
            Context.getCurrentLogger().warning("consumes '" + getNamespace() + "': its"
                    + " authentication does not render from the bindings alone, so its listen"
                    + " stream is not opened and its changes are not relayed");
            return;
        }
        UpstreamListener started = new UpstreamListener(transport, getNamespace(), filter,
                this::changed);
        UpstreamListener previous = listener.getAndSet(started);
        if (previous != null) {
            previous.stop();
        }
        started.start();
    }

    /** The listen stream, or {@code null}, for the tests. */
    UpstreamListener listener() {
        return listener.get();
    }

    /**
     * What the listen stream asks for: the updates of the resources that subscribe, and the list
     * changes of what an exposed MCP adapter of the capability re-exposes with a {@code call} to
     * this namespace (tools, resources and skills, prompts). Empty when nothing uses it.
     */
    UpstreamListener.Filter listenFilter() {
        McpClientSpec spec = getMcpClientSpec();
        List<String> uris = spec.getResources().values().stream()
                .filter(McpClientResourceSpec::isSubscribe).map(McpClientResourceSpec::getUri)
                .distinct().toList();
        boolean tools = false;
        boolean resources = false;
        boolean prompts = false;
        Capability capability = getCapability();
        if (capability != null && capability.getSpec() != null
                && capability.getSpec().getCapability() != null) {
            String prefix = getNamespace() + ".";
            for (io.ikanos.spec.exposes.ServerSpec exposed
                    : capability.getSpec().getCapability().getExposes()) {
                if (!(exposed instanceof io.ikanos.spec.exposes.mcp.McpServerSpec mcp)) {
                    continue;
                }
                Set<String> declaredReads = new HashSet<>(spec.getResources().keySet());
                declaredReads.addAll(spec.getSkills().keySet());
                tools |= mcp.getTools().values().stream().anyMatch(tool -> tool != null
                        && tool.getCall() != null && names(tool.getCall().getOperation(), prefix,
                                spec.getTools().keySet()));
                resources |= mcp.getResources().values().stream().anyMatch(resource ->
                        resource.getCall() != null && names(resource.getCall().getOperation(),
                                prefix, declaredReads))
                        || mcp.getSkills().values().stream().anyMatch(skill ->
                                names(skill.getCall(), prefix, declaredReads));
                prompts |= mcp.getPrompts().values().stream().anyMatch(prompt ->
                        prompt != null && names(prompt.getCall(), prefix,
                                spec.getPrompts().keySet()));
            }
        }
        return new UpstreamListener.Filter(uris, tools, resources, prompts);
    }

    /** Whether {@code reference} is {@code prefix} and one of {@code declared}. */
    private static boolean names(String reference, String prefix, Set<String> declared) {
        return reference != null && reference.startsWith(prefix)
                && declared.contains(reference.substring(prefix.length()));
    }

    /**
     * Whether a listen stream was acknowledged once: from then on, a read is kept until a change
     * drops it, the first acknowledgement having dropped what was read before the stream.
     */
    boolean subscribedOnce() {
        return subscribedOnce.get();
    }

    /**
     * What a change of the upstream does: what is kept of it is dropped, then the change is
     * relayed to the exposed MCP adapters. A connection that is not the first may have missed
     * changes, so it counts as a change of everything listened to.
     */
    void changed(SubscriptionEvent event) {
        List<UpstreamChange> changes = new ArrayList<>();
        String namespace = getNamespace();
        if (event instanceof SubscriptionEvent.Subscribed) {
            boolean again = subscribedOnce.getAndSet(true);
            generation.incrementAndGet();
            reads.clear();
            transport.methods().clear();
            if (again) {
                refreshOutputSchemas();
                UpstreamListener.Filter filter = listenFilter();
                Set<String> subscribed = new LinkedHashSet<>();
                getMcpClientSpec().getResources().values().stream()
                        .filter(McpClientResourceSpec::isSubscribe)
                        .forEach(resource -> subscribed.add(resource.getName()));
                if (!subscribed.isEmpty()) {
                    changes.add(new UpstreamChange(namespace,
                            UpstreamChange.Kind.RESOURCE_UPDATED, subscribed));
                }
                if (filter.tools()) {
                    changes.add(new UpstreamChange(namespace,
                            UpstreamChange.Kind.TOOLS_LIST_CHANGED, null));
                }
                if (filter.resources()) {
                    changes.add(new UpstreamChange(namespace,
                            UpstreamChange.Kind.RESOURCES_LIST_CHANGED, null));
                }
                if (filter.prompts()) {
                    changes.add(new UpstreamChange(namespace,
                            UpstreamChange.Kind.PROMPTS_LIST_CHANGED, null));
                }
            }
        } else if (event instanceof SubscriptionEvent.ToolsListChanged) {
            transport.methods().clear();
            refreshOutputSchemas();
            changes.add(new UpstreamChange(namespace, UpstreamChange.Kind.TOOLS_LIST_CHANGED,
                    null));
        } else if (event instanceof SubscriptionEvent.ResourcesListChanged) {
            generation.incrementAndGet();
            reads.clear();
            changes.add(new UpstreamChange(namespace, UpstreamChange.Kind.RESOURCES_LIST_CHANGED,
                    null));
        } else if (event instanceof SubscriptionEvent.PromptsListChanged) {
            changes.add(new UpstreamChange(namespace, UpstreamChange.Kind.PROMPTS_LIST_CHANGED,
                    null));
        } else if (event instanceof SubscriptionEvent.ResourceUpdated updated) {
            String uri = updated.uri();
            generation.incrementAndGet();
            reads.keySet().removeIf(kept -> within(kept, uri) || within(uri, kept));
            Set<String> names = new LinkedHashSet<>();
            getMcpClientSpec().getResources().values().stream()
                    .filter(resource -> resource.isSubscribe() && within(uri, resource.getUri()))
                    .forEach(resource -> names.add(resource.getName()));
            if (!names.isEmpty()) {
                changes.add(new UpstreamChange(namespace, UpstreamChange.Kind.RESOURCE_UPDATED,
                        names));
            }
        }
        relay(changes);
    }

    /** Whether {@code uri} is {@code base} or a sub-resource of it, as MCP lets an update be. */
    static boolean within(String uri, String base) {
        return uri.equals(base) || uri.startsWith(base.endsWith("/") ? base : base + "/");
    }

    /** Hands each change to every exposed MCP adapter of the capability. */
    private void relay(List<UpstreamChange> changes) {
        Capability capability = getCapability();
        if (changes.isEmpty() || capability == null || capability.getServerAdapters() == null) {
            return;
        }
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                changes.forEach(mcp::relayUpstreamChange);
            }
        }
    }

    /**
     * Asks the upstream for the completions of an argument of the declared prompt {@code name},
     * or of a variable of the URI template of the declared resource {@code name}
     * ({@code completion/complete}, MCP {@code 2026-07-28} only). Its credential renders from
     * {@code parameters}, which carry the caller's claims as a {@code prompts/get} or read of the
     * same item does, and the bindings. A legacy upstream, whose completions Restlet's client
     * cannot ask for, gets no request: the completion is empty, with a warning logged once.
     *
     * @param argument the upstream argument or variable, and what was typed of it
     * @param context the values of the other arguments, by upstream name
     * @param parameters what the credential renders from, besides the bindings, or {@code null}
     * @return the upstream's {@code completion}: {@code values}, maybe {@code total} and
     *         {@code hasMore}
     * @throws McpClientException when {@code name} is no prompt nor resource template, or when the
     *         upstream fails
     */
    public JsonNode complete(String name, String argument, String value,
            Map<String, String> context, Map<String, Object> parameters) {
        McpClientSpec spec = getMcpClientSpec();
        ObjectNode params = JSON.createObjectNode();
        ObjectNode ref = params.putObject("ref");
        if (spec.getPrompts().containsKey(name)) {
            ref.put("type", "ref/prompt").put("name", name);
        } else if (spec.getResources().containsKey(name)
                && spec.getResources().get(name).isTemplate()) {
            ref.put("type", "ref/resource").put("uri", spec.getResources().get(name).getUri());
        } else {
            throw new McpClientException("consumes '" + getNamespace() + "' declares no prompt"
                    + " nor resource template '" + name + "' to complete");
        }
        params.putObject("argument").put("name", argument).put("value", value);
        if (context != null && !context.isEmpty()) {
            ObjectNode arguments = params.putObject("context").putObject("arguments");
            context.forEach(arguments::put);
        }
        if (transport.isLegacy()) {
            // Completions come with each keystroke: an empty answer, and one warning
            if (!legacyCompletionsWarned.getAndSet(true)) {
                Context.getCurrentLogger().warning("consumes '" + getNamespace()
                        + "' speaks the legacy revision "
                        + transport.negotiatedVersion() + ", whose completions Restlet's MCP"
                        + " client cannot ask for (MCP " + McpProtocol.MODERN_VERSION + " only):"
                        + " its completions are empty");
            }
            ObjectNode empty = JSON.createObjectNode();
            empty.putArray("values");
            empty.put("hasMore", false);
            return empty;
        }
        Map<String, Object> templates = ConsumedAuthentication.withBindings(parameters,
                getCapability() != null ? getCapability().getBindings() : null);
        boolean withCredential =
                ConsumedAuthentication.canRender(spec.getAuthentication(), templates);
        return transport.call(UpstreamMethods.COMPLETION_COMPLETE, name, params, templates,
                withCredential).path("completion");
    }

    /**
     * Checks the declared resources against the upstream's listings: a fixed URI must be listed
     * by {@code resources/list}, or match a template of {@code resources/templates/list}; a URI
     * template must be listed by {@code resources/templates/list}.
     */
    void verifyResources(List<String> problems) {
        Map<String, McpClientResourceSpec> declared = getMcpClientSpec().getResources();
        if (declared.isEmpty()) {
            return;
        }
        Set<String> uris = new HashSet<>();
        listAll(UpstreamMethods.RESOURCES_LIST, "resources")
                .forEach(resource -> uris.add(resource.path("uri").asString()));
        Set<String> templates = new HashSet<>();
        listAll(UpstreamMethods.RESOURCE_TEMPLATES_LIST, "resourceTemplates")
                .forEach(template -> templates.add(template.path("uriTemplate").asString()));
        for (McpClientResourceSpec resource : declared.values()) {
            boolean found = resource.isTemplate() ? templates.contains(resource.getUri())
                    : uris.contains(resource.getUri()) || templates.stream()
                            .anyMatch(template -> matchesTemplate(template, resource.getUri()));
            if (!found) {
                problems.add("resource '" + resource.getName() + "' (" + resource.getUri()
                        + ") not found upstream");
            }
        }
    }

    /**
     * Whether a fixed URI is one of those a URI template's simple variables give, matched as an
     * exposed resource template is ({@code ResourceHandler.matchTemplate}).
     */
    static boolean matchesTemplate(String template, String uri) {
        return template.contains("{")
                && io.ikanos.engine.exposes.mcp.ResourceHandler.matchTemplate(template, uri)
                        != null;
    }

    /**
     * The variables of the URI template of the declared resource {@code name}, or {@code null}
     * when none is declared under that name.
     */
    public java.util.List<String> resourceTemplateVariables(String name) {
        McpClientResourceSpec resource = getMcpClientSpec().getResources().get(name);
        return resource == null ? null : resource.templateVariables();
    }

    /**
     * Checks the declared prompts against {@code prompts/list}: each must be listed, declare only
     * arguments the upstream knows, and declare every argument it requires.
     */
    void verifyPrompts(List<String> problems) {
        Map<String, McpClientPromptSpec> declared = getMcpClientSpec().getPrompts();
        if (declared.isEmpty()) {
            return;
        }
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        listAll(UpstreamMethods.PROMPTS_LIST, "prompts")
                .forEach(prompt -> byName.put(prompt.path("name").asString(), prompt));
        for (McpClientPromptSpec prompt : declared.values()) {
            JsonNode upstream = byName.get(prompt.getName());
            if (upstream == null) {
                problems.add("prompt '" + prompt.getName() + "' not found upstream");
                continue;
            }
            Set<String> known = new HashSet<>();
            for (JsonNode argument : upstream.path("arguments")) {
                String name = argument.path("name").asString();
                known.add(name);
                if (argument.path("required").asBoolean(false)
                        && !prompt.getArguments().containsKey(name)) {
                    problems.add("prompt '" + prompt.getName() + "' does not declare required"
                            + " upstream argument '" + name + "'");
                }
            }
            for (String name : prompt.getArguments().keySet()) {
                if (!known.contains(name)) {
                    problems.add("prompt '" + prompt.getName() + "' declares argument '" + name
                            + "' unknown upstream");
                }
            }
        }
    }

    /**
     * List all upstream tools, following {@code nextCursor}. Stops with an error when a cursor
     * repeats or after {@link #MAX_LIST_PAGES} pages.
     */
    List<JsonNode> listTools() {
        return listAll(UpstreamMethods.TOOLS_LIST, "tools");
    }

    /**
     * {@code discovery: search}: the definitions of the declared tools, each found by a call of the
     * upstream's search meta-tool ({@code discovery.searchTool}) with its name as the query, and
     * kept for the calls of the tool ({@link UpstreamMethods#keepSearched}). The tools the search
     * does not return by their exact name are looked for in one {@code tools/list}: a tool the
     * upstream pins (Ikanos's deferred mode lists it, and leaves it out of its search results) is
     * found there, and called by name. A tool in neither is left out, so {@link #verify} reports
     * it missing. The
     * search answers in {@code structuredContent} (Ikanos: {@code tools}; FastMCP:
     * {@code result}) or in its single text content, as a list or an object holding one.
     *
     * @throws McpClientException when the search fails or answers with an error
     */
    List<JsonNode> searchTools() {
        Searched searched = search();
        transport.methods().keepSearched(searched.found());
        return searched.definitions();
    }

    /**
     * What a search found: the definitions by name, which calls use, and every definition of a
     * declared tool, found by search or in the listing.
     */
    private record Searched(Map<String, JsonNode> found, List<JsonNode> definitions) {
    }

    /** Searches for the declared tools, as {@link #searchTools} does, keeping nothing. */
    private Searched search() {
        McpClientSpec spec = getMcpClientSpec();
        String searchTool = spec.searchTool();
        Map<String, Object> templates = ConsumedAuthentication.withBindings(null,
                getCapability() != null ? getCapability().getBindings() : null);
        // As for listing: a credential that takes its value from a call parameter cannot be
        // rendered here, so the search goes without it rather than with a half-rendered one
        boolean withCredential =
                ConsumedAuthentication.canRender(spec.getAuthentication(), templates);
        Map<String, JsonNode> found = new LinkedHashMap<>();
        for (String name : spec.getTools().keySet()) {
            ObjectNode params = JSON.createObjectNode();
            params.put("name", searchTool);
            params.putObject("arguments").put("query", name);
            JsonNode result = transport.call(UpstreamMethods.TOOLS_CALL, searchTool, params,
                    templates, withCredential);
            if (result.path("isError").asBoolean(false)
                    || !"complete".equals(result.path("resultType").asString("complete"))) {
                throw new McpClientException("Upstream MCP server " + getEndpoint()
                        + " could not search for tool '" + name + "' with " + searchTool + ": "
                        + firstText(result));
            }
            for (JsonNode definition : searchResults(result)) {
                if (name.equals(definition.path("name").asString(null))) {
                    found.put(name, definition);
                    break;
                }
            }
        }
        List<JsonNode> definitions = new ArrayList<>(found.values());
        if (found.size() < spec.getTools().size()) {
            for (JsonNode listed : listTools()) {
                String name = listed.path("name").asString(null);
                if (name != null && spec.getTools().containsKey(name)
                        && !found.containsKey(name)) {
                    definitions.add(listed);
                }
            }
        }
        return new Searched(Map.copyOf(found), List.copyOf(definitions));
    }

    /**
     * The tool definitions a search result lists: {@code structuredContent.tools} (Ikanos's
     * search meta-tool), {@code structuredContent.result} (FastMCP's) or a
     * {@code structuredContent} list; else the same in the single text content, parsed as JSON.
     * Package-private for tests.
     */
    static List<JsonNode> searchResults(JsonNode result) {
        JsonNode listed = definitionsIn(result.get("structuredContent"));
        if (listed == null) {
            JsonNode content = result.path("content");
            if (content.isArray() && content.size() == 1
                    && "text".equals(content.get(0).path("type").asString())) {
                try {
                    listed = definitionsIn(STRICT_JSON.readTree(
                            content.get(0).path("text").asString("")));
                } catch (JacksonException notJson) {
                    listed = null;
                }
            }
        }
        List<JsonNode> definitions = new ArrayList<>();
        if (listed != null) {
            listed.forEach(definition -> {
                if (definition.isObject()) {
                    definitions.add(definition);
                }
            });
        }
        return definitions;
    }

    private static JsonNode definitionsIn(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isArray()) {
            return value;
        }
        for (String field : List.of("tools", "result")) {
            if (value.path(field).isArray()) {
                return value.get(field);
            }
        }
        return null;
    }

    /**
     * Lists all the items of a listing method ({@code tools/list}, {@code resources/list},
     * {@code resources/templates/list}, {@code prompts/list}), following {@code nextCursor}.
     * Stops with an error when a cursor repeats or after {@link #MAX_LIST_PAGES} pages.
     */
    List<JsonNode> listAll(String method, String field) {
        List<JsonNode> items = new ArrayList<>();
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
                        + " returned more than " + MAX_LIST_PAGES + " " + method + " pages");
            }
            ObjectNode params = JSON.createObjectNode();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result = transport.call(method, null, params, templates, withCredential);
            result.path(field).forEach(items::add);
            JsonNode next = result.get("nextCursor");
            cursor = next != null && !next.isNull() && !next.asString().isEmpty()
                    ? next.asString() : null;
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new McpClientException("Upstream MCP server " + getEndpoint()
                        + " repeated " + method + " cursor '" + cursor + "'");
            }
        } while (cursor != null);
        return items;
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
                problems.add(getMcpClientSpec().isDiscoverySearch()
                        ? "tool '" + tool.getName() + "' not found by the upstream's search ("
                                + getMcpClientSpec().searchTool() + ")"
                        : "tool '" + tool.getName() + "' not found upstream (or left out by"
                                + " the MCP client for an invalid x-mcp-header annotation, as"
                                + " it logs)");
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

    /**
     * Compiles again, in the background, the output schemas of the declared tools from a new
     * listing, after the upstream said its tools changed: a schema it changed would otherwise
     * fail every result until a restart. Only with {@code discovery: verify}, which compiled them
     * at start; a tool no longer listed, or whose schema cannot be used, is no longer checked.
     */
    private void refreshOutputSchemas() {
        refreshOutputSchemas(null);
    }

    /**
     * {@link #refreshOutputSchemas()}, then runs {@code done}, if any, once the refresh ended,
     * applied or not.
     */
    private void refreshOutputSchemas(Runnable done) {
        if (!getMcpClientSpec().isDiscoveryVerify()) {
            if (done != null) {
                done.run();
            }
            return;
        }
        long refresh = schemaRefreshes.incrementAndGet();
        Schedulers.boundedElastic().schedule(() -> {
            try {
                if (getMcpClientSpec().isDiscoverySearch()) {
                    applySearch(search(), refresh);
                } else {
                    applyOutputSchemas(listTools(), refresh);
                }
            } catch (RuntimeException e) {
                Context.getCurrentLogger().warning("consumes '" + getNamespace() + "': the"
                        + " output schemas of its tools could not be listed again after a"
                        + " change (" + e.getMessage() + "): the earlier ones stay");
            } finally {
                if (done != null) {
                    done.run();
                }
            }
        });
    }

    /**
     * {@code discovery: search}: searches the declared tools again in the background after the
     * upstream refused a call of a searched tool for its headers. A searched definition has no
     * {@code ttlMs}, and a tools list change reaches the adapter only through a listen stream,
     * which it may not have, so a definition that predates an {@code x-mcp-header} annotation
     * would otherwise fail every call of the tool until a restart. One search at a time.
     * Package-private for tests.
     */
    void searchAgainAfterRefusal() {
        if (searchingAgain.compareAndSet(false, true)) {
            refreshOutputSchemas(() -> searchingAgain.set(false));
        }
    }

    /**
     * Compiles the output schemas of the declared tools from {@code listing}, the answer to
     * refresh {@code refresh}, unless a later refresh started: two refreshes may list at once,
     * and the older listing must not win.
     *
     * @return whether the schemas were replaced
     */
    synchronized boolean applyOutputSchemas(List<JsonNode> listing, long refresh) {
        if (refresh != schemaRefreshes.get()) {
            return false;
        }
        Map<String, Schema> fresh = new HashMap<>();
        for (JsonNode tool : listing) {
            String name = tool.path("name").asString();
            JsonNode outputSchema = tool.get("outputSchema");
            if (getMcpClientSpec().getTools().containsKey(name) && outputSchema != null
                    && outputSchema.isObject()) {
                try {
                    Schema schema = SCHEMAS.getSchema(outputSchema);
                    schema.initializeValidators();
                    fresh.put(name, schema);
                } catch (SchemaException | IllegalArgumentException | IllegalStateException e) {
                    Context.getCurrentLogger().warning("MCP tool " + getNamespace() + "." + name
                            + " has an unusable outputSchema now (" + e.getMessage()
                            + "): its results are not checked");
                }
            }
        }
        outputSchemas.keySet().retainAll(fresh.keySet());
        outputSchemas.putAll(fresh);
        return true;
    }

    /**
     * Keeps the definitions a search found again and compiles their output schemas, unless a
     * later refresh started: an older search must not replace the definitions calls use.
     */
    private synchronized void applySearch(Searched searched, long refresh) {
        if (refresh == schemaRefreshes.get()) {
            transport.methods().keepSearched(searched.found());
            applyOutputSchemas(searched.definitions(), refresh);
        }
    }

    /** The latest refresh of the output schemas; also the next refresh's number. */
    long schemaRefreshes() {
        return schemaRefreshes.get();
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
