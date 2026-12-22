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
package io.ikanos.engine.consumes.http;

import javax.net.ssl.SSLException;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.oauth2.OAuth2Retry;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.observability.OtelNullSafety;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

/**
 * A prepared HTTP call: a fully built Restlet {@link Request} bound to its
 * {@link HttpClientAdapter}.
 *
 * <p>Built by {@link HttpClientAdapter#prepare(String, java.util.Map)}. Span attributes and the
 * {@code recordHttpClient} metric are the same as before the carrier refactor.</p>
 */
public class HttpInvocation extends ConsumedInvocation {

    private final HttpClientAdapter adapter;
    private final HttpClientOperationSpec operationSpec;
    private final Request request;
    /** The response read; a retry after a {@code 401} replaces it (#1218). */
    private Response response;
    private final ConsumedOperationView operation;

    HttpInvocation(HttpClientAdapter adapter, HttpClientOperationSpec operationSpec,
            Request request) {
        this.adapter = adapter;
        this.operationSpec = operationSpec;
        this.request = request;
        this.response = new Response(request);
        this.operation = ConsumedOperationView.of(operationSpec,
                operationSpec != null ? operationSpec.getOutputMediaType() : null,
                operationSpec != null ? operationSpec.getMaxBinarySize() : null);
    }

    /** @return the adapter that prepared this call */
    public HttpClientAdapter getAdapter() {
        return adapter;
    }

    /** @return the consumed operation */
    public HttpClientOperationSpec getOperationSpec() {
        return operationSpec;
    }

    /** @return the prepared Restlet request (not yet sent until {@link #invoke()}) */
    public Request getRequest() {
        return request;
    }

    @Override
    public String namespace() {
        return adapter.getHttpClientSpec().getNamespace();
    }

    /**
     * The operation's {@code idempotent}, else its method per RFC 9110; an invocation without an
     * operation by its request's method.
     */
    @Override
    public boolean idempotent() {
        if (operationSpec != null) {
            return operationSpec.effectiveIdempotent();
        }
        String method = request.getMethod() != null ? request.getMethod().getName() : "";
        return switch (method) {
            case "GET", "HEAD", "OPTIONS", "PUT", "DELETE" -> true;
            default -> false;
        };
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        String method = request.getMethod() != null ? request.getMethod().getName() : "UNKNOWN";
        String url = request.getResourceRef() != null
                ? request.getResourceRef().toString()
                : "unknown";
        return new ClientSpanDescriptor(method, url);
    }

    @Override
    protected ConsumedResult doInvoke() {
        // Inject W3C trace context after the client span is current so downstream services see
        // this span as the parent.
        OtelRestletBridge.injectContext(request);
        // Timed so that the upstream freshness deducts the time the answer took to arrive (#1019)
        long sentAt = System.currentTimeMillis();
        // With oauth2, a 401 renews the token and sends the call once more (#1218)
        response = OAuth2Retry.handle(adapter.getHttpClient(), request, response,
                adapter.getTokenManager());
        return new HttpConsumedResult(operationSpec, response, sentAt, System.currentTimeMillis());
    }

    /**
     * Kept instead of the base default on purpose: the span-status message stays {@code "HTTP 503"}
     * (unchanged from before the carrier refactor, so existing trace queries keep matching), and no
     * status-code attribute is written when Restlet reports no status, whereas the base default
     * would record {@code 0}.
     */
    @Override
    protected void annotateSpan(Span span, ConsumedResult result) {
        if (response.getStatus() != null) {
            int statusCode = response.getStatus().getCode();
            span.setAttribute(
                    OtelNullSafety.nonNullLongKey(TelemetryBootstrap.ATTR_HTTP_STATUS_CODE),
                    statusCode);
            if (statusCode >= 500) {
                span.setStatus(StatusCode.ERROR, "HTTP " + statusCode);
            }
        }
    }

    @Override
    protected void recordMetrics(TelemetryBootstrap telemetry, ConsumedResult result,
            double durationSec) {
        String method = request.getMethod() != null ? request.getMethod().getName() : "UNKNOWN";
        String host = request.getResourceRef() != null
                ? request.getResourceRef().getHostDomain()
                : "unknown";
        int code = response.getStatus() != null ? response.getStatus().getCode() : 0;
        telemetry.getMetrics().recordHttpClient(method, host != null ? host : "unknown", code,
                durationSec);
        if (adapter.getMtlsMaterial() != null) {
            String outcome = mtlsOutcome(response.getStatus());
            if (outcome != null) {
                telemetry.getMetrics().recordMtlsCall(namespace(), outcome);
            }
        }
    }

    /**
     * The TLS outcome of a call of an {@code mtls} adapter (#379): {@code ok} when the API
     * answered, so the handshake succeeded; {@code handshake_failure} when the connector failed on
     * a TLS error, such as a refused client certificate or an untrusted server;
     * {@code connection_failure} for any other connector error. With TLS 1.3 the server checks the
     * client certificate after the client has finished its side of the handshake, so a refused
     * certificate can reach the client as a TLS alert or as a connection the server closed: an
     * operator alerts on every outcome but {@code ok}. {@code null} without a status.
     */
    static String mtlsOutcome(Status status) {
        if (status == null) {
            return null;
        }
        if (!status.isConnectorError()) {
            return "ok";
        }
        for (Throwable cause = status.getThrowable(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return "handshake_failure";
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return "connection_failure";
    }
}
