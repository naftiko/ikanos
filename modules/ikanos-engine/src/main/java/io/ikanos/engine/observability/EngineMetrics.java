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
    private final LongCounter webhookDeliveries;
    private final LongCounter eventsReceived;
    private final LongCounter eventsEmitted;
    private final LongCounter eventFlows;
    private final LongCounter eventDeadLetters;
    private final LongCounter eventOverflows;
    private final LongCounter schedulesFired;
    private final LongCounter schedulesSkipped;
    private final DoubleHistogram scheduleLag;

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
                        + "oauth2 adapter, kept in memory only until the bind is updated")
                .build();

        this.mtlsCalls = meter.counterBuilder("ikanos.mtls.calls")
                .setDescription("Calls of consumed mtls adapters, by TLS outcome: ok (the "
                        + "handshake succeeded and the API answered), handshake_failure (a TLS "
                        + "error: the API refused the client certificate, or its own was not "
                        + "trusted) or connection_failure (no answer; with TLS 1.3, also a "
                        + "certificate the API refused after the handshake)")
                .build();

        this.webhookDeliveries = meter.counterBuilder("ikanos.webhook.deliveries")
                .setDescription("Inbound webhook deliveries of a consumed adapter, by outcome: "
                        + "accepted (matched an event source and recorded), unmatched (verified "
                        + "but matched no event source, answered 2xx), duplicate (every "
                        + "execution it would start already started), unverified (401), "
                        + "invalid (oversized, not JSON, or not the declared payload) or failed "
                        + "(the executions could not be recorded)")
                .build();

        this.eventsReceived = meter.counterBuilder("ikanos.events.received")
                .setDescription("Events of consumed sources and aggregate contracts handed to "
                        + "their flows, by event name and outcome: started (a flow started or a "
                        + "stateful trigger kept it), repeated (every start it asked was a repeat), "
                        + "ignored (no trigger let it in, or a stateful trigger dropped it), "
                        + "refused (no flow could start on it) or routed (no flow started on it, "
                        + "but a wait took it or a direct route reads it)")
                .build();

        this.eventsEmitted = meter.counterBuilder("ikanos.events.emitted")
                .setDescription("Events emit steps published, by contract")
                .build();

        this.eventFlows = meter.counterBuilder("ikanos.events.flows")
                .setDescription("Runs of flows started by events, by flow and outcome: "
                        + "completed, failed or parked (an await step waits)")
                .build();

        this.eventDeadLetters = meter.counterBuilder("ikanos.events.dead_letters")
                .setDescription("Events kept as dead letters, by source or flow: a delivery that "
                        + "did not fit its source, or a flow that failed after its last attempt")
                .build();

        this.eventOverflows = meter.counterBuilder("ikanos.events.overflows")
                .setDescription("Events a stateful trigger dropped, or whose oldest it dropped, "
                        + "past maxEvents, by flow")
                .build();

        this.schedulesFired = meter.counterBuilder("ikanos.schedules.fired")
                .setDescription("Scheduled times that started their flow (on.schedule), a run "
                        + "asked by an operator included, by flow")
                .build();

        this.schedulesSkipped = meter.counterBuilder("ikanos.schedules.skipped")
                .setDescription("Scheduled times that started no flow, by flow and reason: "
                        + "guard (on.when did not hold), overlap (a run was going), missed "
                        + "(catchUp dropped a time missed while nothing ran the schedule), "
                        + "catch-up-cap (past maxCatchUp), paused (missed while paused) or "
                        + "refused (the flow could not start on it)")
                .build();

        this.scheduleLag = meter.histogramBuilder("ikanos.schedules.lag.seconds")
                .setDescription("How long after its scheduled time a flow started, in seconds, "
                        + "by flow: jitter, a wait for the previous run, and catch-up")
                .setUnit("s")
                .build();

        // Read on each collection, from each capability's own snapshot (EventGauges)
        meter.gaugeBuilder("ikanos.events.waits").ofLongs()
                .setDescription("Open waits of await steps, by flow")
                .buildWithCallback(gauge -> {
                    if (enabled) {
                        EventGauges.sources().forEach(source -> source.waits().forEach(
                                (flow, count) -> gauge.record(count, flowAttributes(flow))));
                    }
                });
        meter.gaugeBuilder("ikanos.events.buffered").ofLongs()
                .setDescription("Events stateful triggers keep, pending, by flow; (stale) for "
                        + "buffers no trigger keeps any more")
                .buildWithCallback(gauge -> {
                    if (enabled) {
                        EventGauges.sources().forEach(source -> source.buffered().forEach(
                                (flow, count) -> gauge.record(count, flowAttributes(flow))));
                    }
                });
        meter.gaugeBuilder("ikanos.events.subscriptions").ofLongs()
                .setDescription("Stored webhook subscriptions, by exposed event")
                .buildWithCallback(gauge -> {
                    if (enabled) {
                        EventGauges.sources().forEach(source -> source.subscriptions().forEach(
                                (name, count) -> gauge.record(count, nameAttributes(name))));
                    }
                });

        meter.gaugeBuilder("ikanos.schedules.active").ofLongs()
                .setDescription("Schedules callers created at run time that are still to run,"
                        + " by flow")
                .buildWithCallback(gauge -> {
                    if (enabled) {
                        EventGauges.sources().forEach(source -> source.activeSchedules()
                                .forEach((flow, count) -> gauge.record(count,
                                        flowAttributes(flow))));
                    }
                });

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
     * Record one inbound webhook delivery of a consumed adapter by its outcome (#1474).
     *
     * @param namespace the consumed adapter's namespace
     * @param outcome {@code accepted}, {@code unmatched}, {@code duplicate},
     *        {@code unverified}, {@code invalid} or {@code failed}
     */
    public void recordWebhookDelivery(String namespace, String outcome) {
        if (!enabled) return;
        webhookDeliveries.add(1, nonNull(Attributes.builder()
                .put(nonNullStringKey(TelemetryBootstrap.ATTR_NAMESPACE), nonNull(namespace))
                .put(stringKey("ikanos.webhook.outcome"), nonNull(outcome))
                .build()));
    }

    /**
     * Record one event handed to the flows it triggers.
     *
     * @param name the event name: a consumed source or an aggregate contract
     * @param outcome {@code started}, {@code repeated}, {@code ignored}, {@code refused} or
     *        {@code routed}
     */
    public void recordEventReceived(String name, String outcome) {
        if (!enabled) return;
        eventsReceived.add(1, nonNull(Attributes.builder()
                .put(stringKey(ATTR_EVENT_NAME), nonNull(name))
                .put(stringKey("ikanos.events.outcome"), nonNull(outcome))
                .build()));
    }

    /** Record one event an {@code emit} step published under {@code contract}. */
    public void recordEventEmitted(String contract) {
        if (!enabled) return;
        eventsEmitted.add(1, nameAttributes(contract));
    }

    /**
     * Record one run of a flow started by an event.
     *
     * @param outcome {@code completed}, {@code failed} or {@code parked}
     */
    public void recordEventFlow(String flow, String outcome) {
        if (!enabled) return;
        eventFlows.add(1, nonNull(Attributes.builder()
                .put(stringKey(ATTR_FLOW), nonNull(flow))
                .put(stringKey("ikanos.events.outcome"), nonNull(outcome))
                .build()));
    }

    /** Record one dead letter of {@code where}, a source or a flow. */
    public void recordEventDeadLetter(String where) {
        if (!enabled) return;
        eventDeadLetters.add(1, nonNull(Attributes.builder()
                .put(stringKey("ikanos.events.where"), nonNull(where)).build()));
    }

    /** Record one event a stateful trigger of {@code flow} dropped past {@code maxEvents}. */
    public void recordEventOverflow(String flow) {
        if (!enabled) return;
        eventOverflows.add(1, flowAttributes(flow));
    }

    /** Record one scheduled time that started {@code flow}, {@code lagSeconds} after it. */
    public void recordScheduleFired(String flow, double lagSeconds) {
        if (!enabled) return;
        schedulesFired.add(1, flowAttributes(flow));
        scheduleLag.record(lagSeconds, flowAttributes(flow));
    }

    /**
     * Record scheduled times that started no flow.
     *
     * @param reason {@code guard}, {@code overlap}, {@code missed}, {@code catch-up-cap},
     *        {@code paused} or {@code refused}
     */
    public void recordScheduleSkipped(String flow, String reason, long count) {
        if (!enabled) return;
        schedulesSkipped.add(count, nonNull(Attributes.builder()
                .put(stringKey(ATTR_FLOW), nonNull(flow))
                .put(stringKey("ikanos.schedules.reason"), nonNull(reason)).build()));
    }

    /** The attribute naming a flow ({@code namespace.flow}). */
    static final String ATTR_FLOW = "ikanos.flow";

    /** The attribute naming an event, a source or a contract. */
    static final String ATTR_EVENT_NAME = "ikanos.event.name";

    private static Attributes flowAttributes(String flow) {
        return nonNull(Attributes.builder().put(stringKey(ATTR_FLOW), nonNull(flow)).build());
    }

    private static Attributes nameAttributes(String name) {
        return nonNull(Attributes.builder().put(stringKey(ATTR_EVENT_NAME), nonNull(name))
                .build());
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
