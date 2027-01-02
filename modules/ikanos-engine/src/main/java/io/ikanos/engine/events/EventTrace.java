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

import java.util.LinkedHashMap;
import java.util.Map;

import io.ikanos.engine.observability.TelemetryBootstrap;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * Carries the W3C trace context with an event (plan item 29): from an inbound webhook to the
 * executions it starts, kept in their journal so a resumed run continues the same trace, and from
 * an {@code emit} step to the event it publishes, so a reader of the log can continue it too.
 */
public final class EventTrace {

    /** The fields of the context a carrier keeps. */
    static final java.util.Set<String> FIELDS = java.util.Set.of("traceparent", "tracestate");

    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private EventTrace() {
    }

    /** The trace context of the current span, empty when there is none to carry. */
    public static Map<String, String> current() {
        Map<String, String> carrier = new LinkedHashMap<>();
        propagator().inject(Context.current(), carrier, (map, key, value) -> {
            if (map != null && FIELDS.contains(key) && value != null) {
                map.put(key, value);
            }
        });
        return carrier;
    }

    /** The context {@code trace} carries, the current one when it carries none. */
    public static Context extract(Map<String, String> trace) {
        if (trace == null || trace.isEmpty()) {
            return Context.current();
        }
        return propagator().extract(Context.current(), trace, GETTER);
    }

    private static TextMapPropagator propagator() {
        return TelemetryBootstrap.get().getOpenTelemetry().getPropagators()
                .getTextMapPropagator();
    }
}
