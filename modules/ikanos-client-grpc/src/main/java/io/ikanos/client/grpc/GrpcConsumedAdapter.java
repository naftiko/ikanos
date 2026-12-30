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
package io.ikanos.client.grpc;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodOptions.IdempotencyLevel;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import io.grpc.CallCredentials;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.opentelemetry.api.common.AttributeKey;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Header;
import org.restlet.data.Protocol;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.util.Series;
import org.restlet.ext.grpc.GrpcClientAdapter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedInvocation.ClientSpanDescriptor;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.RetryPolicy;
import io.ikanos.engine.consumes.contract.ContractClientAdapter;
import io.ikanos.engine.consumes.contract.ContractInvocation;
import io.ikanos.engine.consumes.contract.ContractRequest;
import io.ikanos.engine.consumes.contract.ContractResult;
import io.ikanos.engine.consumes.contract.UnionChoices;
import io.ikanos.engine.consumes.oauth2.CallerKey;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.consumes.tunnel.Tunnel;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.grpc.GrpcClientSpec;
import io.ikanos.spec.consumes.grpc.GrpcProcedureSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The {@code consumes: type: grpc} adapter: unary methods of one gRPC service, described by a
 * local protobuf descriptor set and called with binary protobuf through Restlet's
 * {@link GrpcClientAdapter}, on a borrowed HTTP/2 Restlet client.
 *
 * <p>When the capability loads, the descriptor set is resolved, each procedure's {@code rpc} is
 * found in the service and must be unary, and each input's {@code wireName} must resolve in the
 * request message (fields, keys of string-keyed maps, {@code oneof} members, at most one of each
 * {@code oneof}). A call writes the inputs into a JSON tree ({@link ContractRequest}),
 * parses it into the request message with the proto3 JSON mapping (unknown fields refused), runs
 * the call with {@code timeoutMs} as its deadline, and prints the response message in the proto3
 * JSON mapping, fields without presence included, as the result document.</p>
 *
 * <p>An {@code https://} endpoint runs Restlet's gRPC client over TLS (ALPN HTTP/2), with the
 * JVM's trust settings and the host name verified against the certificate. An {@code http://}
 * endpoint runs it in plaintext (HTTP/2 prior knowledge): a credential is then refused unless the
 * host is a loopback address or reached through a {@code tunnel}. A tunneled endpoint's host
 * name is never resolved: grpc-java is given a placeholder address, and each request is routed on
 * the host name, so through the tunnel; an {@code https://} endpoint through a tunnel is refused.</p>
 *
 * <p>With {@code oauth2}, each call carries the adapter's current access token as
 * {@code Authorization: Bearer} through gRPC {@link CallCredentials}, and the token requests go
 * through an HTTP client of their own, with the tunnel routes of the channel's
 * ({@link #initTokenManager}). A call answered {@code UNAUTHENTICATED} renews the token and runs
 * once more, as a consumed HTTP adapter does on a {@code 401} (#1218): a unary request is a
 * message in memory, so it can always be sent again.</p>
 */
public class GrpcConsumedAdapter extends ContractClientAdapter {

    private static final ObjectMapper JSON = IkanosMappers.json();

    static final AttributeKey<String> ATTR_RPC_SYSTEM = AttributeKey.stringKey("rpc.system");
    static final AttributeKey<String> ATTR_RPC_SERVICE = AttributeKey.stringKey("rpc.service");
    static final AttributeKey<String> ATTR_RPC_METHOD = AttributeKey.stringKey("rpc.method");

    /** Largest reason taken from a status description. */
    static final int MAX_REASON = 200;

    /** Largest request or response message, in bytes. */
    static final int MAX_MESSAGE_BYTES = 1024 * 1024;

    /** Most calls in flight at once on one adapter's channel. */
    static final int MAX_CONCURRENT_CALLS = 128;

    /**
     * The address grpc-java dials for a tunneled endpoint, so that it resolves no host name:
     * {@link MetadataClient} puts the endpoint's host name back on each request before the
     * connector routes it to the tunnel. RFC 5737 TEST-NET-1, never routed.
     */
    static final String TUNNEL_PLACEHOLDER = "192.0.2.1";

    /**
     * The well-known types whose proto3 JSON is not an object of their fields: an input path can
     * end on one of them, not go through it.
     */
    static final Set<String> OPAQUE_TYPES = Set.of("google.protobuf.Any",
            "google.protobuf.Duration", "google.protobuf.FieldMask", "google.protobuf.ListValue",
            "google.protobuf.Timestamp", "google.protobuf.Value", "google.protobuf.BoolValue",
            "google.protobuf.BytesValue", "google.protobuf.DoubleValue",
            "google.protobuf.FloatValue", "google.protobuf.Int32Value",
            "google.protobuf.Int64Value", "google.protobuf.StringValue",
            "google.protobuf.UInt32Value", "google.protobuf.UInt64Value");

    /** A message printed as a JSON object of any keys: like a {@code map<string, Value>}. */
    static final String STRUCT = "google.protobuf.Struct";

    /** The metadata key of the bearer token of an {@code oauth2} adapter. */
    static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static final Metadata.Key<String> RETRY_AFTER =
            Metadata.Key.of("retry-after", Metadata.ASCII_STRING_MARSHALLER);

    /** One procedure, ready to call. */
    record Procedure(String name, GrpcProcedureSpec spec, MethodDescriptor method,
            io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> call,
            ConsumedOperationView view) {
    }

    private final String endpoint;
    private final String host;
    private final int port;
    private final boolean secure;
    private final ServiceDescriptor service;
    private final Map<String, Procedure> procedures;
    private final JsonFormat.Printer printer;
    private final JsonFormat.Parser parser;
    private volatile GrpcClientAdapter channelAdapter;
    private volatile Client restletClient;

    public GrpcConsumedAdapter(Capability capability, GrpcClientSpec spec,
            Map<String, Tunnel> tunnels) {
        super(capability, spec, tunnels);
        this.endpoint = resolve("endpoint", spec.getEndpoint());
        URI uri = parseEndpoint(this.endpoint);
        this.host = uri.getHost();
        this.port = uri.getPort();
        this.secure = "https".equalsIgnoreCase(uri.getScheme());
        if (secure && tunnel() != null) {
            throw new IllegalArgumentException(where() + " endpoint uses https through a tunnel,"
                    + " which is not supported yet: use http:// through the tunnel");
        }
        String credential = credentialSent(spec);
        if (credential != null && !secure && !isLoopback(host) && tunnel() == null) {
            throw new IllegalArgumentException(where() + " sends " + credential
                    + " over plaintext HTTP/2 to '" + host + "': reach it on a loopback address"
                    + " or through a tunnel, or use an https:// endpoint");
        }
        if (spec.getAuthentication() != null) {
            credentialHeaders();
        }
        initTokenManager(this.endpoint, channelContext());
        Map<String, FileDescriptor> files = loadDescriptors(spec.getDescriptorSet());
        this.service = findService(files, spec.getService());
        JsonFormat.TypeRegistry types = typeRegistry(files.values());
        this.printer = JsonFormat.printer().usingTypeRegistry(types)
                .alwaysPrintFieldsWithNoPresence();
        this.parser = JsonFormat.parser().usingTypeRegistry(types);
        Map<String, Procedure> built = new LinkedHashMap<>();
        for (GrpcProcedureSpec procedure : spec.getProcedures().values()) {
            built.put(procedure.getName(), buildProcedure(procedure));
        }
        this.procedures = Collections.unmodifiableMap(built);
    }

    /** Static headers that carry a credential whatever their value. */
    static final Set<String> CREDENTIAL_HEADERS = Set.of("authorization",
            "proxy-authorization", "cookie");

    /**
     * What this adapter sends that may be a credential: its {@code authentication}, a static
     * {@code Authorization}, {@code Proxy-Authorization} or {@code Cookie} header, or a static
     * header whose value comes from a binding, as {@code X-Api-Key: "{{API_KEY}}"}.
     *
     * @return a description for the load error, or {@code null} when nothing is
     */
    static String credentialSent(GrpcClientSpec spec) {
        if (spec.getAuthentication() != null) {
            return "a credential";
        }
        for (InputParameterSpec header : spec.getInputParameters()) {
            String name = header.getName();
            if (name != null && CREDENTIAL_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return "the header '" + name + "'";
            }
            String value = header.getValue();
            if (value != null && value.contains("{{")) {
                return "the header '" + name + "', whose value comes from a binding,";
            }
        }
        return null;
    }

    URI parseEndpoint(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(where() + " requires endpoint");
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where() + " endpoint is not a valid URI", e);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null || uri.getPort() < 0) {
            throw new IllegalArgumentException(where()
                    + " endpoint must be http://host:port or https://host:port");
        }
        if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()
                && !"/".equals(uri.getRawPath()) || uri.getRawQuery() != null) {
            throw new IllegalArgumentException(where() + " endpoint must be an authority without"
                    + " a path: the gRPC path is /package.Service/Method");
        }
        return uri;
    }

    /** Builds the file descriptors of a descriptor set, resolving their imports. */
    Map<String, FileDescriptor> loadDescriptors(String path) {
        FileDescriptorSet set;
        try {
            set = FileDescriptorSet.parseFrom(readContract("descriptorSet", path));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException(where() + " descriptorSet '" + path
                    + "' is not a binary FileDescriptorSet", e);
        }
        Map<String, FileDescriptorProto> protos = new HashMap<>();
        set.getFileList().forEach(proto -> protos.put(proto.getName(), proto));
        Map<String, FileDescriptor> built = new LinkedHashMap<>();
        for (FileDescriptorProto proto : set.getFileList()) {
            build(proto.getName(), protos, built, new java.util.HashSet<>());
        }
        return built;
    }

    private FileDescriptor build(String name, Map<String, FileDescriptorProto> protos,
            Map<String, FileDescriptor> built, java.util.Set<String> visiting) {
        FileDescriptor done = built.get(name);
        if (done != null) {
            return done;
        }
        FileDescriptorProto proto = protos.get(name);
        if (proto == null) {
            FileDescriptor wellKnown = WellKnownTypes.file(name);
            if (wellKnown == null) {
                throw new IllegalArgumentException(where() + " descriptorSet lacks '" + name
                        + "': build it with --include_imports");
            }
            built.put(name, wellKnown);
            return wellKnown;
        }
        if (!visiting.add(name)) {
            throw new IllegalArgumentException(where() + " descriptorSet has an import cycle at '"
                    + name + "'");
        }
        FileDescriptor[] dependencies = new FileDescriptor[proto.getDependencyCount()];
        for (int i = 0; i < dependencies.length; i++) {
            dependencies[i] = build(proto.getDependency(i), protos, built, visiting);
        }
        try {
            FileDescriptor file = FileDescriptor.buildFrom(proto, dependencies);
            built.put(name, file);
            return file;
        } catch (DescriptorValidationException e) {
            throw new IllegalArgumentException(where() + " descriptorSet file '" + name
                    + "' is invalid: " + e.getMessage(), e);
        }
    }

    /**
     * The message types of the descriptor set and of its imports, so that the proto3 JSON of a
     * {@code google.protobuf.Any} can name and print the message it packs.
     */
    static JsonFormat.TypeRegistry typeRegistry(Collection<FileDescriptor> files) {
        JsonFormat.TypeRegistry.Builder builder = JsonFormat.TypeRegistry.newBuilder();
        for (FileDescriptor file : files) {
            builder.add(file.getMessageTypes());
        }
        return builder.build();
    }

    ServiceDescriptor findService(Map<String, FileDescriptor> files, String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(where() + " requires service");
        }
        for (FileDescriptor file : files.values()) {
            for (ServiceDescriptor candidate : file.getServices()) {
                if (candidate.getFullName().equals(name)) {
                    return candidate;
                }
            }
        }
        throw new IllegalArgumentException(where() + " descriptorSet defines no service '" + name
                + "'");
    }

    Procedure buildProcedure(GrpcProcedureSpec spec) {
        String where = where() + " procedure '" + spec.getName() + "'";
        MethodDescriptor method = spec.getRpc() != null ? service.findMethodByName(spec.getRpc())
                : null;
        if (method == null) {
            throw new IllegalArgumentException(where + " calls rpc '" + spec.getRpc()
                    + "', which service '" + service.getFullName() + "' does not define");
        }
        if (method.isClientStreaming() || method.isServerStreaming()) {
            throw new IllegalArgumentException(where + " calls a streaming rpc: consumes type"
                    + " grpc only calls unary methods");
        }
        UnionChoices unions = new UnionChoices(where);
        for (InputParameterSpec input : spec.getInputParameters()) {
            checkPath(where, input, method.getInputType(), unions);
        }
        checkReadOnly(spec.getName(), noSideEffects(method), true);
        io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> call =
                io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                        .setType(io.grpc.MethodDescriptor.MethodType.UNARY)
                        .setFullMethodName(io.grpc.MethodDescriptor.generateFullMethodName(
                                service.getFullName(), method.getName()))
                        .setRequestMarshaller(new DynamicMarshaller(method.getInputType()))
                        .setResponseMarshaller(new DynamicMarshaller(method.getOutputType()))
                        .setSafe(noSideEffects(method))
                        .build();
        return new Procedure(spec.getName(), spec, method, call, view(spec));
    }

    /**
     * Checks that an input's path resolves in the request message: each segment is a field, by
     * name or JSON name, or the key of the {@code map<string, ...>} or
     * {@code google.protobuf.Struct} field before it (a {@code Struct} key ends the path). A path
     * can end on a well-known type whose proto3 JSON is not an object of fields (such as a
     * {@code Timestamp} or a wrapper), not go through it. A {@code oneof} field the path sets is
     * reported to {@code unions}.
     */
    void checkPath(String where, InputParameterSpec input, Descriptor message,
            UnionChoices unions) {
        Descriptor current = message;
        List<String> path = ContractRequest.path(input);
        // The path in canonical field names (and map keys), so a JSON name alias is the same place
        List<String> place = new ArrayList<>();
        for (int i = 0; i < path.size(); i++) {
            FieldDescriptor field = field(current, path.get(i));
            if (field == null) {
                throw new IllegalArgumentException(where + " input '" + input.getName()
                        + "' targets '" + String.join(".", path)
                        + "', which does not resolve in message '" + message.getFullName()
                        + "'");
            }
            OneofDescriptor oneof = field.getRealContainingOneof();
            if (oneof != null) {
                unions.choose(input.getName(), List.copyOf(place), oneof.getName(),
                        field.getName());
            }
            place.add(field.getName());
            if (i == path.size() - 1) {
                break;
            }
            FieldDescriptor next = field;
            if (field.isMapField()) {
                Descriptor entry = field.getMessageType();
                if (entry.findFieldByName("key").getJavaType() != FieldDescriptor.JavaType.STRING) {
                    throw new IllegalArgumentException(where + " input '" + input.getName()
                            + "' goes through map '" + path.get(i)
                            + "', whose keys are not strings");
                }
                i++;
                place.add(path.get(i));
                if (i == path.size() - 1) {
                    break;
                }
                next = entry.findFieldByName("value");
            } else if (field.isRepeated()) {
                next = null;
            }
            if (next == null || next.getJavaType() != FieldDescriptor.JavaType.MESSAGE) {
                throw new IllegalArgumentException(where + " input '" + input.getName()
                        + "' goes through '" + path.get(i) + "', which is not a message");
            }
            current = next.getMessageType();
            if (STRUCT.equals(current.getFullName())) {
                i++;
                if (i < path.size() - 1) {
                    throw new IllegalArgumentException(where + " input '" + input.getName()
                            + "' goes through key '" + path.get(i) + "' of Struct '"
                            + path.get(i - 1) + "', whose value is any JSON value: a path ends"
                            + " on a Struct key");
                }
                break;
            }
            if (OPAQUE_TYPES.contains(current.getFullName())) {
                throw new IllegalArgumentException(where + " input '" + input.getName()
                        + "' goes through '" + path.get(i) + "', a " + current.getFullName()
                        + " whose proto3 JSON is not an object of fields: a path can end on it,"
                        + " not go through it");
            }
        }
    }

    static FieldDescriptor field(Descriptor message, String name) {
        FieldDescriptor field = message.findFieldByName(name);
        if (field != null) {
            return field;
        }
        for (FieldDescriptor candidate : message.getFields()) {
            if (candidate.getJsonName().equals(name)) {
                return candidate;
            }
        }
        return null;
    }

    static boolean noSideEffects(MethodDescriptor method) {
        return method.getOptions().getIdempotencyLevel() == IdempotencyLevel.NO_SIDE_EFFECTS;
    }

    @Override
    protected boolean contractReadOnly(String operationName) {
        Procedure procedure = procedures != null ? procedures.get(operationName) : null;
        return procedure != null && noSideEffects(procedure.method());
    }

    /** Starts the Restlet client and the channel on it; a second start keeps the first. */
    @Override
    public synchronized void start() throws Exception {
        if (restletClient != null) {
            return;
        }
        Client created = newRestletClient(endpoint, channelContext(),
                List.of(secure ? Protocol.HTTPS : Protocol.HTTP));
        GrpcClientAdapter adapter;
        try {
            startTokenClient();
            created.start();
            adapter = newChannelAdapter(created);
            adapter.start();
        } catch (Exception e) {
            try {
                created.stop();
                stopTokenClient();
            } catch (Exception suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        this.restletClient = created;
        this.channelAdapter = adapter;
    }

    /**
     * @return a new context of the channel's Restlet client: ext.grpc requires HTTP/2 with prior
     *         knowledge, and redirects are left to grpc-java
     */
    Context channelContext() {
        Context context = new Context();
        context.getParameters().set("httpClientTransportMode", "HTTP2");
        context.getParameters().set("followRedirects", "false");
        return context;
    }

    /** @return the channel adapter on {@code client}, configured and not started */
    GrpcClientAdapter newChannelAdapter(Client client) {
        GrpcClientAdapter adapter = new GrpcClientAdapter();
        adapter.setClient(client);
        adapter.setTarget(channelTarget());
        adapter.setPlaintext(!secure);
        adapter.setMaxCallDuration(Duration.ofMillis(maxTimeoutMillis()));
        // ext.grpc's defaults, set here so that they match the ConsumesGrpc description: a
        // larger message, or a call beyond the limit, fails with RESOURCE_EXHAUSTED (429)
        adapter.setMaxMessageBytes(MAX_MESSAGE_BYTES);
        adapter.setMaxConcurrentCalls(MAX_CONCURRENT_CALLS);
        adapter.getInterceptors().add(new HeadersInterceptor());
        return adapter;
    }

    /**
     * The grpc-java target: the endpoint's host or, for a tunneled endpoint, the
     * {@link #TUNNEL_PLACEHOLDER}, since ext.grpc requests the address grpc-java resolved while
     * the tunnel is routed on the host name, which may resolve nowhere but in the tunnel.
     */
    String channelTarget() {
        return "dns:///" + (tunnel() != null ? TUNNEL_PLACEHOLDER : host) + ":" + port;
    }

    /** @return the started Restlet client, or {@code null} */
    Client client() {
        return restletClient;
    }

    @Override
    protected Client createClient(Context context, List<Protocol> protocols) {
        return new MetadataClient(context, protocols, tunnel() != null ? host : null);
    }

    /**
     * A Restlet client that routes a tunneled endpoint on its host name. Restlet 3.0.0-m4's
     * {@code org.restlet.ext.grpc} sends every gRPC metadata entry, credentials included, as raw
     * headers, and requests the address grpc-java resolved, not the host name, with that address
     * as {@code Host} (sent as {@code :authority}). For a tunneled endpoint, this client puts the
     * host name back in the request's host and in the raw {@code Host} header, since the connector
     * picks the tunnel by the request's host. Restlet could keep the host name itself
     * (restlet-framework-java#1805), which would retire this class.
     */
    static final class MetadataClient extends Client {

        private final String routeHost;

        /**
         * @param routeHost the host name every request is routed on, or {@code null} to keep
         *        the request's host
         */
        MetadataClient(Context context, List<Protocol> protocols, String routeHost) {
            super(context, protocols);
            this.routeHost = routeHost;
        }

        @Override
        public void handle(Request request, Response response) {
            if (routeHost != null) {
                request.getResourceRef().setHostDomain(routeHost);
                org.restlet.data.Reference base = request.getResourceRef().getBaseRef();
                if (base != null) {
                    base.setHostDomain(routeHost);
                }
                Object raw = request.getAttributes()
                        .get(HeaderConstants.ATTRIBUTE_RAW_REQUEST_HEADERS);
                if (raw instanceof Series<?> series) {
                    for (Object entry : series) {
                        if (entry instanceof Header header
                                && "host".equalsIgnoreCase(header.getName())) {
                            header.setValue(header.getValue().replace(TUNNEL_PLACEHOLDER,
                                    routeHost));
                        }
                    }
                }
            }
            super.handle(request, response);
        }
    }

    long maxTimeoutMillis() {
        long max = 1;
        for (Procedure procedure : procedures.values()) {
            max = Math.max(max, procedure.spec().timeoutMillis());
        }
        return max;
    }

    @Override
    protected boolean isStopped() {
        return channelAdapter == null;
    }

    @Override
    public synchronized void stop() throws Exception {
        GrpcClientAdapter adapter = channelAdapter;
        channelAdapter = null;
        Client created = restletClient;
        restletClient = null;
        try {
            if (adapter != null) {
                adapter.stop();
            }
        } finally {
            try {
                if (created != null) {
                    created.stop();
                }
            } finally {
                stopTokenClient();
            }
        }
    }

    /**
     * Sends the static headers, the credential and the trace context as metadata. With
     * {@code oauth2}, the token is added by the call's {@link BearerCredentials}, and owns
     * {@code authorization}: no static header sends another.
     */
    final class HeadersInterceptor implements ClientInterceptor {
        @Override
        public <Q, S> ClientCall<Q, S> interceptCall(io.grpc.MethodDescriptor<Q, S> method,
                CallOptions options, Channel next) {
            return new ForwardingClientCall.SimpleForwardingClientCall<>(
                    next.newCall(method, options)) {
                @Override
                public void start(Listener<S> listener, Metadata headers) {
                    put(headers, staticHeaders());
                    if (getTokenManager() != null) {
                        headers.removeAll(AUTHORIZATION);
                    }
                    put(headers, credentialHeaders());
                    put(headers, traceHeaders());
                    super.start(listener, headers);
                }
            };
        }
    }

    /**
     * The call credentials of one call of an {@code oauth2} adapter: the adapter's current access
     * token, as {@code authorization: Bearer}, taken when the call starts. It keeps the token it
     * sent, which a renewal after {@code UNAUTHENTICATED} names as the refused one. When no token
     * can be obtained, the call fails with {@code UNAUTHENTICATED} caused by the
     * {@link io.ikanos.engine.consumes.oauth2.TokenUnavailableException}, and is not sent.
     */
    static final class BearerCredentials extends CallCredentials {

        private final OAuth2TokenManager tokens;
        private volatile String sent;

        BearerCredentials(OAuth2TokenManager tokens) {
            this.tokens = tokens;
        }

        /** @return the token this call sent, or {@code null} before it got one */
        String sent() {
            return sent;
        }

        @Override
        public void applyRequestMetadata(RequestInfo info, Executor executor,
                MetadataApplier applier) {
            // The token request may block: never on the transport's thread
            executor.execute(() -> {
                String token;
                try {
                    token = tokens.token(CallerKey.SERVICE);
                } catch (RuntimeException e) {
                    applier.fail(Status.UNAUTHENTICATED.withDescription(
                            "No access token for '" + tokens.getNamespace() + "'").withCause(e));
                    return;
                }
                sent = token;
                Metadata headers = new Metadata();
                headers.put(AUTHORIZATION, "Bearer " + token);
                applier.apply(headers);
            });
        }
    }

    static void put(Metadata metadata, Map<String, String> headers) {
        headers.forEach((name, value) -> {
            Metadata.Key<String> key = Metadata.Key.of(name.toLowerCase(java.util.Locale.ROOT),
                    Metadata.ASCII_STRING_MARSHALLER);
            metadata.removeAll(key);
            metadata.put(key, value);
        });
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        Procedure procedure = procedures.get(operationName);
        if (procedure == null) {
            return null;
        }
        String where = getNamespace() + "." + operationName;
        ContractRequest request = ContractRequest.build(procedure.spec().getInputParameters(),
                parameters, where);
        boundNumbers(request.tree(), procedure.method().getInputType(), "", where);
        DynamicMessage.Builder builder =
                DynamicMessage.newBuilder(procedure.method().getInputType());
        try {
            parser.merge(JSON.writeValueAsString(request.tree()), builder);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("The inputs of " + where + " do not fit message '"
                    + procedure.method().getInputType().getFullName() + "': " + e.getMessage(),
                    e);
        }
        DynamicMessage message = builder.build();
        Map<AttributeKey<String>, String> attributes = new LinkedHashMap<>();
        attributes.put(ATTR_RPC_SYSTEM, "grpc");
        attributes.put(ATTR_RPC_SERVICE, service.getFullName());
        attributes.put(ATTR_RPC_METHOD, procedure.method().getName());
        boolean idempotent = idempotent(procedure.spec(), noSideEffects(procedure.method()),
                procedure.method().getOptions().getIdempotencyLevel()
                        == IdempotencyLevel.IDEMPOTENT);
        return new ContractInvocation(this, idempotent, procedure.view(),
                new ClientSpanDescriptor(service.getFullName() + "/" + procedure.method().getName(),
                        endpoint),
                attributes, () -> execute(procedure, message));
    }

    /**
     * Refuses a number with too many digits for the exact conversions of protobuf's JSON parser,
     * wherever the input message gives a numeric type: a field, a map key, a list item, a
     * numeric wrapper, or an enum, whose value may be given as its number. proto3 JSON gives a 64-bit integer (and any map key) as text, which the
     * parser converts with {@code toBigIntegerExact}, so the bound of
     * {@link ContractRequest#boundedNumber} must hold there; a {@code string} or {@code bytes}
     * field keeps any text. A numeric value is bounded whole, since the parser also reads a
     * number from a one-element array, and a key is resolved to its field as the parser does. Inside a {@code google.protobuf.Any}, whose packed type is only
     * known to the parser, every number and every text that reads as one is bounded.
     *
     * @param node a value of the request tree
     * @param message the message type it fills
     * @param path its wire path, for the error message
     * @param where the procedure, for the error message
     * @throws IllegalArgumentException for a number with too many digits
     */
    static void boundNumbers(JsonNode node, Descriptor message, String path, String where) {
        String type = message.getFullName();
        if (NUMERIC_WRAPPERS.contains(type)) {
            boundAll(node, path, where);
            return;
        }
        if (type.equals("google.protobuf.Any")) {
            boundAll(node, path, where);
            return;
        }
        if (!node.isObject() || OPAQUE_TYPES.contains(type) || type.equals(STRUCT)) {
            return; // no exact integer conversion: text, a Struct, a Value or a ListValue
        }
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            FieldDescriptor field = fieldOf(message, entry.getKey());
            if (field != null) { // the parser refuses a field the message does not define
                boundField(entry.getValue(), field,
                        path.isEmpty() ? entry.getKey() : path + "." + entry.getKey(), where);
            }
        }
    }

    private static void boundField(JsonNode value, FieldDescriptor field, String fieldPath,
            String where) {
        if (field.isMapField()) {
            FieldDescriptor key = field.getMessageType().findFieldByName("key");
            FieldDescriptor mapValue = field.getMessageType().findFieldByName("value");
            for (Map.Entry<String, JsonNode> item : value.properties()) {
                String itemPath = fieldPath + "." + item.getKey();
                if (isNumeric(key)) {
                    boundNumber(JSON.getNodeFactory().stringNode(item.getKey()), itemPath,
                            where);
                }
                boundValue(item.getValue(), mapValue, itemPath, where);
            }
        } else if (field.isRepeated() && value.isArray()) {
            int index = 0;
            for (JsonNode element : value) {
                boundValue(element, field, fieldPath + "[" + index++ + "]", where);
            }
        } else {
            boundValue(value, field, fieldPath, where);
        }
    }

    /** The integer and floating types, and their wrappers, that the parser converts. */
    static final Set<String> NUMERIC_WRAPPERS = Set.of("google.protobuf.DoubleValue",
            "google.protobuf.FloatValue", "google.protobuf.Int32Value",
            "google.protobuf.Int64Value", "google.protobuf.UInt32Value",
            "google.protobuf.UInt64Value");

    private static void boundValue(JsonNode value, FieldDescriptor field, String path,
            String where) {
        if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
            boundNumbers(value, field.getMessageType(), path, where);
        } else if (isNumeric(field)
                || field.getJavaType() == FieldDescriptor.JavaType.ENUM) {
            // An enum too, whose value the parser reads as a number when it names none; all of
            // it, as the parser reads a number from a one-element array (Gson getAsString)
            boundAll(value, path, where);
        }
    }

    private static boolean isNumeric(FieldDescriptor field) {
        return switch (field.getJavaType()) {
            case INT, LONG, FLOAT, DOUBLE -> true;
            default -> false;
        };
    }

    /**
     * The field a proto3 JSON key names, as the parser resolves it: the last field, in
     * declaration order, whose json_name or proto name is the key (a descriptor can give two
     * fields one key).
     *
     * @return the field, or {@code null} when the message defines none
     */
    private static FieldDescriptor fieldOf(Descriptor message, String key) {
        FieldDescriptor last = null;
        for (FieldDescriptor field : message.getFields()) {
            if (field.getJsonName().equals(key) || field.getName().equals(key)) {
                last = field;
            }
        }
        return last;
    }

    /** Every number, text that reads as one, and object key, at any depth. */
    private static void boundAll(JsonNode node, String path, String where) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String entryPath = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
                boundNumber(JSON.getNodeFactory().stringNode(entry.getKey()), entryPath, where);
                boundAll(entry.getValue(), entryPath, where);
            }
        } else if (node.isArray()) {
            int index = 0;
            for (JsonNode element : node) {
                boundAll(element, path + "[" + index++ + "]", where);
            }
        } else {
            boundNumber(node, path, where);
        }
    }

    private static void boundNumber(JsonNode node, String path, String where) {
        if (!node.isNumber() && !node.isString()) {
            return;
        }
        try {
            if (node.isString()) {
                ContractRequest.parseNumber(node.asString());
                return;
            }
            BigDecimal value;
            try {
                value = node.decimalValue();
            } catch (RuntimeException infinite) {
                return; // the parser refuses it on its own
            }
            ContractRequest.boundedNumber(value);
        } catch (NumberFormatException notANumber) {
            return; // the parser refuses it on its own
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("The input '" + path + "' of " + where
                    + " has more than " + ContractRequest.MAX_NUMBER_DIGITS + " digits", e);
        }
    }

    /**
     * Runs a call, within {@code timeoutMs}. With {@code oauth2}, a call answered
     * {@code UNAUTHENTICATED} renews the token and runs once more, within what remains of the
     * same deadline, unless a refusal renewed the token a moment ago; a second
     * {@code UNAUTHENTICATED} is an upstream failure, as any status.
     *
     * @throws io.ikanos.engine.consumes.oauth2.TokenUnavailableException when no token can be
     *         obtained: the call is not sent
     */
    ConsumedResult execute(Procedure procedure, DynamicMessage request) throws IOException {
        GrpcClientAdapter adapter = channelAdapter;
        if (adapter == null) {
            throw new IllegalStateException(where() + " is not started");
        }
        Deadline deadline = Deadline.after(procedure.spec().timeoutMillis(),
                TimeUnit.MILLISECONDS);
        OAuth2TokenManager tokens = getTokenManager();
        BearerCredentials credentials = tokens != null ? new BearerCredentials(tokens) : null;
        try {
            return print(procedure, call(adapter, procedure, request, deadline, credentials));
        } catch (StatusRuntimeException e) {
            rethrowTokenUnavailable(e);
            String refused = credentials != null
                    && e.getStatus().getCode() == Status.Code.UNAUTHENTICATED
                            ? credentials.sent() : null;
            String renewed = refused != null ? tokens.renew(CallerKey.SERVICE, refused) : null;
            if (renewed == null) {
                return failure(procedure.view(), e.getStatus(), e);
            }
        }
        TelemetryBootstrap.get().getMetrics().recordOAuth2RetryOn401(getNamespace());
        try {
            return print(procedure, call(adapter, procedure, request, deadline,
                    new BearerCredentials(tokens)));
        } catch (StatusRuntimeException e) {
            rethrowTokenUnavailable(e);
            return failure(procedure.view(), e.getStatus(), e);
        }
    }

    /** One unary call, with the call credentials of an {@code oauth2} adapter, if any. */
    static DynamicMessage call(GrpcClientAdapter adapter, Procedure procedure,
            DynamicMessage request, Deadline deadline, CallCredentials credentials) {
        CallOptions options = CallOptions.DEFAULT.withDeadline(deadline);
        if (credentials != null) {
            options = options.withCallCredentials(credentials);
        }
        return ClientCalls.blockingUnaryCall(adapter.getChannel(), procedure.call(), options,
                request);
    }

    /**
     * @return the proto3 JSON of a response, or a 502 failure when it cannot be printed (such as
     *         a {@code google.protobuf.Any} packing a type the descriptor set does not define)
     */
    ContractResult print(Procedure procedure, DynamicMessage response) {
        String json;
        try {
            json = printer.print(response);
        } catch (InvalidProtocolBufferException e) {
            return ContractResult.failure(procedure.view(), 502, "The response of "
                    + procedure.method().getFullName() + " has no proto3 JSON: "
                    + bounded(String.valueOf(e.getMessage()), MAX_REASON), e, null);
        }
        return ContractResult.success(procedure.view(), JSON.readTree(json), false);
    }

    static ContractResult failure(ConsumedOperationView view, Status status, Throwable cause) {
        int code = httpStatus(status);
        String description = status.getDescription();
        String reason = description != null && !description.isBlank()
                ? bounded(description, MAX_REASON)
                : "gRPC status " + status.getCode().name();
        ContractResult failure = ContractResult.failure(view, code, reason, cause,
                status.getCode().name());
        return isMessageTooLarge(status) ? failure
                : failure.answered(new RetryPolicy.Answer(code, retryAfter(cause), cause));
    }

    /**
     * Whether a message is over a size limit, of grpc-java here or of the server: the same
     * {@code RESOURCE_EXHAUSTED} as an upstream that is busy, told apart by its description only,
     * as grpc-java words it, or grpc-go and gRPC C++. The next attempt would end the same way.
     */
    static boolean isMessageTooLarge(Status status) {
        String description = status.getDescription();
        return status.getCode() == Status.Code.RESOURCE_EXHAUSTED && description != null
                && (description.contains("message exceeds maximum size")
                        || description.contains("message too large")
                        || description.contains("message larger than max"));
    }

    /**
     * The {@code Retry-After} in the trailers of the failure, where grpc-java also keeps the
     * headers of an HTTP answer that is not a gRPC one, as a proxy sends.
     */
    private static String retryAfter(Throwable cause) {
        Metadata trailers = cause instanceof StatusRuntimeException failure
                ? failure.getTrailers() : null;
        return trailers != null ? trailers.get(RETRY_AFTER) : null;
    }

    /** The AIP-193 mapping of a gRPC status to HTTP, with 0 when no connection was made. */
    static int httpStatus(Status status) {
        return switch (status.getCode()) {
            case OK -> 200;
            case CANCELLED -> 499;
            case INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE -> 400;
            case UNAUTHENTICATED -> 401;
            case PERMISSION_DENIED -> 403;
            case NOT_FOUND -> 404;
            case ALREADY_EXISTS, ABORTED -> 409;
            case RESOURCE_EXHAUSTED -> 429;
            case UNIMPLEMENTED -> 501;
            case UNAVAILABLE -> connectionFailure(status) ? 0 : 503;
            case DEADLINE_EXCEEDED -> 504;
            default -> 500;
        };
    }

    static boolean connectionFailure(Status status) {
        for (Throwable t = status.getCause(); t != null; t = t.getCause()) {
            if (t instanceof ConnectException
                    || t instanceof java.nio.channels.UnresolvedAddressException
                    || t instanceof java.net.UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    /** Reads and writes dynamic messages of one type, as binary protobuf. */
    static final class DynamicMarshaller
            implements io.grpc.MethodDescriptor.Marshaller<DynamicMessage> {

        private final Descriptor type;

        DynamicMarshaller(Descriptor type) {
            this.type = type;
        }

        @Override
        public InputStream stream(DynamicMessage value) {
            return value.toByteString().newInput();
        }

        @Override
        public DynamicMessage parse(InputStream stream) {
            try {
                return DynamicMessage.parseFrom(type, stream);
            } catch (IOException e) {
                throw Status.INTERNAL.withDescription("Invalid " + type.getFullName()
                        + " message").withCause(e).asRuntimeException();
            }
        }
    }
}
