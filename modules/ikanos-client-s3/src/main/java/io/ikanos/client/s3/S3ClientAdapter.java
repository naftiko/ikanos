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
package io.ikanos.client.s3;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.utils.SdkAutoCloseable;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.contract.ContractClientAdapter;
import io.ikanos.engine.util.ConversionFormat;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.consumes.s3.AwsCredentialChainAuthenticationSpec;
import io.ikanos.spec.consumes.s3.S3ClientSpec;
import io.ikanos.spec.consumes.s3.S3OperationSpec;
import io.ikanos.spec.consumes.s3.S3ResourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.BinarySize;

/**
 * Runtime of a {@code consumes: type: s3} entry (#1550): one bucket of AWS S3 or of an
 * S3-compatible service, through the AWS SDK for Java v2.
 *
 * <p>When the adapter is built, {@code bucket}, {@code region}, {@code endpoint} and the
 * credentials are resolved once from the capability bindings, never from call parameters, and
 * every operation is checked, so a mistake fails the capability at load. The SDK client, the
 * presigner and, for {@code awsCredentialChain}, the credential chain are built on
 * {@link #start()} (or on a call made before it) and closed on {@link #stop()}, with the settings
 * that keep the calls portable across S3 implementations: checksums only when an operation
 * requires one (no CRC trailers), no {@code aws-chunked} payload signing, and the addressing
 * style the entry declares.</p>
 *
 * <p>{@link #prepare} renders the key, the body and the other templates from the call
 * parameters, so a refused value fails before anything is sent; {@link S3Invocation} runs the
 * call inside the client span. A failed call becomes a result with the nearest HTTP status
 * ({@link S3Failures}), never an exception.</p>
 */
public class S3ClientAdapter extends ClientAdapter {

    private static final Logger LOGGER = Logger.getLogger(S3ClientAdapter.class.getName());

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** How long a presigned URL stays valid when the operation does not say. */
    static final Duration DEFAULT_EXPIRES_IN = Duration.ofMinutes(15);

    /** The longest a Signature Version 4 presigned URL can stay valid. */
    static final Duration MAX_EXPIRES_IN = Duration.ofDays(7);

    /** The most keys one ListObjectsV2 call returns. */
    static final int MAX_KEYS = 1000;

    /** A region name: lowercase letters and digits in dash-separated words. */
    private static final Pattern REGION = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

    /** A bucket name: no '/', '?', '#' or space, 3 to 255 characters. */
    private static final Pattern BUCKET =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{1,253}[A-Za-z0-9]");

    /** A declared operation, checked at load. */
    record Operation(String name, String action, String key, S3OperationSpec spec,
            ConsumedOperationView view, long maxSize, Duration expiresIn) {

        boolean isList() {
            return S3OperationSpec.LIST.equals(action);
        }
    }

    private final String bucket;
    private final String region;
    private final URI endpoint;
    private final boolean pathStyle;
    private final boolean anonymous;
    /** Static keys or anonymous; {@code null} for the AWS credential chain, built on start. */
    private final AwsCredentialsProvider credentials;
    private final Map<String, Operation> operations;
    /** Built on start, or on the first call, and closed on stop. */
    private volatile Clients clients;
    /** Set by {@link #stop()}: a call then fails instead of building clients nothing closes. */
    private boolean stopped;

    /** The SDK objects of a started adapter, closed together. */
    private record Clients(S3Client client, S3Presigner presigner,
            AwsCredentialsProvider credentials) {
    }

    public S3ClientAdapter(Capability capability, S3ClientSpec spec) {
        super(capability, spec);
        Map<String, Object> bindings = bindings();
        this.bucket = checkBucket(resolve("bucket", spec.getBucket(), bindings));
        this.region = checkRegion(resolve("region", spec.getRegion(), bindings));
        this.endpoint = endpoint(spec.getEndpoint(), bindings);
        this.pathStyle = spec.usesPathStyle();
        this.anonymous = spec.getAuthentication() == null;
        this.credentials = credentials(spec.getAuthentication(), bindings);
        long maxSize = size("maxSize", spec.getMaxSize(), BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES);
        this.operations = Collections.unmodifiableMap(operations(spec, maxSize));
    }

    // ----------------------------------------------------------------------------------------
    // Load-time checks
    // ----------------------------------------------------------------------------------------

    /** @return {@code consumes type s3 '<namespace>'}, for messages */
    String where() {
        return "consumes type s3 '" + getNamespace() + "'";
    }

    private Map<String, Object> bindings() {
        Capability capability = getCapability();
        Map<String, Object> bindings = capability != null ? capability.getBindings() : null;
        return bindings != null ? bindings : Map.of();
    }

    private String resolve(String field, String value, Map<String, Object> bindings) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(where() + " requires " + field);
        }
        return resolveFromBindings(getNamespace(), field, value, bindings);
    }

    String checkBucket(String value) {
        if (value == null || !BUCKET.matcher(value).matches()) {
            throw new IllegalArgumentException(where() + " bucket must be 3 to 255 letters, "
                    + "digits, '.', '_' or '-', starting and ending with a letter or a digit");
        }
        return value;
    }

    String checkRegion(String value) {
        if (value == null || !REGION.matcher(value).matches()) {
            throw new IllegalArgumentException(where()
                    + " region must be lowercase letters and digits in words separated by '-',"
                    + " such as eu-west-3 or auto");
        }
        return value;
    }

    /**
     * The endpoint of an S3-compatible service, or {@code null} for the AWS endpoint of the
     * region. It must resolve to an absolute http(s) URI with a host, and carry no user
     * information, query or fragment. The resolved value is never echoed: it may come from a
     * secret store.
     */
    URI endpoint(String declared, Map<String, Object> bindings) {
        if (declared == null) {
            return null;
        }
        String resolved = resolveUriFromBindings(getNamespace(), "endpoint", declared, bindings);
        URI uri;
        try {
            uri = new URI(resolved);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(where() + " endpoint is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme)) || uri.getHost() == null
                || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException(where()
                    + " endpoint must be an absolute http(s) URI with a host");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(where()
                    + " endpoint must not carry user information, a query or a fragment");
        }
        return uri;
    }

    /**
     * The credential provider: static keys rendered once from the bindings, the AWS credential
     * chain, or anonymous requests without {@code authentication}.
     */
    AwsCredentialsProvider credentials(AuthenticationSpec authentication,
            Map<String, Object> bindings) {
        if (authentication == null) {
            return AnonymousCredentialsProvider.create();
        }
        if (authentication instanceof AwsCredentialChainAuthenticationSpec) {
            // Built on start: the chain holds threads and connections until it is closed
            return null;
        }
        if (!(authentication instanceof AwsSigV4AuthenticationSpec keys)) {
            throw new IllegalArgumentException(where() + " cannot use " + authentication.getType()
                    + " authentication: use awsSigV4 or awsCredentialChain");
        }
        if (keys.getRegion() != null || keys.getService() != null
                || keys.getUnsignedPayload() != null) {
            throw new IllegalArgumentException(where() + " awsSigV4 takes no region, service or"
                    + " unsignedPayload: the region is the entry's and the service is s3");
        }
        String id = credential("accessKeyId", keys.getAccessKeyId(), bindings);
        String secret = credential("secretAccessKey", Secrets.password(keys.getSecretAccessKey()),
                bindings);
        if (keys.getSessionToken() != null) {
            String token = credential("sessionToken", keys.getSessionToken(), bindings);
            return StaticCredentialsProvider.create(
                    AwsSessionCredentials.create(id, secret, token));
        }
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(id, secret));
    }

    private String credential(String field, String template, Map<String, Object> bindings) {
        String value = template == null || template.isBlank() ? null
                : resolveFromBindings(getNamespace(), "authentication " + field, template,
                        bindings);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(where() + " awsSigV4 " + field + " is empty");
        }
        return value;
    }

    long size(String field, String declared, long fallback) {
        if (declared == null || declared.isBlank()) {
            return fallback;
        }
        try {
            return BinarySize.parse(declared);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where() + " " + field + " is not a size such as "
                    + "10MiB: " + e.getMessage());
        }
    }

    Map<String, Operation> operations(S3ClientSpec spec, long maxSize) {
        Map<String, Operation> found = new LinkedHashMap<>();
        if (spec.getResources().isEmpty()) {
            throw new IllegalArgumentException(where() + " declares no resources");
        }
        for (S3ResourceSpec resource : spec.getResources().values()) {
            if (resource.getOperations().isEmpty()) {
                throw new IllegalArgumentException(where() + " resource '" + resource.getName()
                        + "' declares no operations");
            }
            for (S3OperationSpec operation : resource.getOperations().values()) {
                if (found.containsKey(operation.getName())) {
                    throw new IllegalArgumentException(where() + " declares operation '"
                            + operation.getName() + "' twice: operation names are unique across"
                            + " the resources of an entry");
                }
                found.put(operation.getName(), operation(resource, operation, maxSize));
            }
        }
        return found;
    }

    /** Checks one operation as the schema does, since the engine loads without the schema. */
    Operation operation(S3ResourceSpec resource, S3OperationSpec spec, long entryMaxSize) {
        String name = spec.getName();
        String at = where() + " operation '" + name + "'";
        String action = spec.getAction();
        if (action == null || !S3OperationSpec.ACTIONS.contains(action)) {
            throw new IllegalArgumentException(at + " has action '" + action
                    + "': use one of get, head, put, delete, list, presignGet, presignPut");
        }
        String key = resource.getKey() != null ? resource.getKey() : "";
        String templateError = Resolver.templateError(key);
        if (templateError != null) {
            throw new IllegalArgumentException(at + " key is not a valid template: "
                    + templateError);
        }
        if (key.isEmpty() && !S3OperationSpec.LIST.equals(action)) {
            throw new IllegalArgumentException(at + " has an empty key, which only a list takes");
        }
        refuseUnless(at, action, List.of(S3OperationSpec.GET), "outputRawFormat",
                spec.getOutputRawFormat(), "outputSchema", spec.getOutputSchema(),
                "outputMediaType", spec.getOutputMediaType(), "maxBinarySize",
                spec.getMaxBinarySize());
        refuseUnless(at, action, List.of(S3OperationSpec.GET, S3OperationSpec.PUT), "maxSize",
                spec.getMaxSize());
        refuseUnless(at, action, List.of(S3OperationSpec.PUT), "body", spec.getBody());
        refuseUnless(at, action, List.of(S3OperationSpec.PUT, S3OperationSpec.PRESIGN_PUT),
                "contentType", spec.getContentType());
        refuseUnless(at, action, List.of(S3OperationSpec.LIST), "delimiter",
                spec.getDelimiter(), "maxKeys", spec.getMaxKeys(), "continuationToken",
                spec.getContinuationToken());
        refuseUnless(at, action, List.of(S3OperationSpec.PRESIGN_GET,
                S3OperationSpec.PRESIGN_PUT), "expiresIn", spec.getExpiresIn());
        if (S3OperationSpec.PUT.equals(action)) {
            if (spec.getBody() == null) {
                throw new IllegalArgumentException(at + " needs a body");
            }
            String problem = S3Bodies.check(spec.getBody());
            if (problem != null) {
                throw new IllegalArgumentException(at + " body " + problem);
            }
        }
        if (spec.getOutputRawFormat() != null
                && ConversionFormat.fromDisplay(spec.getOutputRawFormat()) == null
                && !"binary".equalsIgnoreCase(spec.getOutputRawFormat())) {
            throw new IllegalArgumentException(at + " has outputRawFormat '"
                    + spec.getOutputRawFormat() + "', which is not a known format");
        }
        if (spec.getMaxKeys() != null && (spec.getMaxKeys() < 1 || spec.getMaxKeys() > MAX_KEYS)) {
            throw new IllegalArgumentException(at + " maxKeys must be between 1 and " + MAX_KEYS);
        }
        if (spec.getMaxBinarySize() != null) {
            size("operation '" + name + "' maxBinarySize", spec.getMaxBinarySize(), 0);
        }
        Duration expiresIn = null;
        if (S3OperationSpec.PRESIGN_GET.equals(action)
                || S3OperationSpec.PRESIGN_PUT.equals(action)) {
            if (anonymous) {
                throw new IllegalArgumentException(at + " signs a URL, which needs"
                        + " authentication: awsSigV4 or awsCredentialChain");
            }
            expiresIn = expiresIn(at, spec.getExpiresIn());
        }
        long maxSize = size("operation '" + name + "' maxSize", spec.getMaxSize(), entryMaxSize);
        return new Operation(name, action, key, spec, view(spec), maxSize, expiresIn);
    }

    private static void refuseUnless(String at, String action, List<String> actions,
            Object... namesAndValues) {
        if (actions.contains(action)) {
            return;
        }
        for (int i = 0; i < namesAndValues.length; i += 2) {
            if (namesAndValues[i + 1] != null) {
                throw new IllegalArgumentException(at + " is a " + action + ", which takes no "
                        + namesAndValues[i]);
            }
        }
    }

    static Duration expiresIn(String at, String declared) {
        if (declared == null) {
            return DEFAULT_EXPIRES_IN;
        }
        Duration duration;
        try {
            duration = Duration.parse(declared);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(at + " expiresIn is not an ISO 8601 duration"
                    + " such as PT15M");
        }
        if (duration.isNegative() || duration.isZero() || duration.compareTo(MAX_EXPIRES_IN) > 0) {
            throw new IllegalArgumentException(at + " expiresIn must be positive and at most"
                    + " P7D");
        }
        return duration;
    }

    /**
     * The output declarations of an operation: a {@code get} reads {@code binary} unless it
     * declares a format; every other action answers JSON.
     */
    static ConsumedOperationView view(S3OperationSpec spec) {
        boolean get = S3OperationSpec.GET.equals(spec.getAction());
        String format = get ? (spec.getOutputRawFormat() != null ? spec.getOutputRawFormat()
                : "binary") : null;
        return new ConsumedOperationView() {
            @Override
            public String name() {
                return spec.getName();
            }

            @Override
            public List<OutputParameterSpec> outputParameters() {
                List<OutputParameterSpec> parameters = spec.getOutputParameters();
                return parameters != null ? parameters : List.of();
            }

            @Override
            public String outputRawFormat() {
                return format;
            }

            @Override
            public String outputSchema() {
                return spec.getOutputSchema();
            }

            @Override
            public String outputMediaType() {
                return spec.getOutputMediaType();
            }

            @Override
            public String maxBinarySize() {
                return spec.getMaxBinarySize();
            }
        };
    }

    // ----------------------------------------------------------------------------------------
    // SDK client
    // ----------------------------------------------------------------------------------------

    private S3Configuration serviceConfiguration() {
        return S3Configuration.builder()
                .pathStyleAccessEnabled(pathStyle)
                // Sign the whole payload rather than streaming aws-chunked signatures, which
                // several S3-compatible services do not read
                .chunkedEncodingEnabled(false)
                .build();
    }

    S3Client buildClient(AwsCredentialsProvider provider) {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(region))
                .credentialsProvider(provider)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(10))
                        .socketTimeout(Duration.ofSeconds(60)))
                .serviceConfiguration(serviceConfiguration())
                // CRC trailers and response validation are AWS defaults that several
                // S3-compatible services refuse: only when an operation requires them
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .addExecutionInterceptor(new TraceContextInterceptor())
                        .build());
        if (endpoint != null) {
            builder.endpointOverride(endpoint);
        }
        return builder.build();
    }

    S3Presigner buildPresigner(AwsCredentialsProvider provider) {
        S3Presigner.Builder builder = S3Presigner.builder()
                .region(Region.of(region))
                .credentialsProvider(provider)
                .serviceConfiguration(serviceConfiguration());
        if (endpoint != null) {
            builder.endpointOverride(endpoint);
        }
        return builder.build();
    }

    /** Puts the W3C trace context of the client span on every request, before it is signed. */
    static final class TraceContextInterceptor implements ExecutionInterceptor {

        @Override
        public SdkHttpRequest modifyHttpRequest(Context.ModifyHttpRequest context,
                ExecutionAttributes attributes) {
            Map<String, String> trace = ContractClientAdapter.traceHeaders();
            if (trace.isEmpty()) {
                return context.httpRequest();
            }
            SdkHttpRequest.Builder request = context.httpRequest().toBuilder();
            trace.forEach(request::putHeader);
            return request.build();
        }
    }

    // ----------------------------------------------------------------------------------------
    // Calls
    // ----------------------------------------------------------------------------------------

    @Override
    public boolean declaresOperation(String operationName) {
        return operations.containsKey(operationName);
    }

    @Override
    public boolean isWriteOperation(String operationName) {
        Operation operation = operations.get(operationName);
        return operation != null && operation.spec().isWrite();
    }

    /** @return the checked operations, keyed by name */
    Map<String, Operation> operations() {
        return operations;
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        Operation operation = operations.get(operationName);
        if (operation == null) {
            return null;
        }
        Map<String, Object> values = parameters != null ? parameters : Map.of();
        String at = getNamespace() + "." + operationName;
        String key = S3Keys.render(at, operation.key(), values, operation.isList());
        S3OperationSpec spec = operation.spec();
        S3Bodies.Body body = null;
        String contentType = null;
        String continuationToken = null;
        if (spec.getContentType() != null) {
            contentType = singleLine(at, "contentType",
                    render(at, "contentType", spec.getContentType(), values));
        }
        if (S3OperationSpec.PUT.equals(operation.action())) {
            body = S3Bodies.render(at, spec.getBody(), values);
        }
        // A token whose placeholder has no value starts over: the first page is asked for without
        // one, and an empty parameter map would otherwise leave the tag in the token
        if (spec.getContinuationToken() != null
                && Resolver.missingVariables(spec.getContinuationToken(), values).isEmpty()) {
            String token = Resolver.resolveMustacheTemplate(spec.getContinuationToken(), values);
            continuationToken = token == null || token.isBlank() ? null
                    : singleLine(at, "continuationToken", token);
        }
        return new S3Invocation(this, operation, key, body, contentType, continuationToken);
    }

    private static String render(String at, String field, String template,
            Map<String, Object> values) {
        List<String> missing = Resolver.missingVariables(template, values);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Unresolved template parameters in the " + field
                    + " of " + at + ": " + missing);
        }
        return Resolver.resolveMustacheTemplate(template, values);
    }

    private static String singleLine(String at, String field, String value) {
        if (value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException("Line break in the " + field + " of " + at);
        }
        return value;
    }

    /** @return the span target: the endpoint, or the AWS endpoint of the region, and the bucket */
    String spanTarget() {
        String base = endpoint != null ? endpoint.toString().replaceAll("/+$", "")
                : "https://s3." + region + ".amazonaws.com";
        return base + "/" + bucket;
    }

    /** Runs one prepared call. Never throws for a failure the service or the network reports. */
    ConsumedResult execute(S3Invocation call) {
        Operation operation = call.s3Operation();
        try {
            return switch (operation.action()) {
                case S3OperationSpec.GET -> get(call);
                case S3OperationSpec.HEAD -> head(call);
                case S3OperationSpec.PUT -> put(call);
                case S3OperationSpec.DELETE -> delete(call);
                case S3OperationSpec.LIST -> list(call);
                default -> presign(call);
            };
        } catch (SdkException e) {
            log(operation, e);
            return S3Failures.of(operation.view(), e);
        } catch (IllegalStateException e) {
            // The adapter stopped before or during the call: its client is closed
            if (!isStopped()) {
                throw e;
            }
            LOGGER.warning(() -> "S3 operation " + getNamespace() + "." + operation.name()
                    + " failed: the adapter is stopped");
            return S3ConsumedResult.failure(operation.view(), 503, S3Failures.reason(503),
                    new S3Failures.S3ClientException("the adapter is stopped"), null);
        }
    }

    private ConsumedResult get(S3Invocation call) {
        Operation operation = call.s3Operation();
        try (ResponseInputStream<GetObjectResponse> in = clients().client().getObject(
                r -> r.bucket(bucket).key(call.key()))) {
            GetObjectResponse response = in.response();
            Long length = response.contentLength();
            if (length != null && length > operation.maxSize()) {
                in.abort();
                return tooLarge(operation);
            }
            byte[] bytes = in.readNBytes((int) Math.min(operation.maxSize() + 1,
                    Integer.MAX_VALUE - 8L));
            if (bytes.length > operation.maxSize()) {
                in.abort();
                return tooLarge(operation);
            }
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Length", String.valueOf(bytes.length));
            putIfPresent(headers, "Content-Type", response.contentType());
            putIfPresent(headers, "ETag", response.eTag());
            if (response.lastModified() != null) {
                headers.put("Last-Modified", response.lastModified().toString());
            }
            return S3ConsumedResult.object(operation.view(), bytes, response.contentType(),
                    headers);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "S3 operation {0}.{1} could not read the object: {2}",
                    new Object[] {getNamespace(), operation.name(), e.getClass().getSimpleName()});
            return S3ConsumedResult.failure(operation.view(), 502, S3Failures.reason(502),
                    new S3Failures.S3ClientException("the object could not be read"),
                    S3Failures.UNREACHABLE);
        }
    }

    private S3ConsumedResult tooLarge(Operation operation) {
        return S3ConsumedResult.failure(operation.view(), 502,
                "The object is larger than maxSize",
                new S3Failures.S3ClientException("the object is larger than "
                        + operation.maxSize() + " bytes"), null);
    }

    private ConsumedResult head(S3Invocation call) {
        HeadObjectResponse response = clients().client()
                .headObject(r -> r.bucket(bucket).key(call.key()));
        ObjectNode document = JSON.createObjectNode();
        document.put("key", call.key());
        if (response.contentLength() != null) {
            document.put("contentLength", response.contentLength());
        }
        putIfPresent(document, "contentType", response.contentType());
        putIfPresent(document, "eTag", response.eTag());
        if (response.lastModified() != null) {
            document.put("lastModified", response.lastModified().toString());
        }
        ObjectNode metadata = document.putObject("metadata");
        if (response.metadata() != null) {
            response.metadata().forEach(metadata::put);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (response.contentLength() != null) {
            headers.put("Content-Length", String.valueOf(response.contentLength()));
        }
        putIfPresent(headers, "Content-Type", response.contentType());
        putIfPresent(headers, "ETag", response.eTag());
        return S3ConsumedResult.document(call.s3Operation().view(), document, headers);
    }

    private ConsumedResult put(S3Invocation call) {
        Operation operation = call.s3Operation();
        S3Bodies.Body body = call.body();
        if (body.bytes().length > operation.maxSize()) {
            return S3ConsumedResult.failure(operation.view(), 413, S3Failures.reason(413),
                    new S3Failures.S3ClientException("the body is larger than "
                            + operation.maxSize() + " bytes"), null);
        }
        String contentType = call.contentType() != null ? call.contentType() : body.mediaType();
        PutObjectResponse response = clients().client()
                .putObject(r -> r.bucket(bucket).key(call.key())
                        .contentType(contentType).contentLength((long) body.bytes().length),
                        RequestBody.fromBytes(body.bytes()));
        ObjectNode document = JSON.createObjectNode();
        document.put("key", call.key());
        putIfPresent(document, "eTag", response.eTag());
        putIfPresent(document, "versionId", response.versionId());
        return S3ConsumedResult.document(operation.view(), document, Map.of());
    }

    private ConsumedResult delete(S3Invocation call) {
        clients().client().deleteObject(r -> r.bucket(bucket).key(call.key()));
        ObjectNode document = JSON.createObjectNode();
        document.put("key", call.key());
        return S3ConsumedResult.document(call.s3Operation().view(), document, Map.of());
    }

    private ConsumedResult list(S3Invocation call) {
        S3OperationSpec spec = call.s3Operation().spec();
        ListObjectsV2Request.Builder request = ListObjectsV2Request.builder().bucket(bucket)
                .maxKeys(spec.getMaxKeys() != null ? spec.getMaxKeys() : MAX_KEYS);
        if (!call.key().isEmpty()) {
            request.prefix(call.key());
        }
        if (spec.getDelimiter() != null) {
            request.delimiter(spec.getDelimiter());
        }
        if (call.continuationToken() != null) {
            request.continuationToken(call.continuationToken());
        }
        ListObjectsV2Response response = clients().client().listObjectsV2(request.build());
        ObjectNode document = JSON.createObjectNode();
        ArrayNode objects = document.putArray("objects");
        for (S3Object object : response.contents()) {
            ObjectNode entry = objects.addObject();
            entry.put("key", object.key());
            if (object.size() != null) {
                entry.put("size", object.size());
            }
            if (object.lastModified() != null) {
                entry.put("lastModified", object.lastModified().toString());
            }
            putIfPresent(entry, "eTag", object.eTag());
        }
        ArrayNode prefixes = document.putArray("prefixes");
        for (CommonPrefix prefix : response.commonPrefixes()) {
            prefixes.add(prefix.prefix());
        }
        document.put("truncated", Boolean.TRUE.equals(response.isTruncated()));
        if (response.nextContinuationToken() != null) {
            document.put("nextContinuationToken", response.nextContinuationToken());
        }
        return S3ConsumedResult.document(call.s3Operation().view(), document, Map.of());
    }

    private ConsumedResult presign(S3Invocation call) {
        Operation operation = call.s3Operation();
        PresignedRequest presigned;
        if (S3OperationSpec.PRESIGN_GET.equals(operation.action())) {
            presigned = clients().presigner()
                    .presignGetObject(r -> r.signatureDuration(operation.expiresIn())
                            .getObjectRequest(g -> g.bucket(bucket).key(call.key())));
        } else {
            presigned = clients().presigner()
                    .presignPutObject(r -> r.signatureDuration(operation.expiresIn())
                            .putObjectRequest(p -> p.bucket(bucket).key(call.key())
                                    .contentType(call.contentType())));
        }
        ObjectNode document = JSON.createObjectNode();
        document.put("url", presigned.url().toString());
        document.put("method", presigned.httpRequest().method().name());
        document.put("expiresAt", presigned.expiration().toString());
        ObjectNode headers = document.putObject("headers");
        presigned.signedHeaders().forEach((name, values) -> {
            if (!"host".equalsIgnoreCase(name) && !values.isEmpty()) {
                headers.put(name, String.join(",", values));
            }
        });
        return S3ConsumedResult.document(operation.view(), document, Map.of());
    }

    private static void putIfPresent(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static void putIfPresent(Map<String, String> map, String name, String value) {
        if (value != null) {
            map.put(name, value);
        }
    }

    /** Logs a failure with the service's status, error code and request ID, never its message. */
    private void log(Operation operation, SdkException e) {
        String detail;
        if (e instanceof AwsServiceException service) {
            detail = S3Failures.describe(service);
        } else if (S3Failures.ioCause(e) != null) {
            detail = "no answer (" + S3Failures.ioCause(e).getClass().getSimpleName() + ")";
        } else {
            detail = "no request sent (" + e.getClass().getSimpleName() + ")";
        }
        LOGGER.log(Level.WARNING, "S3 operation {0}.{1} failed: {2}",
                new Object[] {getNamespace(), operation.name(), detail});
    }

    /** @return the SDK operation name of an action, for the span name */
    static String sdkOperation(String action) {
        return switch (action) {
            case S3OperationSpec.GET -> "GetObject";
            case S3OperationSpec.HEAD -> "HeadObject";
            case S3OperationSpec.PUT -> "PutObject";
            case S3OperationSpec.DELETE -> "DeleteObject";
            case S3OperationSpec.LIST -> "ListObjectsV2";
            case S3OperationSpec.PRESIGN_GET -> "PresignGetObject";
            default -> "PresignPutObject";
        };
    }

    /**
     * Builds the SDK client, the presigner and, for {@code awsCredentialChain}, the credential
     * chain. Nothing is built before, so a capability rejected after its adapters were created
     * leaks nothing; the client opens connections on the first call.
     */
    @Override
    public void start() {
        startClients();
    }

    private synchronized Clients startClients() {
        stopped = false;
        if (clients == null) {
            AwsCredentialsProvider provider = credentials != null ? credentials
                    : DefaultCredentialsProvider.builder().build();
            S3Client client = null;
            try {
                client = buildClient(provider);
                clients = new Clients(client, buildPresigner(provider), provider);
            } catch (RuntimeException e) {
                close(client);
                close(provider);
                throw e;
            }
        }
        return clients;
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    /** Closes what {@link #start()} built; the adapter can start again. */
    @Override
    public synchronized void stop() {
        stopped = true;
        Clients started = clients;
        clients = null;
        if (started != null) {
            close(started.client());
            close(started.presigner());
            close(started.credentials());
        }
    }

    private static void close(Object closeable) {
        if (closeable instanceof SdkAutoCloseable sdk) {
            sdk.close();
        } else if (closeable instanceof AutoCloseable other) {
            try {
                other.close();
            } catch (Exception e) {
                // Nothing to do: the adapter is stopping
            }
        }
    }

    /**
     * @return the started SDK objects, starting the adapter on a call made before start
     * @throws IllegalStateException once the adapter is stopped, until it starts again
     */
    private Clients clients() {
        Clients started = clients;
        if (started != null) {
            return started;
        }
        synchronized (this) {
            if (stopped) {
                throw new IllegalStateException("The S3 adapter is stopped");
            }
            return startClients();
        }
    }
}
