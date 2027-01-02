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
package io.ikanos.engine.events;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.ServerTlsSpec;

/**
 * The inbound webhook endpoint of one consumed adapter (plan items 12 and 28): its
 * {@code webhooks.port} and {@code path}, on a listener of its own or on the listener of the
 * exposed adapters of that port, whose TLS it then serves with.
 *
 * <p>A {@code POST} is verified, mapped to the envelopes of the sources it matches, and handed
 * to {@link EventsRuntime#deliver}, which starts the flows and appends the direct-route events;
 * it is answered {@code 204} once that is done, and committed in a durable mode. A delivery that
 * matches no source is answered {@code 204} too, so the upstream does not retry it. A failed
 * verification gets {@code 401}; a body that is not JSON or lacks its event ID {@code 400}; a
 * body over {@value #MAX_BODY_BYTES} bytes {@code 413}; a payload that does not match its
 * source's declared fields {@code 422}; a failure to record it {@code 500}, so the upstream
 * redelivers. No answer carries more than the status and a short reason, never the delivery.</p>
 */
final class WebhookServerAdapter extends ServerAdapter {

    /** The type this endpoint has on a listener, in its messages and metrics. */
    static final String TYPE = "webhooks";

    /** The largest delivery accepted: 1 MiB. */
    static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final Logger LOGGER = Logger.getLogger(WebhookServerAdapter.class.getName());

    private final WebhookEndpoint endpoint;
    private final EventsRuntime runtime;

    /**
     * @param address the address to listen on: that of the exposed adapter on the same port,
     *        when one is, so they share its listener
     * @param tls the TLS of the exposed adapter on the same port, or {@code null}
     */
    WebhookServerAdapter(Capability capability, EventsRuntime runtime, WebhookEndpoint endpoint,
            String address, int port, String path, ServerTlsSpec tls) {
        super(capability, spec(endpoint.namespace(), address, port, path, tls));
        this.endpoint = endpoint;
        this.runtime = runtime;
        initServer(address, port, limitRequestsInProgress(new Receiver()));
    }

    private static ServerSpec spec(String namespace, String address, int port, String path,
            ServerTlsSpec tls) {
        ServerSpec spec = new ServerSpec(TYPE, address, port) {
        };
        spec.setNamespace(namespace);
        spec.setPath(path);
        spec.setTls(tls);
        return spec;
    }

    WebhookEndpoint endpoint() {
        return endpoint;
    }

    /** Receives the deliveries. */
    private final class Receiver extends Restlet {

        @Override
        public void handle(Request request, Response response) {
            String namespace = endpoint.namespace();
            if (!Method.POST.equals(request.getMethod())) {
                response.setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
                response.getAllowedMethods().add(Method.POST);
                return;
            }
            String path = request.getResourceRef().getRemainingPart(false, false);
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                return;
            }
            byte[] body;
            try {
                body = read(request);
            } catch (TooLarge e) {
                reject(response, namespace, Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE,
                        "invalid", "The delivery is larger than " + MAX_BODY_BYTES + " bytes");
                return;
            } catch (IOException e) {
                reject(response, namespace, Status.CLIENT_ERROR_BAD_REQUEST, "invalid",
                        "The delivery could not be read");
                return;
            }
            Map<String, String> headers = headers(request);
            Map<String, String> trace = new LinkedHashMap<>();
            for (String field : EventTrace.FIELDS) {
                String value = headers.get(field);
                if (value != null) {
                    trace.put(field, value);
                }
            }
            if (trace.isEmpty()) {
                trace.putAll(EventTrace.current());
            }
            List<EventEnvelope> envelopes;
            try {
                envelopes = endpoint.receive(headers, body, trace);
            } catch (WebhookEndpoint.Rejected e) {
                reject(response, namespace, Status.valueOf(e.status()),
                        e.status() == 401 ? "unverified" : "invalid", e.getMessage());
                return;
            } catch (RuntimeException e) {
                // A match or eventId expression that fails on this delivery
                LOGGER.log(Level.FINE, "Webhook delivery to '" + namespace + "' refused", e);
                reject(response, namespace, Status.CLIENT_ERROR_BAD_REQUEST, "invalid",
                        "The delivery could not be mapped to an event");
                return;
            }
            if (envelopes.isEmpty()) {
                LOGGER.log(Level.FINE, () -> "A webhook delivery to '" + namespace
                        + "' matches no event source; acknowledged and dropped");
                metrics(namespace, "unmatched");
                response.setStatus(Status.SUCCESS_NO_CONTENT);
                return;
            }
            EventsRuntime.Delivery delivery;
            try {
                delivery = runtime.deliver(envelopes, false);
            } catch (IllegalArgumentException e) {
                // The event does not fit a trigger, such as a key that gives no value. The
                // detail names flows and expressions: logged, never sent upstream
                LOGGER.log(Level.FINE, "Webhook delivery to '" + namespace + "' refused", e);
                reject(response, namespace, Status.valueOf(422), "invalid",
                        "The event fits no flow it triggers");
                return;
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "A webhook delivery to '" + namespace
                        + "' could not be recorded; the upstream should redeliver it", e);
                reject(response, namespace, Status.SERVER_ERROR_INTERNAL, "failed",
                        "The delivery could not be recorded");
                return;
            }
            metrics(namespace, delivery.started() == 0 && delivery.repeated() > 0
                    ? "duplicate" : "accepted");
            response.setStatus(Status.SUCCESS_NO_CONTENT);
        }
    }

    private static void reject(Response response, String namespace, Status status,
            String outcome, String reason) {
        metrics(namespace, outcome);
        response.setStatus(status);
        response.setEntity(reason, MediaType.TEXT_PLAIN);
    }

    private static void metrics(String namespace, String outcome) {
        TelemetryBootstrap.get().getMetrics().recordWebhookDelivery(namespace, outcome);
    }

    /** The headers, names lower-cased; the values of a repeated header joined by commas. */
    static Map<String, String> headers(Request request) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (request.getHeaders() == null) {
            return headers;
        }
        for (Header header : request.getHeaders()) {
            headers.merge(header.getName().toLowerCase(Locale.ROOT),
                    header.getValue() == null ? "" : header.getValue(),
                    (first, next) -> first + ", " + next);
        }
        return headers;
    }

    private static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static byte[] read(Request request) throws IOException {
        if (request.getEntity() == null || !request.isEntityAvailable()) {
            return new byte[0];
        }
        long declared = request.getEntity().getSize();
        if (declared > MAX_BODY_BYTES) {
            throw new TooLarge();
        }
        try (InputStream in = request.getEntity().getStream()) {
            if (in == null) {
                return new byte[0];
            }
            byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw new TooLarge();
            }
            return body;
        }
    }
}
