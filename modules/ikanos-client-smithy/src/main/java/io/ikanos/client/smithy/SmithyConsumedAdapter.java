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
package io.ikanos.client.smithy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import io.opentelemetry.api.common.AttributeKey;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Protocol;
import org.restlet.ext.smithy.SmithyClientAdapter;
import software.amazon.smithy.aws.traits.auth.SigV4Trait;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.aws.client.auth.scheme.sigv4.SigV4AuthScheme;
import software.amazon.smithy.java.aws.client.core.settings.RegionSetting;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientProtocolFactory;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.client.core.ProtocolSettings;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeOption;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.error.TransportException;
import software.amazon.smithy.java.client.core.error.TransportSocketTimeout;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.core.interceptors.ResponseHook;
import software.amazon.smithy.java.client.http.HttpContext;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.EventStreamReader;
import software.amazon.smithy.java.core.serde.event.EventStreamWriter;
import software.amazon.smithy.java.dynamicclient.DocumentException;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.dynamicschemas.SchemaConverter;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.ModifiableHttpRequest;
import software.amazon.smithy.java.retries.api.RetryStrategy;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.ServiceIndex;
import software.amazon.smithy.model.knowledge.TopDownIndex;
import software.amazon.smithy.model.loader.ModelAssembler;
import software.amazon.smithy.model.shapes.MapShape;
import software.amazon.smithy.model.shapes.MemberShape;
import software.amazon.smithy.model.shapes.OperationShape;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.Shape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.shapes.ShapeType;
import software.amazon.smithy.model.shapes.StructureShape;
import software.amazon.smithy.model.shapes.UnionShape;
import software.amazon.smithy.model.traits.DefaultTrait;
import software.amazon.smithy.model.traits.ErrorTrait;
import software.amazon.smithy.model.traits.HttpErrorTrait;
import software.amazon.smithy.model.traits.ReadonlyTrait;
import software.amazon.smithy.model.traits.RequiredTrait;
import software.amazon.smithy.model.traits.StreamingTrait;
import software.amazon.smithy.model.traits.Trait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedInvocation.ClientSpanDescriptor;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.contract.ContractClientAdapter;
import io.ikanos.engine.consumes.contract.ContractInvocation;
import io.ikanos.engine.consumes.contract.ContractRequest;
import io.ikanos.engine.consumes.contract.ContractResult;
import io.ikanos.engine.consumes.contract.UnionChoices;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.consumes.oauth2.OAuth2RetryFilter;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.consumes.tunnel.Tunnel;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.consumes.smithy.SmithyOperationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.BinarySize;

/**
 * The {@code consumes: type: smithy} adapter: operations of a service described by a local
 * Smithy model, called with smithy-java's {@link DynamicClient} (no generated code) in the
 * service's own protocol, through Restlet's {@link SmithyClientAdapter} transport.
 *
 * <p>When the capability loads, the model files are assembled (with the prelude and the trait
 * definitions on the class path), the service, its protocol and every operation are resolved, and
 * every input is matched to a member of the operation's input structure by its {@code wireName}
 * path; a required member (of the input structure, or of a nested structure an input enters)
 * that no required input or input with a default fills is refused. {@code baseUri} is the
 * endpoint: any endpoint rule set of the model is ignored.</p>
 *
 * <p>A call writes the inputs into the input structure ({@link ContractRequest}), by member name,
 * and returns the output structure as the result document. A modeled error fails with its
 * {@code @httpError} status (400 for a client error without one, 502 for a server error), an
 * unmodeled error with the HTTP status received; a call that has not ended, body included, within
 * {@code timeoutMs} fails with 504.</p>
 *
 * <p>With {@code oauth2}, the adapter's Restlet client applies the credential to each request
 * through {@link ConsumedAuthentication}, and a {@code 401} renews the token and sends the request
 * once more when its body can be sent again ({@link OAuth2RetryFilter}), as on a consumed HTTP
 * adapter (#1218, #1295).</p>
 *
 * <p>An event stream (a {@code @streaming} union member) is read or written whole, so that a call
 * still has one result. An output event stream is read until the service ends it, within
 * {@code timeoutMs}, at most {@link #MAX_EVENTS} events and {@link #MAX_EVENT_BYTES} bytes of
 * event JSON (past either the stream is cancelled and the call fails with 502): the member
 * becomes an array of the events, each keyed by its union member. A modeled error event fails
 * the call as a modeled error does. An input event stream is filled by one {@code type: array}
 * input whose {@code wireName} is the member, each element sent as one event, on its own virtual
 * thread, then the stream is ended. A streaming blob is refused at load.</p>
 */
public class SmithyConsumedAdapter extends ContractClientAdapter {

    static final AttributeKey<String> ATTR_RPC_SYSTEM = AttributeKey.stringKey("rpc.system");
    static final AttributeKey<String> ATTR_RPC_SERVICE = AttributeKey.stringKey("rpc.service");
    static final AttributeKey<String> ATTR_RPC_METHOD = AttributeKey.stringKey("rpc.method");
    static final AttributeKey<String> ATTR_PROTOCOL = AttributeKey.stringKey("smithy.protocol");

    /** Largest reason taken from an upstream error message. */
    static final int MAX_REASON = 200;

    /** Most events an output event stream may carry. */
    static final int MAX_EVENTS = 10_000;

    /** Most bytes of event JSON (UTF-8) an output event stream may carry: the engine's cap. */
    static final long MAX_EVENT_BYTES = BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    /** How long breaking an input event stream may wait for room in its queue. */
    static final Duration ABORT_WAIT = Duration.ofSeconds(1);

    /** The header that makes smithy-java's SigV4 signer sign an input event stream. */
    static final String CONTENT_SHA256 = "x-amz-content-sha256";

    /** Its value for an event stream, whose events are then signed one by one. */
    static final String STREAMING_EVENTS = "STREAMING-AWS4-HMAC-SHA256-EVENTS";

    /** The client protocols on the class path, by protocol trait. */
    private static final Map<ShapeId, ClientProtocolFactory<Trait>> PROTOCOLS = protocols();

    /**
     * One operation, ready to call: {@code inputSchema} guides the conversion of the request tree;
     * {@code inputEvents} and {@code outputEvents} name the event stream members, if any, and
     * {@code errorEvents} the members of the output event union that are modeled errors.
     */
    record Operation(String name, SmithyOperationSpec spec, OperationShape shape,
            Schema inputSchema, ConsumedOperationView view, boolean readOnly, String inputEvents,
            String outputEvents, Map<String, Schema> errorEvents) {

        Operation(String name, SmithyOperationSpec spec, OperationShape shape, Schema inputSchema,
                ConsumedOperationView view, boolean readOnly) {
            this(name, spec, shape, inputSchema, view, readOnly, null, null, Map.of());
        }
    }

    /**
     * The input of one call: the input structure, and for an operation with an input event
     * stream, its other members and the events, which each call sends on a new stream.
     */
    record CallInput(Document document, Map<String, Document> members,
            List<StructDocument> events) {

        /** @return the input structure, with the events sent on {@code stream} */
        Document with(Operation operation, EventStream<StructDocument> stream, ShapeId service) {
            Map<String, Document> all = new LinkedHashMap<>(members);
            Schema member = operation.inputSchema().member(operation.inputEvents());
            all.put(operation.inputEvents(), Document.of(member, stream));
            return StructDocument.of(operation.inputSchema(), Document.of(all), service);
        }
    }

    /** An {@code awsSigV4} credential, resolved from the bindings. */
    record SigV4(String accessKeyId, String secretAccessKey, String sessionToken, String region,
            String service) {

        @Override
        public String toString() {
            return "SigV4[region=" + region + ", service=" + service + "]";
        }
    }

    private final String baseUri;
    private final Model model;
    private final ServiceShape service;
    private final ShapeId protocolId;
    private final ClientProtocol<?, ?> protocol;
    private final SigV4 sigV4;
    private final Map<String, Operation> operations;
    /** {@link #MAX_EVENT_BYTES}, lowered by tests. */
    private volatile long maxEventBytes = MAX_EVENT_BYTES;
    private volatile DynamicClient client;
    private volatile Client restletClient;

    public SmithyConsumedAdapter(Capability capability, SmithyClientSpec spec,
            Map<String, Tunnel> tunnels) {
        super(capability, spec, tunnels);
        this.baseUri = resolveUri("baseUri", spec.getBaseUri());
        if (this.baseUri == null || this.baseUri.isBlank()) {
            throw new IllegalArgumentException(where() + " requires baseUri");
        }
        this.model = loadModel(spec.getModel());
        this.service = findService(spec.getService());
        this.protocolId = findProtocol(spec.getProtocol());
        SchemaConverter converter = new SchemaConverter(model);
        this.protocol = PROTOCOLS.get(protocolId).createProtocol(ProtocolSettings.builder()
                .service(service.getId()).serviceVersion(service.getVersion())
                .serviceSchema(converter.getSchema(service)).build(),
                ServiceIndex.of(model).getProtocols(service).get(protocolId));
        this.sigV4 = credentials(spec.getAuthentication());
        Map<String, Operation> built = new LinkedHashMap<>();
        for (SmithyOperationSpec operation : spec.getOperations().values()) {
            built.put(operation.getName(), buildOperation(operation, converter));
        }
        this.operations = Collections.unmodifiableMap(built);
        initTokenManager(this.baseUri, clientContext());
    }

    /** @return the resolved base URI */
    public String getBaseUri() {
        return baseUri;
    }

    Model model() {
        return model;
    }

    ServiceShape service() {
        return service;
    }

    ShapeId protocolId() {
        return protocolId;
    }

    Map<String, Operation> operations() {
        return operations;
    }

    void maxEventBytes(long bytes) {
        this.maxEventBytes = bytes;
    }

    SigV4 sigV4() {
        return sigV4;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<ShapeId, ClientProtocolFactory<Trait>> protocols() {
        Map<ShapeId, ClientProtocolFactory<Trait>> factories = new HashMap<>();
        for (ClientProtocolFactory factory : ServiceLoader.load(ClientProtocolFactory.class,
                ClientProtocolFactory.class.getClassLoader())) {
            factories.putIfAbsent(factory.id(), factory);
        }
        return Collections.unmodifiableMap(factories);
    }

    /** Assembles the model files, with the prelude and the trait definitions on the class path. */
    private Model loadModel(List<String> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException(where() + " requires model");
        }
        ClassLoader loader = SmithyConsumedAdapter.class.getClassLoader();
        ModelAssembler assembler = Model.assembler(loader).discoverModels(loader);
        for (String file : files) {
            Path path = contractPath("model", file);
            String text = new String(readContract("model", file), StandardCharsets.UTF_8);
            String name = path.toString();
            // The assembler tells IDL from JSON AST by the extension
            if (!name.endsWith(".json") && !name.endsWith(".smithy")) {
                name = text.stripLeading().startsWith("{") ? name + ".json" : name + ".smithy";
            }
            assembler.addUnparsedModel(name, text);
        }
        try {
            return assembler.assemble().unwrap();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(where() + " model " + files
                    + " is not a valid Smithy model: " + bounded(e.getMessage(), 300), e);
        }
    }

    private ServiceShape findService(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException(where() + " requires service");
        }
        ShapeId shapeId;
        try {
            shapeId = ShapeId.from(id);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(where() + " service '" + id
                    + "' is not a shape ID (namespace#Name)", e);
        }
        return model.getShape(shapeId).flatMap(Shape::asServiceShape)
                .orElseThrow(() -> new IllegalArgumentException(where()
                        + " model defines no service '" + id + "'"));
    }

    /**
     * The declared protocol, or the service's only one, which must have a client codec on the
     * class path. A protocol is declared by shape ID or by name ({@code restJson1}).
     */
    ShapeId findProtocol(String declared) {
        Set<ShapeId> traits = ServiceIndex.of(model).getProtocols(service).keySet();
        ShapeId chosen = null;
        if (declared != null && !declared.isBlank()) {
            for (ShapeId trait : traits) {
                if (trait.toString().equals(declared) || trait.getName().equals(declared)) {
                    chosen = trait;
                }
            }
            if (chosen == null) {
                throw new IllegalArgumentException(where() + " service '" + service.getId()
                        + "' declares no protocol '" + declared + "' (it declares "
                        + new TreeSet<>(traits) + ")");
            }
        } else if (traits.size() == 1) {
            chosen = traits.iterator().next();
        } else if (traits.isEmpty()) {
            throw new IllegalArgumentException(where() + " service '" + service.getId()
                    + "' declares no protocol trait");
        } else {
            throw new IllegalArgumentException(where() + " service '" + service.getId()
                    + "' declares several protocols " + new TreeSet<>(traits)
                    + ": declare protocol");
        }
        if (!PROTOCOLS.containsKey(chosen)) {
            throw new IllegalArgumentException(where() + " protocol '" + chosen
                    + "' has no smithy-java client codec on the class path");
        }
        return chosen;
    }

    /** Resolves an {@code awsSigV4} credential; checks that another one can be sent as headers. */
    private SigV4 credentials(AuthenticationSpec authentication) {
        if (authentication == null) {
            return null;
        }
        if (!(authentication instanceof AwsSigV4AuthenticationSpec spec)) {
            credentialHeaders();
            return null;
        }
        String prefix = "authentication.";
        String accessKeyId = required(prefix + "accessKeyId", spec.getAccessKeyId());
        String secret = required(prefix + "secretAccessKey",
                Secrets.password(spec.getSecretAccessKey()));
        String token = spec.getSessionToken() != null
                ? resolve(prefix + "sessionToken", spec.getSessionToken()) : null;
        String region = required(prefix + "region", spec.getRegion());
        String name = spec.getService();
        if (name == null || name.isBlank()) {
            // The signing name of the model's @sigv4 trait, else the HTTP adapter's default
            name = service.getTrait(SigV4Trait.class).map(SigV4Trait::getName)
                    .orElse(AwsSigV4AuthenticationSpec.DEFAULT_SERVICE);
        }
        return new SigV4(accessKeyId, secret, token != null && !token.isBlank() ? token : null,
                region, resolve(prefix + "service", name));
    }

    private String required(String field, String template) {
        String value = template != null ? resolve(field, template) : null;
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(where() + " " + field + " is empty");
        }
        return value;
    }

    Operation buildOperation(SmithyOperationSpec spec, SchemaConverter converter) {
        String where = where() + " operation '" + spec.getName() + "'";
        OperationShape shape = findOperation(where, spec.getOperation());
        StructureShape input = model.expectShape(shape.getInputShape(), StructureShape.class);
        StructureShape output = model.expectShape(shape.getOutputShape(), StructureShape.class);
        String inputEvents = eventStream(where, "input", input);
        String outputEvents = eventStream(where, "output", output);
        checkInputs(where, spec, input, inputEvents);
        boolean readOnly = shape.hasTrait(ReadonlyTrait.class);
        checkReadOnly(spec.getName(), readOnly, false);
        boolean effective = spec.getReadOnly() != null ? spec.getReadOnly() : readOnly;
        Map<String, Schema> errorEvents = new LinkedHashMap<>();
        if (outputEvents != null) {
            UnionShape union = model.expectShape(output.getMember(outputEvents).orElseThrow()
                    .getTarget(), UnionShape.class);
            for (MemberShape member : union.members()) {
                Shape target = model.expectShape(member.getTarget());
                if (target.hasTrait(ErrorTrait.class)) {
                    errorEvents.put(member.getMemberName(), converter.getSchema(target));
                }
            }
        }
        return new Operation(spec.getName(), spec, shape, converter.getSchema(input), view(spec),
                effective, inputEvents, outputEvents, Collections.unmodifiableMap(errorEvents));
    }

    /**
     * The member of a structure that is an event stream (a {@code @streaming} union), or
     * {@code null}; refuses a streaming blob (as S3 {@code GetObject}), which does not fit one
     * JSON document per call.
     */
    String eventStream(String where, String kind, StructureShape structure) {
        String events = null;
        for (MemberShape member : structure.members()) {
            Shape target = model.expectShape(member.getTarget());
            if (!target.hasTrait(StreamingTrait.class)) {
                continue;
            }
            if (!(target instanceof UnionShape)) {
                throw new IllegalArgumentException(where + " has the streaming " + kind
                        + " member '" + member.getMemberName() + "' (@streaming blob): streaming"
                        + " blobs are not supported");
            }
            events = member.getMemberName();
        }
        return events;
    }

    /** An operation of the service, by shape name or by full shape ID. */
    OperationShape findOperation(String where, String reference) {
        if (reference == null || reference.isBlank()) {
            throw new IllegalArgumentException(where + " requires operation");
        }
        Set<OperationShape> contained = TopDownIndex.of(model).getContainedOperations(service);
        for (OperationShape operation : contained) {
            if (reference.contains("#") ? operation.getId().toString().equals(reference)
                    : operation.getId().getName().equals(reference)) {
                return operation;
            }
        }
        throw new IllegalArgumentException(where + " targets '" + reference
                + "', which is no operation of service '" + service.getId() + "'");
    }

    /**
     * Checks that each input's {@code wireName} path resolves in the input structure (members of
     * structures and unions, keys of maps), that no two inputs set different members of one
     * union, and that each required member without a default is filled by an input that always
     * has a value (a required input, or one with a default): the members of the input structure,
     * and those of each nested structure an input path enters.
     */
    void checkInputs(String where, SmithyOperationSpec spec, StructureShape input,
            String events) {
        List<List<String>> filled = new ArrayList<>();
        Map<List<String>, StructureShape> entered = new LinkedHashMap<>();
        entered.put(List.of(), input);
        UnionChoices unions = new UnionChoices(where);
        for (InputParameterSpec parameter : spec.getInputParameters()) {
            List<String> path = ContractRequest.path(parameter);
            if (path.get(0).equals(events)) {
                // The whole stream, one event per element: never a path into one event
                if (path.size() > 1 || !"array".equals(parameter.getType())) {
                    throw new IllegalArgumentException(where + " input '" + parameter.getName()
                            + "' targets '" + String.join(".", path) + "' in the event stream '"
                            + events + "': an input fills the whole stream, with type array,"
                            + " one event per element");
                }
            }
            if (!validPath(input, path, parameter.getName(), unions, entered)) {
                throw new IllegalArgumentException(where + " input '" + parameter.getName()
                        + "' targets '" + String.join(".", path)
                        + "', which does not resolve in the input structure '" + input.getId()
                        + "'");
            }
            // An optional input without a default is left out when it has no value
            if (parameter.isRequired() || parameter.getDefaultValue() != null) {
                filled.add(path);
            }
        }
        List<String> uncovered = new ArrayList<>();
        for (Map.Entry<List<String>, StructureShape> structure : entered.entrySet()) {
            List<String> prefix = structure.getKey();
            for (MemberShape member : structure.getValue().members()) {
                if (member.hasTrait(RequiredTrait.class) && !member.hasTrait(DefaultTrait.class)
                        && !fills(filled, prefix, member.getMemberName())) {
                    List<String> path = new ArrayList<>(prefix);
                    path.add(member.getMemberName());
                    uncovered.add(String.join(".", path));
                }
            }
        }
        if (!uncovered.isEmpty()) {
            throw new IllegalArgumentException(where + " requires member(s) " + uncovered
                    + " of '" + input.getId() + "', which no required input or input with a"
                    + " default fills");
        }
    }

    /** Whether one of the paths goes through the member {@code name} of the value at prefix. */
    static boolean fills(List<List<String>> paths, List<String> prefix, String name) {
        for (List<String> path : paths) {
            if (path.size() > prefix.size() && path.subList(0, prefix.size()).equals(prefix)
                    && path.get(prefix.size()).equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a path resolves in the input structure; each union member it sets is reported to
     * {@code unions}, under the path of the union value, and each structure it goes through is
     * added to {@code entered}, under the path of the structure value.
     */
    boolean validPath(StructureShape input, List<String> path, String name, UnionChoices unions,
            Map<List<String>, StructureShape> entered) {
        Shape current = input;
        for (int i = 0; i < path.size(); i++) {
            String segment = path.get(i);
            MemberShape member;
            if (current instanceof UnionShape union) {
                member = union.getMember(segment).orElse(null);
                if (member != null) {
                    unions.choose(name, path.subList(0, i), union.getId().getName(), segment);
                }
            } else if (current instanceof StructureShape structure) {
                entered.putIfAbsent(List.copyOf(path.subList(0, i)), structure);
                member = structure.getMember(segment).orElse(null);
            } else if (current instanceof MapShape map) {
                member = map.getValue();
            } else {
                member = null;
            }
            if (member == null) {
                return false;
            }
            current = model.expectShape(member.getTarget());
        }
        return true;
    }

    @Override
    protected boolean contractReadOnly(String operationName) {
        Operation operation = operations != null ? operations.get(operationName) : null;
        return operation != null && operation.shape().hasTrait(ReadonlyTrait.class);
    }

    @Override
    public void start() throws Exception {
        startTokenClient();
        Client created = newRestletClient(baseUri, clientContext(),
                List.of(Protocol.HTTP, Protocol.HTTPS));
        created.start();
        try {
            DynamicClient.Builder builder = DynamicClient.builder().model(model)
                    .serviceId(service.getId()).protocol(protocol)
                    .transport(new CallerTransport(created)).endpoint(baseUri)
                    // One attempt per call, within timeoutMs, as for the other consumes types
                    .retryStrategy(RetryStrategy.noRetries());
            if (sigV4 != null) {
                AwsCredentialsIdentity identity = sigV4.sessionToken() != null
                        ? AwsCredentialsIdentity.create(sigV4.accessKeyId(),
                                sigV4.secretAccessKey(), sigV4.sessionToken())
                        : AwsCredentialsIdentity.create(sigV4.accessKeyId(),
                                sigV4.secretAccessKey());
                builder.putSupportedAuthSchemes(new SigV4AuthScheme(sigV4.service()))
                        .addIdentityResolver(IdentityResolver.of(identity))
                        .putConfig(RegionSetting.REGION, sigV4.region())
                        // Signed whatever auth traits the model declares
                        .authSchemeResolver(params -> List.of(new AuthSchemeOption(SigV4Trait.ID)));
            } else {
                // The credential travels as headers, added to each request
                builder.authSchemeResolver(AuthSchemeResolver.NO_AUTH);
            }
            this.client = builder.build();
            this.restletClient = created;
        } catch (RuntimeException e) {
            created.stop();
            throw e;
        }
    }

    @Override
    public void stop() throws Exception {
        DynamicClient dynamic = client;
        client = null;
        if (dynamic != null) {
            dynamic.close();
        }
        Client created = restletClient;
        restletClient = null;
        try {
            if (created != null) {
                created.stop();
            }
        } finally {
            stopTokenClient();
        }
    }

    /** @return a new context of the adapter's Restlet client */
    Context clientContext() {
        Context context = ConsumedAuthentication.clientContext(
                getContractSpec().getAuthentication());
        // smithy-java answers redirects itself: a followed one would lose the signature
        context.getParameters().set("followRedirects", "false");
        return context;
    }

    @Override
    protected Client createClient(Context context, List<Protocol> protocols) {
        OAuth2TokenManager tokens = getTokenManager();
        if (tokens == null) {
            return super.createClient(context, protocols);
        }
        return new OAuth2Client(context, protocols, tokens, request -> ConsumedAuthentication
                .apply(getContractSpec().getAuthentication(), tokens, null, request,
                        request.getResourceRef().toString(), bindings()));
    }

    /**
     * The Restlet client of an {@code oauth2} adapter: it applies the credential to each request
     * smithy-java sends, then sends it through an {@link OAuth2RetryFilter}, which renews the
     * token and sends the request once more after a {@code 401}.
     */
    static final class OAuth2Client extends Client {

        private final Restlet retrying;
        private final Consumer<Request> credential;

        /**
         * @param credential puts the current token on a request
         */
        OAuth2Client(Context context, List<Protocol> protocols, OAuth2TokenManager tokens,
                Consumer<Request> credential) {
            super(context, protocols);
            this.credential = credential;
            this.retrying = new OAuth2RetryFilter(new Restlet() {
                @Override
                public void handle(Request request, Response response) {
                    send(request, response);
                }
            }, tokens);
        }

        private void send(Request request, Response response) {
            super.handle(request, response);
        }

        @Override
        public void handle(Request request, Response response) {
            credential.accept(request);
            retrying.handle(request, response);
        }
    }

    /**
     * Restlet's transport, for the caller of the thread that sends: it hands each request to a
     * thread of its own, where the client could not tell whose token {@code propagation: exchange}
     * trades (#1631). So each request goes through a view of the client that remembers it.
     */
    static final class CallerTransport implements ClientTransport<HttpRequest, HttpResponse> {

        private final Client client;
        private final SmithyClientAdapter adapter;

        CallerTransport(Client client) {
            this.client = client;
            this.adapter = new SmithyClientAdapter(client);
        }

        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return adapter.messageExchange();
        }

        @Override
        public HttpResponse send(software.amazon.smithy.java.context.Context context,
                HttpRequest request) {
            LiveCaller caller = LiveCaller.current();
            return caller == null ? adapter.send(context, request)
                    : new SmithyClientAdapter(new CallerClient(client, caller))
                            .send(context, request);
        }

        @Override
        public void close() {
            adapter.close();
        }
    }

    /** {@code next}, for one caller; its life is the owner's of {@code next}. */
    private static final class CallerClient extends Client {

        private final Client next;
        private final LiveCaller caller;

        private CallerClient(Client next, LiveCaller caller) {
            // No protocol: no connector of its own
            super(next.getContext(), List.of());
            this.next = next;
            this.caller = caller;
        }

        @Override
        public boolean isStarted() {
            return next.isStarted();
        }

        @Override
        public synchronized void start() {
            // next is the adapter's to start
        }

        @Override
        public synchronized void stop() {
            // next is the adapter's to stop
        }

        @Override
        public void handle(Request request, Response response) {
            LiveCaller.runAs(caller, () -> next.handle(request, response));
        }
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        Operation operation = operations.get(operationName);
        if (operation == null) {
            return null;
        }
        String where = getNamespace() + "." + operationName;
        ContractRequest request = ContractRequest.build(operation.spec().getInputParameters(),
                parameters, where);
        CallInput input = callInput(operation, request.tree(), where);
        String method = operation.shape().getId().getName();
        Map<AttributeKey<String>, String> attributes = new LinkedHashMap<>();
        attributes.put(ATTR_RPC_SYSTEM, "smithy");
        attributes.put(ATTR_RPC_SERVICE, service.getId().toString());
        attributes.put(ATTR_RPC_METHOD, method);
        attributes.put(ATTR_PROTOCOL, protocolId.toString());
        return new ContractInvocation(getNamespace(), operation.view(),
                new ClientSpanDescriptor(method, baseUri), attributes,
                () -> execute(operation, input));
    }

    /** The input structure, typed by its schema; a value of the wrong type is refused here. */
    Document input(Operation operation, JsonNode tree, String where) {
        return callInput(operation, tree, where).document();
    }

    /**
     * The input of a call, typed by its schema, events included; a value of the wrong type, or an
     * event that is not exactly one member of the event union, is refused here.
     */
    CallInput callInput(Operation operation, JsonNode tree, String where) {
        try {
            List<StructDocument> events = null;
            if (operation.inputEvents() != null && tree instanceof ObjectNode object) {
                JsonNode given = object.remove(operation.inputEvents());
                Schema member = operation.inputSchema().member(operation.inputEvents());
                events = new ArrayList<>();
                if (given != null) {
                    for (JsonNode element : given) {
                        events.add(event(member, element));
                    }
                }
            }
            Document members = SmithyDocuments.toDocument(tree, operation.inputSchema());
            Document document = StructDocument.of(operation.inputSchema(), members,
                    service.getId());
            return new CallInput(document, events != null ? members.asStringMap() : null,
                    events);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid input for " + where + ": "
                    + bounded(e.getMessage(), MAX_REASON), e);
        }
    }

    /** One input event: an object with exactly one member of the event union. */
    StructDocument event(Schema member, JsonNode element) {
        if (!element.isObject() || element.size() != 1) {
            throw new IllegalArgumentException("an event must be an object with exactly one"
                    + " member of '" + member.memberTarget().id().getName() + "', got "
                    + bounded(element.toString(), 80));
        }
        String name = element.propertyNames().iterator().next();
        if (member.member(name) == null) {
            throw new IllegalArgumentException("'" + name + "' is no event of '"
                    + member.memberTarget().id().getName() + "'");
        }
        // Built as smithy-java builds the events it reads: the member's schema, as a union
        return SmithyDocuments.toDocument(element, member)
                .asShape(SchemaConverter.createDocumentBuilder(member, service.getId()));
    }

    ConsumedResult execute(Operation operation, Document input) {
        return execute(operation, new CallInput(input, null, null));
    }

    ConsumedResult execute(Operation operation, CallInput input) {
        DynamicClient dynamic = client;
        if (dynamic == null) {
            throw new IllegalStateException(where() + " is not started");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (sigV4 == null) {
            headers.putAll(credentialHeaders());
        }
        headers.putAll(staticHeaders());
        if (getTokenManager() != null) {
            // The oauth2 token owns Authorization: a static one would be written over it
            headers.keySet().removeIf("Authorization"::equalsIgnoreCase);
        }
        headers.putAll(traceHeaders());
        if (sigV4 != null && operation.inputEvents() != null) {
            // Signs the request with the payload hash of the AWS SDKs, then each event
            headers.put(CONTENT_SHA256, STREAMING_EVENTS);
        }
        CallStreams streams = new CallStreams();
        CallHeaders call = new CallHeaders(headers, streams);
        int timeout = operation.spec().timeoutMillis();
        // The transport aborts the request when no response head arrives within timeoutMs
        RequestOverrideConfig override = RequestOverrideConfig.builder().addInterceptor(call)
                .putConfig(HttpContext.HTTP_REQUEST_TIMEOUT, Duration.ofMillis(timeout)).build();
        String name = operation.shape().getId().getName();
        // The body is read after the head: the whole call, events included, on a virtual thread
        // that keeps the trace context of the client span, and the caller, is bounded by timeoutMs
        Callable<JsonNode> dynamicCall = () -> call(dynamic, operation, input, override, streams);
        FutureTask<JsonNode> task = new FutureTask<>(
                io.opentelemetry.context.Context.current().wrap(LiveCaller.carry(dynamicCall)));
        Thread.ofVirtual().name("ikanos-smithy-" + name).start(task);
        try {
            JsonNode output = task.get(timeout, TimeUnit.MILLISECONDS);
            return ContractResult.success(operation.view(), output, true);
        } catch (TimeoutException e) {
            task.cancel(true);
            streams.cancel(e);
            return timedOut(operation, timeout, e);
        } catch (InterruptedException e) {
            task.cancel(true);
            streams.cancel(e);
            Thread.currentThread().interrupt();
            return ContractResult.failure(operation.view(), 0, "The Smithy call was interrupted",
                    e, null);
        } catch (ExecutionException e) {
            // With oauth2, a token that could not be obtained: the request was not sent
            rethrowTokenUnavailable(e.getCause());
            if (e.getCause() instanceof ErrorEvent event) {
                return modeledFailure(operation, event.schema(), event.getMessage(), event);
            }
            if (e.getCause() instanceof EventStreamFailure failure) {
                return ContractResult.failure(operation.view(), 502, failure.getMessage(),
                        failure.getCause() != null ? failure.getCause() : failure, null);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                return failure(operation, call, timeout, failure);
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            return failure(operation, call, timeout, new IllegalStateException(e.getCause()));
        }
    }

    /**
     * Calls the operation: sends the input events, if any, on their own virtual thread, and reads
     * the output events, if any, into an array.
     *
     * @return the output structure as JSON
     */
    JsonNode call(DynamicClient dynamic, Operation operation, CallInput input,
            RequestOverrideConfig override, CallStreams streams) {
        String name = operation.shape().getId().getName();
        Document request = input.document();
        EventStream<StructDocument> stream = null;
        if (input.events() != null) {
            stream = EventStream.newWriter();
            streams.writer(stream);
            request = input.with(operation, stream, service.getId());
            if (input.events().isEmpty()) {
                // Ended once the call has started it: ended before, it would fail the call
                streams.endWhenSigned = true;
            } else {
                EventStream<StructDocument> events = stream;
                streams.writing(Thread.ofVirtual().name("ikanos-smithy-events-" + name)
                        .start(() -> write(events, input.events())));
            }
        }
        try {
            Document output = dynamic.call(name, request, override);
            if (operation.outputEvents() == null) {
                return SmithyDocuments.toJson(output);
            }
            return collect(operation, output, streams);
        } finally {
            // Breaks a writer still at work once the call is over: does nothing to one ended
            streams.over();
        }
    }

    /** Writes the events, then ends the stream; a failure breaks the stream. */
    static void write(EventStream<StructDocument> stream, List<StructDocument> events) {
        try {
            EventStreamWriter<StructDocument> writer = stream.asWriter();
            for (StructDocument event : events) {
                writer.write(event);
            }
            writer.close();
        } catch (RuntimeException e) {
            abort(stream, null, e);
        }
    }

    /**
     * Breaks an input event stream without blocking the caller. smithy-java's
     * {@code closeWithError} waits for room in the stream's queue of 16 frames, which an upstream
     * that no longer reads the request never makes: the writer thread is interrupted, and the
     * stream is broken on a virtual thread that is itself interrupted after
     * {@link #ABORT_WAIT}.
     */
    static void abort(EventStream<StructDocument> stream, Thread writing, Exception cause) {
        if (writing != null && writing != Thread.currentThread()) {
            writing.interrupt();
        }
        Thread.ofVirtual().name("ikanos-smithy-abort").start(() -> {
            Thread closing = Thread.ofVirtual().start(() -> {
                try {
                    stream.closeWithError(cause);
                } catch (RuntimeException e) {
                    // Interrupted while the queue was full: the stream is marked failed but has
                    // no end marker, so a consumer still draining it waits until the transport
                    // releases the request, which closes the stream (Restlet's RequestBody)
                }
            });
            try {
                if (!closing.join(ABORT_WAIT)) {
                    closing.interrupt();
                }
            } catch (InterruptedException e) {
                closing.interrupt();
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * The output structure as JSON, with the event stream member as the array of the events read
     * until the stream ends.
     *
     * @throws ErrorEvent for a modeled error event
     * @throws EventStreamFailure for a stream that fails, or that passes a bound
     */
    JsonNode collect(Operation operation, Document output, CallStreams streams) {
        ObjectNode result = IkanosMappers.json().createObjectNode();
        for (String member : output.getMemberNames()) {
            Document value = output.getMember(member);
            if (value != null && !member.equals(operation.outputEvents())) {
                result.set(member, SmithyDocuments.toJson(value));
            }
        }
        ArrayNode events = result.putArray(operation.outputEvents());
        Document stream = output.getMember(operation.outputEvents());
        if (stream == null) {
            return result;
        }
        EventStreamReader<? extends SerializableStruct> reader = stream.asEventStream()
                .asReader();
        try (reader) {
            streams.reader(reader);
            long bytes = 0;
            while (true) {
                SerializableStruct event;
                try {
                    event = reader.read();
                } catch (ModeledException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new EventStreamFailure("The Smithy event stream failed: "
                            + bounded(e.getMessage(), MAX_REASON), e);
                }
                if (event == null) {
                    return result;
                }
                Document document = event instanceof Document d ? d
                        : Document.of(event);
                failOnErrorEvent(operation, document);
                JsonNode json = SmithyDocuments.toJson(document);
                bytes += json.toString().getBytes(StandardCharsets.UTF_8).length;
                if (events.size() >= MAX_EVENTS || bytes > maxEventBytes) {
                    throw new EventStreamFailure("The Smithy event stream passed "
                            + (events.size() >= MAX_EVENTS ? MAX_EVENTS + " events"
                                    : maxEventBytes + " bytes of event JSON")
                            + ": it was cancelled", null);
                }
                events.add(json);
            }
        }
    }

    /** Throws an {@link ErrorEvent} for an event that is a modeled error of the union. */
    static void failOnErrorEvent(Operation operation, Document event) {
        for (String member : event.getMemberNames()) {
            Schema schema = operation.errorEvents().get(member);
            Document error = event.getMember(member);
            if (schema != null && error != null) {
                throw new ErrorEvent(schema, message(error));
            }
        }
    }

    /** The {@code message} (or {@code Message}) member of an error, or {@code null}. */
    static String message(Document error) {
        for (String name : List.of("message", "Message")) {
            Document member = error.getMember(name);
            if (member != null && member.type() == ShapeType.STRING) {
                return member.asString();
            }
        }
        return null;
    }

    /**
     * The event streams of one call, broken when the call ends early: a stream set once the call
     * is cancelled is broken at once. Nothing here blocks: see {@link #abort}.
     */
    static final class CallStreams {

        private EventStream<StructDocument> writer;
        private Thread writing;
        private EventStreamReader<? extends SerializableStruct> reader;
        private Exception cancelled;
        private volatile boolean endWhenSigned;

        synchronized void writer(EventStream<StructDocument> stream) {
            writer = stream;
            if (cancelled != null) {
                abort(stream, null, cancelled);
            }
        }

        synchronized void writing(Thread thread) {
            writing = thread;
            if (cancelled != null) {
                thread.interrupt();
            }
        }

        synchronized void reader(EventStreamReader<? extends SerializableStruct> stream) {
            reader = stream;
            if (cancelled != null) {
                throw new EventStreamFailure("The Smithy call was cancelled", cancelled);
            }
        }

        /** Ends an input stream without events, once smithy-java has started it. */
        void signed() {
            EventStream<StructDocument> w;
            synchronized (this) {
                w = writer;
            }
            if (endWhenSigned && w != null) {
                w.close();
            }
        }

        /** Breaks an input stream still open once the call is over. */
        void over() {
            EventStream<StructDocument> w;
            Thread t;
            synchronized (this) {
                w = writer;
                t = writing;
            }
            if (w != null) {
                abort(w, t, new IllegalStateException("The Smithy call is over"));
            }
        }

        /** Cancels the call's streams: the reader first, then the writer. */
        void cancel(Exception cause) {
            EventStream<StructDocument> w;
            Thread t;
            EventStreamReader<? extends SerializableStruct> r;
            synchronized (this) {
                cancelled = cause;
                w = writer;
                t = writing;
                r = reader;
            }
            try {
                if (r != null) {
                    r.close();
                }
            } catch (RuntimeException e) {
                // Closing a broken response stream may fail: the writer is broken all the same
                cause.addSuppressed(e);
            } finally {
                if (w != null) {
                    abort(w, t, cause);
                }
            }
        }
    }

    /** A modeled error event, which ends the call as a modeled error does. */
    static final class ErrorEvent extends RuntimeException {

        private static final long serialVersionUID = 1L;
        private final transient Schema schema;

        ErrorEvent(Schema schema, String message) {
            super(message != null ? message : "The Smithy service sent the error event "
                    + schema.id().getName());
            this.schema = schema;
        }

        Schema schema() {
            return schema;
        }
    }

    /** An event stream that fails or passes a bound: 502. */
    static final class EventStreamFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        EventStreamFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The failure of a call that threw. */
    static ContractResult failure(Operation operation, CallHeaders call, int timeout,
            RuntimeException e) {
        if (e instanceof ModeledException modeled) {
            return modeledFailure(operation, modeled);
        }
        if (e instanceof TransportSocketTimeout) {
            return timedOut(operation, timeout, e);
        }
        if (e instanceof TransportException) {
            return ContractResult.failure(operation.view(), 0, "No Smithy response was received",
                    e, null);
        }
        if (e instanceof CallException) {
            int status = call.status() > 0 ? call.status() : 502;
            String reason = e.getMessage() != null && !e.getMessage().isBlank()
                    ? bounded(e.getMessage(), MAX_REASON)
                    : "The Smithy service answered " + status;
            return ContractResult.failure(operation.view(), status, reason, e, null);
        }
        int status = call.status() > 0 ? 502 : 0;
        return ContractResult.failure(operation.view(), status,
                "The Smithy call failed: " + bounded(e.getMessage(), MAX_REASON), e, null);
    }

    static ContractResult timedOut(Operation operation, int timeout, Throwable e) {
        return ContractResult.failure(operation.view(), 504,
                "The Smithy call timed out after " + timeout + " ms", e, null);
    }

    static ContractResult modeledFailure(Operation operation, ModeledException e) {
        String reason = e.getMessage();
        if (e instanceof DocumentException document) {
            String message = message(document.getContents());
            if (message != null) {
                reason = message;
            }
        }
        return modeledFailure(operation, e.schema(), reason, e);
    }

    static ContractResult modeledFailure(Operation operation, Schema schema, String reason,
            Throwable e) {
        return ContractResult.failure(operation.view(), statusOf(schema),
                bounded(reason, MAX_REASON), e, schema.id().getName());
    }

    /** {@code @httpError}, else 400 for a client error and 502 for a server error. */
    static int statusOf(Schema schema) {
        HttpErrorTrait http = schema.getTrait(TraitKey.HTTP_ERROR_TRAIT);
        if (http != null) {
            return http.getCode();
        }
        ErrorTrait error = schema.getTrait(TraitKey.ERROR_TRAIT);
        return error != null && error.isClientError() ? 400 : 502;
    }

    /**
     * Adds the credential, the static headers and the trace context to the request of one call,
     * before it is signed, ends an input event stream without events once it is started, and
     * records the HTTP status received.
     */
    static final class CallHeaders implements ClientInterceptor {

        private final Map<String, String> headers;
        private final CallStreams streams;
        private volatile int status;

        CallHeaders(Map<String, String> headers, CallStreams streams) {
            this.headers = headers;
            this.streams = streams;
        }

        int status() {
            return status;
        }

        @Override
        public <R> R modifyBeforeSigning(RequestHook<?, ?, R> hook) {
            if (headers.isEmpty() || !(hook.request() instanceof HttpRequest request)) {
                return hook.request();
            }
            ModifiableHttpRequest modifiable = request.toModifiable();
            headers.forEach(modifiable::setHeader);
            return hook.asRequestType(modifiable);
        }

        @Override
        public void readAfterSigning(RequestHook<?, ?, ?> hook) {
            // smithy-java starts the input event stream just before this hook
            streams.signed();
        }

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
            if (hook.response() instanceof HttpResponse response) {
                status = response.statusCode();
            }
        }
    }
}
