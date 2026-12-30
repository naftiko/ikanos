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
package io.ikanos.engine.consumes;

import java.util.concurrent.atomic.AtomicBoolean;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.observability.OtelNullSafety;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;

/**
 * A prepared call to one consumed operation: the request is built, nothing is sent yet.
 *
 * <p>Produced by {@link ClientAdapter#prepare(String, java.util.Map)}. Preparation and invocation
 * stay separate so that templating and parameter errors surface before any network call.</p>
 *
 * <p>{@link #invoke()} is a template method: for each attempt (one, unless the adapter retries), it
 * opens the OpenTelemetry client span, runs the protocol-specific {@link #doInvoke()} inside it,
 * annotates the span from the result, records metrics, and closes the span. A new adapter therefore
 * cannot forget to trace. Trace-context propagation onto the wire is protocol specific and belongs
 * in {@link #doInvoke()}.</p>
 */
public abstract class ConsumedInvocation {

    /** Span naming inputs supplied by each protocol. */
    public record ClientSpanDescriptor(String operation, String target) {
    }

    private final AtomicBoolean invoked = new AtomicBoolean();

    /** @return the namespace of the adapter that prepared this invocation */
    public abstract String namespace();

    /** @return the output declarations of the target operation */
    public abstract ConsumedOperationView operation();

    /**
     * Execute the call: once, or, when its adapter declares a {@code resiliency.retry} and the call
     * is {@linkplain #idempotent() idempotent}, again after an answer {@link RetryPolicy} covers.
     * Each attempt has its own client span and metrics. The caller gets the last answer.
     *
     * @return the result; never {@code null}
     * @throws IllegalStateException if called more than once
     * @throws Exception if the protocol call fails
     */
    public final ConsumedResult invoke() throws Exception {
        if (!invoked.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "Consumed invocation already executed for namespace '" + namespace() + "'");
        }
        if (DurableScope.isResumedAction() && !journalsItsSends() && !idempotent()) {
            // A run before this one sent the call and recorded no answer
            throw InterruptedCallException.of(target());
        }
        RetryPolicy policy = retryPolicy();
        if (policy == null || !prepareToRetry()) {
            return attempt(0);
        }
        return policy.run(new RetryPolicy.Call<ConsumedResult>() {

            @Override
            public ConsumedResult attempt(int resends) throws Exception {
                return ConsumedInvocation.this.attempt(resends);
            }

            @Override
            public RetryPolicy.Answer answerOf(ConsumedResult result) {
                return ConsumedInvocation.this.answerOf(result);
            }

            @Override
            public boolean mayBeSentAgain() {
                return ConsumedInvocation.this.mayBeSentAgain();
            }

            @Override
            public boolean isStopped() {
                return ConsumedInvocation.this.isStopped();
            }

            @Override
            public void discard(ConsumedResult result) {
                ConsumedInvocation.this.discard(result);
            }

            @Override
            public String target() {
                return ConsumedInvocation.this.target();
            }
        });
    }

    /**
     * Sends the call once, in a client span of its own.
     *
     * @param resends how many times it was sent before
     */
    private ConsumedResult attempt(int resends) throws Exception {
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        ClientSpanDescriptor descriptor = spanDescriptor();
        Span span = telemetry.startClientSpan(descriptor.operation(), descriptor.target(),
                namespace());
        if (resends > 0) {
            span.setAttribute(
                    OtelNullSafety.nonNullLongKey(TelemetryBootstrap.ATTR_HTTP_RESEND_COUNT),
                    resends);
        }
        long startNanos = System.nanoTime();
        ConsumedResult result = null;
        try (Scope scope = span.makeCurrent()) {
            result = doInvoke();
            if (result == null) {
                throw new IllegalStateException(
                        "Client adapter for namespace '" + namespace() + "' returned no result");
            }
            annotateSpan(span, result);
            return result;
        } catch (Exception e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            double durationSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            recordMetrics(telemetry, result, durationSec);
            TelemetryBootstrap.endSpan(span);
        }
    }

    /**
     * Whether sending this call a second time has no other effect than sending it once: a run
     * resumed after a restart or a failover sends again a call that an earlier run sent without
     * recording its answer only when it is idempotent, and fails otherwise
     * ({@link InterruptedCallException}). The default is {@code false}: a protocol without a rule
     * of its own is never sent twice.
     */
    public boolean idempotent() {
        return false;
    }

    /**
     * Whether a failed call may be sent again while it runs. As {@link #idempotent()}, unless the
     * protocol answers that by asking the upstream, which a call that just failed must not wait on.
     */
    protected boolean mayBeSentAgain() {
        return idempotent();
    }

    /** @return when a failed call is sent again, or {@code null} (the default) to send it once */
    protected RetryPolicy retryPolicy() {
        return null;
    }

    /**
     * Called once, before the first attempt of a call with a {@link #retryPolicy()}, to keep what
     * another attempt needs.
     *
     * @return {@code false} when the call can be sent only once
     */
    protected boolean prepareToRetry() {
        return true;
    }

    /**
     * The upstream's answer behind a result, which decides whether the call is sent again:
     * by default its status, or {@code null} when it needs no other attempt. A protocol whose
     * status may stand for something else than the upstream's answer says what that was.
     */
    protected RetryPolicy.Answer answerOf(ConsumedResult result) {
        return RetryPolicy.Answer.of(result);
    }

    /** Whether the adapter was stopped, so that nothing more may be sent. */
    protected boolean isStopped() {
        return false;
    }

    /**
     * Releases an answer another attempt replaces. Its status must stay readable: it is returned
     * when the wait before that attempt is cut short.
     */
    protected void discard(ConsumedResult result) {
        result.release();
    }

    /**
     * Whether this call journals its own sends in a journaled run, as an MCP tool call that may
     * answer with a task does: it then decides itself what to send again on resume, and the
     * action that runs it does not.
     */
    protected boolean journalsItsSends() {
        return false;
    }

    /** The call's target in messages: the namespace and the operation's name. */
    String target() {
        ConsumedOperationView view = operation();
        return view != null && view.name() != null ? namespace() + "." + view.name()
                : namespace();
    }

    /**
     * Protocol-specific execution, called inside the client span: once per attempt.
     *
     * @return the result; must not be {@code null}
     * @throws Exception if the call fails
     */
    protected abstract ConsumedResult doInvoke() throws Exception;

    /** @return the span naming inputs for this call */
    protected abstract ClientSpanDescriptor spanDescriptor();

    /**
     * Record the outcome on the client span. The default sets the HTTP-equivalent status code and
     * marks the span as failed on {@link Outcome#UPSTREAM_ERROR}.
     *
     * @param span   the current client span
     * @param result the result of {@link #doInvoke()}
     */
    protected void annotateSpan(Span span, ConsumedResult result) {
        span.setAttribute(
                OtelNullSafety.nonNullLongKey(TelemetryBootstrap.ATTR_HTTP_STATUS_CODE),
                result.status());
        if (result.outcome() == Outcome.UPSTREAM_ERROR) {
            span.setStatus(StatusCode.ERROR, "status " + result.status());
        }
    }

    /**
     * Record client metrics. Called in all cases, including failure. The default records nothing;
     * protocols with a dedicated metric override it.
     *
     * @param telemetry   the telemetry bootstrap
     * @param result      the result, or {@code null} when the call failed
     * @param durationSec the call duration in seconds
     */
    protected void recordMetrics(TelemetryBootstrap telemetry, ConsumedResult result,
            double durationSec) {
        // No protocol-neutral client metric yet.
    }
}
