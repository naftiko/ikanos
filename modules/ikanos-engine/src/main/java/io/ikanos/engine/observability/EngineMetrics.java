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
import static io.ikanos.engine.observability.OtelNullSafety.stringKey;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;

/**
 * Centralized registry for OTel metrics recorded by the Naftiko engine.
 *
 * <p>Instruments are created once during {@link TelemetryBootstrap} initialization and shared
 * across the engine. When the OTel SDK is absent (noop mode), all recording calls are zero-cost
 * no-ops.</p>
 *
 * <p>Null-safety with the OTel SDK is delegated to {@link OtelNullSafety} — see that class for
 * the rationale.</p>
 */
public class EngineMetrics {

    private final boolean enabled;
    private final LongCounter requestTotal;
    private final DoubleHistogram requestDuration;
    private final LongCounter requestErrors;
    private final DoubleHistogram stepDuration;
    private final LongCounter httpClientTotal;
    private final DoubleHistogram httpClientDuration;
    private final LongUpDownCounter capabilityActive;
    private final LongUpDownCounter requestInProgress;
    private final LongCounter requestRejected;
    private final LongCounter toolSearchTotal;
    private final DoubleHistogram toolSearchDuration;
    private final LongCounter toolSearchCalls;
    private final LongCounter oauth2TokenRequests;
    private final LongCounter oauth2RetriesOn401;
    private final LongCounter oauth2RefreshTokenRotations;
    private final LongCounter mtlsCalls;
    private final LongCounter durabilitySweeps;
    private final LongCounter durabilitySweptExecutions;
    private final LongCounter durabilitySweptClientEntries;

    EngineMetrics(Meter meter, boolean enabled) {
        this.enabled = enabled;
        this.requestTotal = meter.counterBuilder("ikanos.request.total")
                .setDescription("Total number of requests handled by the engine")
                .build();

        this.requestDuration = meter.histogramBuilder("ikanos.request.duration.seconds")
                .setDescription("Duration of request handling in seconds")
                .setUnit("s")
                .build();

        this.requestErrors = meter.counterBuilder("ikanos.request.errors")
                .setDescription("Total number of request errors")
                .build();

        this.stepDuration = meter.histogramBuilder("ikanos.step.duration.seconds")
                .setDescription("Duration of step execution in seconds")
                .setUnit("s")
                .build();

        this.httpClientTotal = meter.counterBuilder("ikanos.http.client.total")
                .setDescription("Total number of outbound HTTP client calls")
                .build();

        this.httpClientDuration = meter.histogramBuilder("ikanos.http.client.duration.seconds")
                .setDescription("Duration of outbound HTTP client calls in seconds")
                .setUnit("s")
                .build();

        this.capabilityActive = meter.upDownCounterBuilder("ikanos.capability.active")
                .setDescription("Number of active capabilities")
                .build();

        this.requestInProgress = meter.upDownCounterBuilder("ikanos.request.in_progress")
                .setDescription("Number of requests a server adapter is working on")
                .build();

        this.requestRejected = meter.counterBuilder("ikanos.request.rejected.total")
                .setDescription("Requests refused with a 503 because the adapter was working on "
                        + "its maximum number of requests")
                .build();

        this.toolSearchTotal = meter.counterBuilder("ikanos.mcp.tool_search.total")
                .setDescription("MCP tool searches, by outcome: hit (at least one tool), miss "
                        + "(no tool) or error (input error or search unavailable)")
                .build();

        this.toolSearchDuration = meter.histogramBuilder("ikanos.mcp.tool_search.duration.seconds")
                .setDescription("Duration of MCP tool searches in seconds")
                .setUnit("s")
                .build();

        this.toolSearchCalls = meter.counterBuilder("ikanos.mcp.tool_search.calls.total")
                .setDescription("Tools called through the call meta-tool of deferred mode; "
                        + "compared with ikanos.mcp.tool_search.total, the share of searches "
                        + "that led to a call")
                .build();

        this.oauth2TokenRequests = meter.counterBuilder("ikanos.oauth2.token.requests")
                .setDescription("Access token requests of consumed oauth2 adapters, by outcome: "
                        + "ok, error, or backoff (refused at once after a recent failure)")
                .build();

        this.oauth2RetriesOn401 = meter.counterBuilder("ikanos.oauth2.token.retries_on_401")
                .setDescription("Calls of consumed oauth2 adapters sent once more with a renewed "
                        + "token after the API answered 401")
                .build();

        this.oauth2RefreshTokenRotations = meter
                .counterBuilder("ikanos.oauth2.refresh_token.rotations")
                .setDescription("Refresh tokens the authorization server rotated for a consumed "
                        + "oauth2 adapter, kept in memory only (in the durability store under a "
                        + "durability mode) until the bind is updated")
                .build();

        this.durabilitySweeps = meter.counterBuilder("ikanos.durability.sweeps")
                .setDescription("Retention sweeps of the durability store, by outcome: ok, "
                        + "skipped (another replica holds the sweep's lease) or error")
                .build();

        this.durabilitySweptExecutions = meter
                .counterBuilder("ikanos.durability.swept.executions")
                .setDescription("Executions deleted from the durability store because they ended "
                        + "more than durability.retention ago, nested executions not counted")
                .build();

        this.durabilitySweptClientEntries = meter
                .counterBuilder("ikanos.durability.swept.client_entries")
                .setDescription("Expired client state entries (consumed adapters' tokens, "
                        + "upstream definitions) deleted from the durability store")
                .build();

        this.mtlsCalls = meter.counterBuilder("ikanos.mtls.calls")
                .setDescription("Calls of consumed mtls adapters, by TLS outcome: ok (the "
                        + "handshake succeeded and the API answered), handshake_failure (a TLS "
                        + "error: the API refused the client certificate, or its own was not "
                        + "trusted) or connection_failure (no answer; with TLS 1.3, also a "
                        + "certificate the API refused after the handshake)")
                .build();

        // Read on each collection: when the client certificate of each started consumed mtls
        // adapter expires, so an operator can alert before calls start failing (#379)
        meter.gaugeBuilder("ikanos.mtls.certificate.expiry.seconds")
                .setDescription("Seconds until the client certificate of a consumed mtls "
                        + "adapter expires; negative once it has expired")
                .buildWithCallback(gauge -> {
                    if (!enabled) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    for (MtlsCertificates.Entry entry : MtlsCertificates.entries()) {
                        gauge.record((entry.notAfter().toEpochMilli() - now) / 1000.0,
                                nonNull(Attributes.builder()
                                        .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE),
                                                nonNull(entry.namespace()))
                                        .build()));
                    }
                });
    }

    /**
     * Record one retention sweep of the durability store (#1189).
     *
     * @param outcome {@code ok}, {@code skipped} or {@code error}
     * @param executions the ended executions it deleted
     * @param clientEntries the expired client state entries it deleted
     */
    public void recordDurabilitySweep(String outcome, int executions, int clientEntries) {
        if (!enabled) return;
        durabilitySweeps.add(1, nonNull(Attributes.builder()
                .put(stringKey("ikanos.durability.sweep.outcome"), nonNull(outcome))
                .build()));
        if (executions > 0) {
            durabilitySweptExecutions.add(executions);
        }
        if (clientEntries > 0) {
            durabilitySweptClientEntries.add(clientEntries);
        }
    }

    /**
     * Record one call of a consumed {@code mtls} adapter by its TLS outcome (#379).
     *
     * @param namespace the consumed adapter's namespace
     * @param outcome {@code ok}, {@code handshake_failure} or {@code connection_failure}
     */
    public void recordMtlsCall(String namespace, String outcome) {
        if (!enabled) return;
        mtlsCalls.add(1, nonNull(Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))
                .put(stringKey("ikanos.mtls.outcome"), nonNull(outcome))
                .build()));
    }

    /**
     * Record one access token request of a consumed {@code oauth2} adapter (#260).
     *
     * @param namespace the consumed adapter's namespace
     * @param grant the grant, such as {@code clientCredentials}
     * @param outcome {@code ok}, {@code error} or {@code backoff}
     */
    public void recordOAuth2TokenRequest(String namespace, String grant, String outcome) {
        if (!enabled) return;
        oauth2TokenRequests.add(1, nonNull(Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))
                .put(stringKey("ikanos.oauth2.grant"), nonNull(grant))
                .put(stringKey("ikanos.oauth2.outcome"), nonNull(outcome))
                .build()));
    }

    /**
     * Record that the authorization server rotated the refresh token of a consumed
     * {@code oauth2} adapter (#1219).
     *
     * @param namespace the consumed adapter's namespace
     */
    public void recordOAuth2RefreshTokenRotation(String namespace) {
        if (!enabled) return;
        oauth2RefreshTokenRotations.add(1, nonNull(Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))
                .build()));
    }

    /**
     * Record that a call of a consumed {@code oauth2} adapter was sent once more with a renewed
     * token after a {@code 401} (#1218).
     *
     * @param namespace the consumed adapter's namespace
     */
    public void recordOAuth2RetryOn401(String namespace) {
        if (!enabled) return;
        oauth2RetriesOn401.add(1, nonNull(Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))
                .build()));
    }

    /**
     * Record one MCP tool search.
     *
     * @param namespace the MCP endpoint namespace
     * @param outcome {@code hit}, {@code miss} or {@code error}
     * @param durationSec the search duration in seconds
     */
    public void recordToolSearch(String namespace, String outcome, double durationSec) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace),
                stringKey("outcome"), nonNull(outcome)));
        toolSearchTotal.add(1, attrs);
        toolSearchDuration.record(durationSec, attrs);
    }

    /**
     * Record one tool call made through the call meta-tool of deferred mode.
     *
     * @param namespace the MCP endpoint namespace
     */
    public void recordToolSearchCall(String namespace) {
        if (!enabled) return;
        toolSearchCalls.add(1, nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))));
    }

    /**
     * Record a completed server adapter request.
     */
    public void recordRequest(String adapter, String operation, String status, double durationSec) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_ADAPTER_TYPE), nonNull(adapter),
                nonNullStringKey(TelemetryBootstrap.ATTR_OPERATION_ID), nonNull(operation),
                stringKey("status"), nonNull(status)));
        requestTotal.add(1, attrs);
        requestDuration.record(durationSec, attrs);
    }

    /**
     * Record a request error.
     */
    public void recordRequestError(String adapter, String operation, String errorType) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_ADAPTER_TYPE), nonNull(adapter),
                nonNullStringKey(TelemetryBootstrap.ATTR_OPERATION_ID), nonNull(operation),
                stringKey("error.type"), nonNull(errorType)));
        requestErrors.add(1, attrs);
    }

    /**
     * Record a completed step execution.
     */
    public void recordStep(String stepType, String namespace, double durationSec) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                stringKey("step.type"), nonNull(stepType),
                nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE),
                nonNull(namespace != null ? namespace : "unknown")));
        stepDuration.record(durationSec, attrs);
    }

    /**
     * Record a completed outbound HTTP client call.
     *
     * <p>When {@code statusCode} is {@code 0} (transport failure — no HTTP response received),
     * the {@code http.response.status_code} attribute is omitted and an {@code error.type}
     * attribute is set to {@code "transport"} instead. This avoids polluting metrics with a
     * non-HTTP status value.</p>
     */
    public void recordHttpClient(String method, String host, int statusCode,
            double durationSec) {
        if (!enabled) return;
        var builder = Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_HTTP_METHOD), nonNull(method))
                .put(stringKey("server.address"), nonNull(host));
        if (statusCode > 0) {
            builder.put(nonNullLongKey(TelemetryBootstrap.ATTR_HTTP_STATUS_CODE),
                    (long) statusCode);
        } else {
            builder.put(stringKey("error.type"), nonNull("transport"));
        }
        Attributes attrs = nonNull(builder.build());
        httpClientTotal.add(1, attrs);
        httpClientDuration.record(durationSec, attrs);
    }

    /**
     * Record that a server adapter started ({@code +1}) or finished ({@code -1}) working on a
     * request.
     */
    public void requestInProgress(String adapter, String namespace, long delta) {
        if (!enabled) return;
        requestInProgress.add(delta, adapterAttributes(adapter, namespace));
    }

    /**
     * Record a request refused because the adapter was working on its maximum number of requests.
     */
    public void recordRequestRejected(String adapter, String namespace) {
        if (!enabled) return;
        requestRejected.add(1, adapterAttributes(adapter, namespace));
    }

    private static Attributes adapterAttributes(String adapter, String namespace) {
        return nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_ADAPTER_TYPE), nonNull(adapter),
                nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE),
                nonNull(namespace != null ? namespace : "unknown")));
    }

    /**
     * Increment active capability count (call on start).
     */
    public void capabilityStarted(String capabilityName) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_CAPABILITY),
                nonNull(capabilityName)));
        capabilityActive.add(1, attrs);
    }

    /**
     * Decrement active capability count (call on stop).
     */
    public void capabilityStopped(String capabilityName) {
        if (!enabled) return;
        Attributes attrs = nonNull(Attributes.of(
                nonNullStringKey(TelemetryBootstrap.ATTR_CAPABILITY),
                nonNull(capabilityName)));
        capabilityActive.add(-1, attrs);
    }
}
