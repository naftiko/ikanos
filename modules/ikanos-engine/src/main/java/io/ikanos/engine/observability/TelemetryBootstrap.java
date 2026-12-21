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
package io.ikanos.engine.observability;

import static io.ikanos.engine.observability.OtelNullSafety.nonNull;
import static io.ikanos.engine.observability.OtelNullSafety.nonNullLongKey;
import static io.ikanos.engine.observability.OtelNullSafety.nonNullStringKey;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.ikanos.spec.observability.ObservabilitySpec;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * Bootstraps the OpenTelemetry SDK for the Naftiko engine.
 *
 * <p>Initialized once in {@code Capability} during startup. Uses OTel autoconfigure
 * ({@code OTEL_EXPORTER_*} env vars) for zero-config in Docker/K8s, with a fallback
 * to sensible defaults.</p>
 *
 * <p>Provides a singleton {@link Tracer} for span creation across the engine.</p>
 */
public class TelemetryBootstrap {

    static final String INSTRUMENTATION_NAME = "io.ikanos.engine";

    /**
     * SLF4J MDC key for the current trace id. Must match the {@code %X{trace_id}} token in
     * the {@code logback.xml} of {@code ikanos-cli}. See issue #548.
     */
    public static final String MDC_TRACE_ID = "trace_id";

    /**
     * SLF4J MDC key for the current span id. Must match the {@code %X{span_id}} token in
     * the {@code logback.xml} of {@code ikanos-cli}. See issue #548.
     */
    public static final String MDC_SPAN_ID = "span_id";

    /**
     * SLF4J MDC key for the agent behind the current MCP request, when the adapter's
     * {@code trust} block resolves one (issue #483).
     */
    public static final String MDC_AGENT_ID = "agent_id";

    public static final AttributeKey<String> ATTR_ADAPTER_TYPE = AttributeKey.stringKey("ikanos.adapter.type");
    public static final AttributeKey<String> ATTR_CAPABILITY = AttributeKey.stringKey("ikanos.capability");
    public static final AttributeKey<String> ATTR_OPERATION_ID = AttributeKey.stringKey("ikanos.operation.id");
    public static final AttributeKey<String> ATTR_NAMESPACE = AttributeKey.stringKey("ikanos.namespace");
    public static final AttributeKey<Long> ATTR_STEP_INDEX = AttributeKey.longKey("ikanos.step.index");
    public static final AttributeKey<String> ATTR_STEP_CALL = AttributeKey.stringKey("ikanos.step.call");
    public static final AttributeKey<String> ATTR_STEP_NAME = AttributeKey.stringKey("ikanos.step.name");
    public static final AttributeKey<Long> ATTR_STEP_ITEMS = AttributeKey.longKey("ikanos.step.items");
    public static final AttributeKey<Long> ATTR_STEP_ITEM = AttributeKey.longKey("ikanos.step.item");
    public static final AttributeKey<String> ATTR_STEP_PATH = AttributeKey.stringKey("ikanos.step.path");
    public static final AttributeKey<String> ATTR_STEP_MATCH = AttributeKey.stringKey("ikanos.step.match");
    public static final AttributeKey<String> ATTR_STEP_SCRIPT_FILE = AttributeKey.stringKey("ikanos.step.script.file");
    public static final AttributeKey<String> ATTR_STEP_SCRIPT_LANGUAGE = AttributeKey.stringKey("ikanos.step.script.language");
    public static final AttributeKey<String> ATTR_HTTP_METHOD = AttributeKey.stringKey("http.request.method");
    public static final AttributeKey<String> ATTR_HTTP_URL = AttributeKey.stringKey("url.full");
    public static final AttributeKey<Long> ATTR_HTTP_STATUS_CODE = AttributeKey.longKey("http.response.status_code");
    public static final AttributeKey<String> ATTR_AGGREGATE_REF = AttributeKey.stringKey("ikanos.aggregate.ref");
    /** The calling agent, following the OpenTelemetry GenAI semantic conventions (issue #483). */
    public static final AttributeKey<String> ATTR_AGENT_ID = AttributeKey.stringKey("gen_ai.agent.id");
    /** How the agent id was obtained: {@code forwarded} (asserted) or {@code verified} (token). */
    public static final AttributeKey<String> ATTR_AGENT_ID_SOURCE = AttributeKey.stringKey("ikanos.agent.id.source");
    /** Who presented the agent's token (RFC 8693 {@code act}), e.g. a token-exchanging gateway. */
    public static final AttributeKey<String> ATTR_AGENT_ACTOR_ID = AttributeKey.stringKey("ikanos.agent.actor.id");
    /** How an MCP request is advertised tools: {@code listed} or {@code deferred}. */
    public static final AttributeKey<String> ATTR_TOOL_SEARCH_VARIANT = AttributeKey.stringKey("ikanos.mcp.tool_search.variant");
    /** Number of tools a search returned. */
    public static final AttributeKey<Long> ATTR_TOOL_SEARCH_RESULT_COUNT = AttributeKey.longKey("ikanos.mcp.tool_search.result_count");
    /** Name of the best-matching tool of a search, when there is one. */
    public static final AttributeKey<String> ATTR_TOOL_SEARCH_TOP_TOOL = AttributeKey.stringKey("ikanos.mcp.tool_search.top_tool");
    /** Names of the filters a search used, comma-separated; never their values, nor the query. */
    public static final AttributeKey<String> ATTR_TOOL_SEARCH_FILTERS = AttributeKey.stringKey("ikanos.mcp.tool_search.filters");
    /** Set when a search could not run because the provider is missing or failed. */
    public static final AttributeKey<Boolean> ATTR_TOOL_SEARCH_UNAVAILABLE = AttributeKey.booleanKey("ikanos.mcp.tool_search.unavailable");

    private static final TelemetryBootstrap NOOP = new TelemetryBootstrap(OpenTelemetry.noop());

    /**
     * Holds the current global instance. Replaced atomically by {@link #init(String, ObservabilitySpec)},
     * {@link #init(OpenTelemetry)}, and {@link #reset()}. Reads are lock-free via {@link #get()}.
     * {@code null} means "not initialized" — readers fall back to {@link #NOOP}.
     * (See SonarQube {@code java:S3077}.)
     */
    private static final AtomicReference<TelemetryBootstrap> INSTANCE = new AtomicReference<>();

    private final OpenTelemetry openTelemetry;
    private final Tracer tracer;
    private final EngineMetrics metrics;
    // When false, all span/metric recording is skipped with zero overhead (no string
    // concatenation, no Attributes allocation, no virtual dispatch on noop objects).
    private final boolean enabled;
    // Null when OTel is noop. Holds every OpenTelemetry SDK object (metric reader, span
    // processor slot). Only SdkTelemetry refers to SDK types, so the noop path never loads
    // them when the optional SDK is absent (#800).
    private final SdkTelemetry sdk;

    private static final Logger logger = Logger.getLogger(TelemetryBootstrap.class.getName());

    private static final String AUTOCONFIGURE_CLASS =
            "io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk";

    TelemetryBootstrap(OpenTelemetry openTelemetry) {
        this(openTelemetry, null, false);
    }

    private TelemetryBootstrap(SdkTelemetry sdk) {
        this(sdk.openTelemetry(), sdk, true);
    }

    private TelemetryBootstrap(OpenTelemetry openTelemetry, SdkTelemetry sdk, boolean enabled) {
        this.openTelemetry = openTelemetry;
        this.tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        Meter meter = openTelemetry.getMeter(INSTRUMENTATION_NAME);
        this.metrics = new EngineMetrics(meter, enabled);
        this.sdk = sdk;
        this.enabled = enabled;
    }

    /**
     * Initialize the global TelemetryBootstrap instance with auto-configured SDK.
     *
     * <p>If the OTel SDK is not on the classpath (e.g. when Naftiko is embedded as a library),
     * falls back to a no-op instance so all span calls become zero-cost.</p>
     */
    public static TelemetryBootstrap init(String serviceName) {
        return init(serviceName, null);
    }

    /**
     * Initialize with spec-driven observability configuration.
     *
     * <p>When {@code observabilitySpec} is non-null and {@code enabled} is {@code false},
     * telemetry is disabled entirely (no SDK init, no overhead). Otherwise the spec's
     * sampling rate, propagation format, and OTLP endpoint are applied as SDK property
     * overrides — values not set in the spec fall through to OTel env vars.</p>
     */
    public static TelemetryBootstrap init(String serviceName, ObservabilitySpec observabilitySpec) {
        if (observabilitySpec != null && !observabilitySpec.isEnabled()) {
            logger.info("Observability disabled via spec — telemetry off");
            INSTANCE.set(NOOP);
            return NOOP;
        }
        TelemetryBootstrap newInstance;
        try {
            Class.forName(AUTOCONFIGURE_CLASS);
            newInstance = new TelemetryBootstrap(
                    SdkTelemetry.autoConfigure(serviceName, buildSpecProperties(observabilitySpec)));
        } catch (ClassNotFoundException e) {
            logger.info("OpenTelemetry SDK not on classpath — telemetry disabled");
            newInstance = NOOP;
        } catch (LinkageError | RuntimeException e) {
            logger.warning("OpenTelemetry SDK initialization failed \u2014 telemetry disabled: "
                    + e.getMessage());
            newInstance = NOOP;
        }
        INSTANCE.set(newInstance);
        return newInstance;
    }

    /**
     * Converts spec-driven observability settings into OTel autoconfigure property overrides.
     */
    static Map<String, String> buildSpecProperties(ObservabilitySpec spec) {
        Map<String, String> props = new HashMap<>();
        if (spec == null) {
            // No observability spec — default to none to avoid spurious connection errors
            // to localhost:4317 (e.g. inside Docker). OTel env vars still take precedence.
            props.put("otel.traces.exporter", "none");
            props.put("otel.metrics.exporter", "none");
            props.put("otel.logs.exporter", "none");
            return props;
        }
        if (spec.getTraces() != null) {
            double sampling = spec.getTraces().getSampling();
            if (sampling < 1.0) {
                props.put("otel.traces.sampler", "traceidratio");
                props.put("otel.traces.sampler.arg", String.valueOf(sampling));
            }
            String propagation = spec.getTraces().getPropagation();
            if (propagation != null) {
                String propagators = "w3c".equals(propagation)
                        ? "tracecontext,baggage"
                        : "b3multi";
                props.put("otel.propagators", propagators);
            }
        }
        boolean hasOtlpEndpoint = spec.getExporters() != null
                && spec.getExporters().getOtlp() != null
                && spec.getExporters().getOtlp().getEndpoint() != null
                && !spec.getExporters().getOtlp().getEndpoint().isBlank();
        if (hasOtlpEndpoint) {
            props.put("otel.exporter.otlp.endpoint", spec.getExporters().getOtlp().getEndpoint());
        } else {
            // No OTLP endpoint in spec — default to none to avoid spurious connection errors
            // to localhost:4317 (e.g. inside Docker). OTel env vars still take precedence.
            String envEndpoint = System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT");
            if (envEndpoint == null || envEndpoint.isBlank()) {
                props.putIfAbsent("otel.traces.exporter", "none");
                props.putIfAbsent("otel.metrics.exporter", "none");
                props.putIfAbsent("otel.logs.exporter", "none");
            }
        }
        return props;
    }

    /**
     * Initialize with a provided OpenTelemetry instance (for testing).
     */
    public static TelemetryBootstrap init(OpenTelemetry openTelemetry) {
        TelemetryBootstrap newInstance = new TelemetryBootstrap(openTelemetry, null, true);
        INSTANCE.set(newInstance);
        return newInstance;
    }

    /**
     * Get the global instance, or a no-op instance if not initialized.
     */
    public static TelemetryBootstrap get() {
        TelemetryBootstrap current = INSTANCE.get();
        return current != null ? current : NOOP;
    }

    /**
     * Reset the global instance. <strong>Test-only</strong> — do not call from production code.
     */
    public static void reset() {
        INSTANCE.set(null);
    }

    public OpenTelemetry getOpenTelemetry() {
        return openTelemetry;
    }

    public Tracer getTracer() {
        return tracer;
    }

    public EngineMetrics getMetrics() {
        return metrics;
    }

    /**
     * Returns {@code true} when telemetry is enabled (not noop mode).
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Returns {@code true} when the OTel SDK is active (not noop mode).
     */
    public boolean isSdkActive() {
        return sdk != null;
    }

    /**
     * Collect all OTel metrics and serialize them in Prometheus exposition text format.
     * Returns {@code null} when the OTel SDK is not active (noop mode).
     */
    public String collectPrometheusMetrics() {
        return sdk != null ? sdk.collectPrometheusMetrics() : null;
    }

    /**
     * Register a {@code io.opentelemetry.sdk.trace.SpanProcessor} to receive completed spans.
     *
     * <p>Used by the control adapter to wire the {@code TraceCapturingSpanProcessor} after
     * the OTel SDK has already been built. Has no effect in noop mode (SDK absent). Typed
     * {@code Object} so this signature does not reference an SDK type (#800).</p>
     */
    public void registerSpanProcessor(Object spanProcessor) {
        if (sdk != null) {
            sdk.registerSpanProcessor(spanProcessor);
        }
    }

    /**
     * Start a SERVER span for an inbound adapter request.
     */
    public Span startServerSpan(String adapterType, String operationId) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder(adapterType + ".request")
            .setSpanKind(SpanKind.SERVER);
        setStringAttribute(builder, ATTR_ADAPTER_TYPE, adapterType);
        setStringAttribute(builder, ATTR_OPERATION_ID,
            operationId != null ? operationId : "unknown");
        return builder.startSpan();
    }

    /**
     * Start a span for an inbound adapter request with parent context and HTTP method.
     *
     * <p>When the extracted context carries a valid remote parent (i.e. the inbound request
     * contained a {@code traceparent} header), the span is INTERNAL because the true SERVER
     * span lives in the upstream caller.  Otherwise this is the entry point and the span
     * is SERVER.</p>
     */
    public Span startServerSpan(String adapterType, String operationId,
            io.opentelemetry.context.Context parentContext, String httpMethod,
            String capabilityName) {
        if (!enabled) return Span.getInvalid();
        boolean hasRemoteParent = parentContext != null
                && Span.fromContext(parentContext).getSpanContext().isValid()
                && Span.fromContext(parentContext).getSpanContext().isRemote();
        SpanKind kind = hasRemoteParent ? SpanKind.INTERNAL : SpanKind.SERVER;
        SpanBuilder builder = tracer.spanBuilder(adapterType + ".request")
                .setSpanKind(kind);
        setStringAttribute(builder, ATTR_ADAPTER_TYPE, adapterType);
        setStringAttribute(builder, ATTR_OPERATION_ID,
                operationId != null ? operationId : "unknown");
        if (parentContext != null) {
            builder.setParent(parentContext);
        }
        if (httpMethod != null) {
            setStringAttribute(builder, ATTR_HTTP_METHOD, httpMethod);
        }
        if (capabilityName != null) {
            setStringAttribute(builder, ATTR_CAPABILITY, capabilityName);
        }
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for a call step.
     */
    public Span startStepCallSpan(int stepIndex, String call, String namespace) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.call")
                .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_CALL, call != null ? call : "unknown");
        if (namespace != null) {
            setStringAttribute(builder, ATTR_NAMESPACE, namespace);
        }
        return builder.startSpan();
    }

    /**
     * Records a step its {@code onlyIf} guard skipped, as an INTERNAL {@code step.skip} span that
     * ends at once. A guarded step that runs gets the span of its type instead.
     */
    public void recordStepSkipped(int stepIndex, String name) {
        if (!enabled) return;
        SpanBuilder builder = tracer.spanBuilder("step.skip")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_NAME, name != null ? name : "unknown");
        builder.startSpan().end();
    }

    /** Start an INTERNAL span for a {@code parallel} step, the parent of its track spans. */
    public Span startStepParallelSpan(int stepIndex, String name) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.parallel")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_NAME, name != null ? name : "unknown");
        return builder.startSpan();
    }

    /** Start an INTERNAL span for a {@code forEach} step, the parent of its item spans. */
    public Span startStepForEachSpan(int stepIndex, String name, int items) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.forEach")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_NAME, name != null ? name : "unknown");
        setLongAttribute(builder, ATTR_STEP_ITEMS, items);
        return builder.startSpan();
    }

    /** Start an INTERNAL span for a {@code choice} step, naming the path it took. */
    public Span startStepChoiceSpan(int stepIndex, String name, String path) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.choice")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_NAME, name != null ? name : "unknown");
        setStringAttribute(builder, ATTR_STEP_PATH, path);
        return builder.startSpan();
    }

    /** Start an INTERNAL span for one item of a {@code forEach} step. */
    public Span startStepItemSpan(int item) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.item")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_ITEM, item);
        return builder.startSpan();
    }

    /** Start an INTERNAL span for one track of a {@code parallel} step. */
    public Span startStepTrackSpan(String name) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.track")
            .setSpanKind(SpanKind.INTERNAL);
        setStringAttribute(builder, ATTR_STEP_NAME, name != null ? name : "unknown");
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for a lookup step.
     */
    public Span startStepLookupSpan(int stepIndex, String match) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.lookup")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_MATCH, match != null ? match : "unknown");
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for a script step.
     */
    public Span startStepScriptSpan(int stepIndex, String file, String language) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("step.script")
            .setSpanKind(SpanKind.INTERNAL);
        setLongAttribute(builder, ATTR_STEP_INDEX, stepIndex);
        setStringAttribute(builder, ATTR_STEP_SCRIPT_FILE, file != null ? file : "unknown");
        setStringAttribute(builder, ATTR_STEP_SCRIPT_LANGUAGE,
            language != null ? language : "unknown");
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for an aggregate function execution.
     */
    public Span startAggregateFlowSpan(String ref) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("aggregate.flow")
            .setSpanKind(SpanKind.INTERNAL);
        setStringAttribute(builder, ATTR_AGGREGATE_REF, ref != null ? ref : "unknown");
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for MCP tool handling.
     *
     * <p>ToolHandler is not a network entry point — the SERVER span belongs
     * to the MCP server (RestletMcpServer).  This span captures the tool-dispatch logic.</p>
     */
    public Span startToolHandlerSpan(String toolName) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("mcp.tool")
            .setSpanKind(SpanKind.INTERNAL);
        setStringAttribute(builder, ATTR_ADAPTER_TYPE, "mcp");
        setStringAttribute(builder, ATTR_OPERATION_ID, toolName != null ? toolName : "unknown");
        return builder.startSpan();
    }

    /**
     * Start an INTERNAL span for one MCP tool search ({@code mcp.tool_search}). The query text is
     * never recorded, since it may hold user data; callers add the result count, the top tool and
     * the names of the filters used.
     *
     * @param namespace the MCP endpoint namespace
     * @return the started span, or an invalid span when telemetry is disabled
     */
    public Span startToolSearchSpan(String namespace) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("mcp.tool_search")
            .setSpanKind(SpanKind.INTERNAL);
        setStringAttribute(builder, ATTR_ADAPTER_TYPE, "mcp");
        setStringAttribute(builder, ATTR_TOOL_SEARCH_VARIANT, "deferred");
        if (namespace != null) {
            setStringAttribute(builder, ATTR_NAMESPACE, namespace);
        }
        return builder.startSpan();
    }

    /**
     * Start the INTERNAL span of one flow run through the {@code run-flow} meta-tool of code mode.
     * Its attributes (the flow hash, the caller's subject, the outcome and the plan) are set by the
     * caller; each tool the flow calls gets a child span.
     */
    public Span startCodeModeRunSpan(String namespace) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("ikanos.code_mode.run")
            .setSpanKind(SpanKind.INTERNAL);
        setStringAttribute(builder, ATTR_ADAPTER_TYPE, "mcp");
        if (namespace != null) {
            setStringAttribute(builder, ATTR_NAMESPACE, namespace);
        }
        return builder.startSpan();
    }

    /**
     * Start a CLIENT span for an outbound HTTP call. {@code url.full} carries the target without
     * its query values or user information ({@link #redactUrl(String)}).
     */
    public Span startClientSpan(String method, String url, String namespace) {
        if (!enabled) return Span.getInvalid();
        SpanBuilder builder = tracer.spanBuilder("http.client." + (method != null ? method : "UNKNOWN"))
                .setSpanKind(SpanKind.CLIENT);
        setStringAttribute(builder, ATTR_HTTP_METHOD, method != null ? method : "UNKNOWN");
        setStringAttribute(builder, ATTR_HTTP_URL, url != null ? redactUrl(url) : "unknown");
        if (namespace != null) {
            setStringAttribute(builder, ATTR_NAMESPACE, namespace);
        }
        return builder.startSpan();
    }

    /** What replaces a redacted part of a URL, as OpenTelemetry's semantic conventions write it. */
    static final String REDACTED = "REDACTED";

    /** A URL scheme followed by {@code ://}. */
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");

    /** A URL inside free text: a scheme, {@code ://}, then everything up to the next blank. */
    private static final Pattern URL_IN_TEXT = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://\\S+");

    /** A host (registered name or bracketed IP literal) with an optional port. */
    private static final Pattern HOST_AND_PORT = Pattern.compile(
            "(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9._~%!$&'()*+,;=-]*)(:[0-9]*)?");

    /**
     * A URL as a span may record it: each query value, and the user information, replaced by
     * {@link #REDACTED}, and the fragment left out. Query values and user information can hold a
     * credential or a caller's data, and traces often reach a wider audience than the call.
     * Parameter names stay, so the span still shows which parameters were sent; an element
     * without {@code =} is redacted whole, since it is a value with no name. Query elements are
     * split on {@code &} only, so an element holding {@code ;} is redacted as one value.
     *
     * <p>User information is recorded as {@code REDACTED:REDACTED@}, or {@code REDACTED@} when it
     * has no {@code :}. The host is the one after the last {@code @} of the authority. When no
     * host follows it, as when the user information holds an unencoded {@code /}, {@code ?} or
     * {@code #}, the host is the one after the last {@code @} of the URL that a host follows, and
     * everything before it is redacted; when there is none, only the scheme is kept. User
     * information holding both an unencoded {@code @} and one of those characters cannot be told
     * apart from a path or a query, and may be partly recorded. The path is recorded as sent: a
     * credential carried in a path segment is not redacted.
     *
     * @param url the URL as sent
     * @return the URL to record
     */
    static String redactUrl(String url) {
        Matcher scheme = SCHEME.matcher(url);
        String authority = "";
        String rest = url;
        if (scheme.find()) {
            int start = scheme.end();
            int end = endOfAuthority(url, start);
            int at = url.lastIndexOf('@', end - 1);
            if (HOST_AND_PORT.matcher(url.substring(start, end)).matches()) {
                at = -1;
            } else if (at < start || !isHostAt(url, at)) {
                at = lastHostAt(url, start);
                if (at < 0) {
                    return url.substring(0, start) + REDACTED;
                }
                end = endOfAuthority(url, at + 1);
            }
            authority = url.substring(0, start);
            if (at >= start) {
                authority += url.substring(start, at).indexOf(':') >= 0
                        ? REDACTED + ":" + REDACTED
                        : REDACTED;
                authority += url.substring(at, end);
            } else {
                authority += url.substring(start, end);
            }
            rest = url.substring(end);
        }
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            rest = rest.substring(0, hash);
        }
        int question = rest.indexOf('?');
        if (question < 0) {
            return authority + rest;
        }
        StringBuilder redacted = new StringBuilder(authority)
                .append(rest, 0, question + 1);
        String[] elements = rest.substring(question + 1).split("&", -1);
        for (int i = 0; i < elements.length; i++) {
            if (i > 0) {
                redacted.append('&');
            }
            String element = elements[i];
            int equals = element.indexOf('=');
            if (equals >= 0) {
                redacted.append(element, 0, equals + 1).append(REDACTED);
            } else if (!element.isEmpty()) {
                redacted.append(REDACTED);
            }
        }
        return redacted.toString();
    }

    /** The index of the first {@code /}, {@code ?} or {@code #} from {@code from}, or the length. */
    private static int endOfAuthority(String url, int from) {
        for (int i = from; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                return i;
            }
        }
        return url.length();
    }

    /** Whether a host, and nothing else, follows the {@code @} at {@code at}. */
    private static boolean isHostAt(String url, int at) {
        return HOST_AND_PORT.matcher(url.substring(at + 1, endOfAuthority(url, at + 1))).matches();
    }

    /** The last {@code @} from {@code start} that a host follows, or -1. */
    private static int lastHostAt(String url, int start) {
        for (int at = url.lastIndexOf('@'); at >= start; at = url.lastIndexOf('@', at - 1)) {
            if (isHostAt(url, at)) {
                return at;
            }
        }
        return -1;
    }

    /**
     * Free text, such as an error message or a stack trace, with each URL in it passed through
     * {@link #redactUrl(String)}. A URL runs from its scheme to the next blank.
     *
     * @param text the text to record
     * @return the text with its URLs redacted
     */
    static String redactText(String text) {
        Matcher url = URL_IN_TEXT.matcher(text);
        StringBuilder redacted = new StringBuilder();
        while (url.find()) {
            url.appendReplacement(redacted, Matcher.quoteReplacement(redactUrl(url.group())));
        }
        url.appendTail(redacted);
        return redacted.toString();
    }

    private static void setStringAttribute(SpanBuilder builder, AttributeKey<String> key,
            String value) {
        builder.setAttribute(nonNullStringKey(key), nonNull(value));
    }

    private static void setLongAttribute(SpanBuilder builder, AttributeKey<Long> key, long value) {
        builder.setAttribute(nonNullLongKey(key), value);
    }

    /**
     * Record an error on a span: an {@code exception} event and an error status. The message and
     * the stack trace go through {@link #redactText(String)}, so a URL in them is recorded as
     * {@code url.full} is.
     */
    public static void recordError(Span span, Throwable error) {
        if (span != null && error != null) {
            String type = error.getClass().getName();
            String message = error.getMessage() != null ? redactText(error.getMessage()) : null;
            StringWriter stackTrace = new StringWriter();
            error.printStackTrace(new PrintWriter(stackTrace));
            AttributesBuilder event = Attributes.builder()
                    .put(nonNullStringKey(EXCEPTION_TYPE), nonNull(type))
                    .put(nonNullStringKey(EXCEPTION_STACKTRACE),
                            nonNull(redactText(stackTrace.toString())));
            if (message != null) {
                event.put(nonNullStringKey(EXCEPTION_MESSAGE), message);
            }
            span.addEvent("exception", nonNull(event.build()));
            span.setStatus(StatusCode.ERROR, nonNull(message != null ? message : type));
        }
    }

    static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    static final AttributeKey<String> EXCEPTION_MESSAGE =
            AttributeKey.stringKey("exception.message");
    static final AttributeKey<String> EXCEPTION_STACKTRACE =
            AttributeKey.stringKey("exception.stacktrace");

    /**
     * End a span safely.
     */
    public static void endSpan(Span span) {
        if (span != null) {
            span.end();
        }
    }

    /**
     * Records the agent behind the current request on {@code span} ({@link #ATTR_AGENT_ID},
     * {@link #ATTR_AGENT_ID_SOURCE}, and {@link #ATTR_AGENT_ACTOR_ID} when an actor is known) and
     * in the MDC ({@link #MDC_AGENT_ID}). Cleared by {@link #clearMdc()}.
     */
    public static void recordAgentIdentity(Span span, String agentId, String source,
            String actorId) {
        if (agentId == null) return;
        if (span != null) {
            span.setAttribute(nonNullStringKey(ATTR_AGENT_ID), agentId);
            if (source != null) {
                span.setAttribute(nonNullStringKey(ATTR_AGENT_ID_SOURCE), source);
            }
            if (actorId != null) {
                span.setAttribute(nonNullStringKey(ATTR_AGENT_ACTOR_ID), actorId);
            }
        }
        MDC.put(MDC_AGENT_ID, agentId);
    }

    /**
     * Populates the SLF4J MDC with {@code trace_id} and {@code span_id} from the given span so
     * that Logback pattern tokens {@code %X{trace_id}} and {@code %X{span_id}} are non-empty in
     * log lines emitted during the span's lifetime.
     *
     * <p>Must be called after {@link Span#makeCurrent()} and paired with {@link #clearMdc()}
     * in a {@code finally} block. This is required because
     * {@code opentelemetry-logback-appender-1.0} is a log-forwarding appender, not an MDC bridge —
     * it does not automatically populate MDC keys for pattern interpolation. See issue #548.</p>
     */
    public static void populateMdc(Span span) {
        if (span == null) return;
        SpanContext ctx = span.getSpanContext();
        if (ctx.isValid()) {
            MDC.put(MDC_TRACE_ID, ctx.getTraceId());
            MDC.put(MDC_SPAN_ID, ctx.getSpanId());
        }
    }

    /**
     * Removes the {@code trace_id} and {@code span_id} keys from the SLF4J MDC.
     * Must be called in the {@code finally} block that pairs with {@link #populateMdc(Span)}.
     */
    public static void clearMdc() {
        MDC.remove(MDC_TRACE_ID);
        MDC.remove(MDC_SPAN_ID);
        MDC.remove(MDC_AGENT_ID);
    }
}
