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

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventExpressions;
import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The inbound webhook endpoint of one consumed adapter, without its transport: verifies a
 * delivery, checks it, and turns it into the envelope of each event source it matches (plan
 * items 12 and 28). {@link WebhookServerAdapter} serves it over HTTP.
 *
 * <p>A delivery's body must be JSON. A source's {@code match}, and an {@code eventId} written in
 * CEL, read {@code headers} (names lower-cased) and {@code body} (the parsed JSON); its
 * {@code eventId}, {@code timestamp} and payload mappings written as JSONPath read the delivery
 * as {@code {"headers": ..., "body": ...}}, so {@code $.body.delivery_id}. With no declared
 * payload fields, the payload is the body.</p>
 */
final class WebhookEndpoint {

    /** Why a delivery was not accepted, with the status it is answered with. */
    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        private final int status;

        Rejected(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    static final String HEADERS = EventExpressions.HEADERS;
    static final String BODY = EventExpressions.BODY;

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /** The roots of {@code match} and a CEL {@code eventId}, typed as the load checks them. */
    static final Map<String, CelType> DELIVERY_TYPES = Map.of(HEADERS,
            EventExpressions.STRING_MAP, BODY, SimpleType.DYN);

    private final String namespace;
    private final WebhookVerifier verifier;
    private final List<SourceMapping> sources;
    private final long evaluationLimit;

    WebhookEndpoint(String namespace, WebhookVerifier verifier, List<EventSourceSpec> sources,
            Clock clock, long evaluationLimit) {
        this.namespace = namespace;
        this.verifier = verifier;
        List<SourceMapping> mappings = new ArrayList<>();
        for (EventSourceSpec source : sources) {
            mappings.add(new SourceMapping(namespace + "." + source.getName(), source, clock,
                    evaluationLimit, DELIVERY_TYPES, BODY, null, null));
        }
        this.sources = List.copyOf(mappings);
        this.evaluationLimit = evaluationLimit;
    }

    String namespace() {
        return namespace;
    }

    /**
     * The envelopes of a delivery, one per source it matches; empty when it matches none.
     *
     * @param headers its headers, names lower-cased
     * @param body its raw body, already bounded by the transport
     * @param trace the W3C trace context it carried, given to each envelope
     * @throws Rejected 401 when it is not authentic, 400 when its body is not JSON or it lacks
     *         its event ID, 422 when its payload does not match a source's declared fields
     */
    List<EventEnvelope> receive(Map<String, String> headers, byte[] body,
            Map<String, String> trace) throws Rejected {
        if (!verifier.verify(headers, body)) {
            throw new Rejected(401, "The delivery's signature does not verify");
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            parsed = null;
        }
        if (parsed == null || parsed.isMissingNode()) {
            throw new Rejected(400, "The delivery's body is not JSON");
        }
        ObjectNode delivery = JsonNodeFactory.instance.objectNode();
        ObjectNode headerNode = delivery.putObject(HEADERS);
        headers.forEach(headerNode::put);
        delivery.set(BODY, parsed);
        Map<String, Object> roots = new HashMap<>();
        roots.put(HEADERS, headers);
        roots.put(BODY, parsed);

        List<EventEnvelope> envelopes = new ArrayList<>();
        for (SourceMapping source : sources) {
            String match = source.source().getDelivery() == null ? null
                    : source.source().getDelivery().getMatch();
            if (match != null && !StepGuard.holdsAs("The match of event source '"
                    + source.name() + "'", match, roots, evaluationLimit, DELIVERY_TYPES)) {
                continue;
            }
            try {
                envelopes.add(source.envelope(delivery, roots, trace));
            } catch (SourceMapping.Invalid e) {
                throw new Rejected(e.status(), e.getMessage());
            }
        }
        return envelopes;
    }
}
