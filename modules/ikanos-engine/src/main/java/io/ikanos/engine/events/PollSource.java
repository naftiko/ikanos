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

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.validation.EventExpressions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A source delivered by {@code poll} (plan item 17): calls an operation of its adapter every
 * {@code intervalMs}, with the checkpointed cursor as the parameter {@value #CURSOR}, reads the
 * new items at {@code items} and the next cursor at {@code cursor}, and hands each item over as
 * the delivery {@code {"item": ...}}.
 *
 * <p>A source never read starts as {@code startFrom} says: {@code latest} (the default)
 * checkpoints the first answer's cursor and skips its items, unless the source has no
 * {@code cursor}, as nothing would then tell them from the next ones; {@code earliest}
 * delivers them. An answer whose cursor moved past some items is followed at once, as more may
 * wait behind it; otherwise the next poll waits {@code intervalMs}.</p>
 */
final class PollSource extends CheckSource {

    /** The parameter that gives the polled operation its cursor. */
    static final String CURSOR = "cursor";

    /** The delivery document's field that holds the item. */
    static final String ITEM = EventExpressions.ITEM;

    /** The wait between two polls when the source declares none. */
    static final Duration DEFAULT_INTERVAL = Duration.ofMinutes(1);

    /** The roots of a CEL {@code eventId} over a polled item. */
    static final Map<String, CelType> TYPES = Map.of(ITEM, SimpleType.DYN);

    /** Calls the polled operation, with its parameters, and gives its output. */
    interface Caller {
        JsonNode call(String step, OperationStepSpec call, Map<String, Object> parameters);
    }

    private final EventDeliverySpec delivery;
    private final Caller caller;
    private final Duration interval;

    PollSource(SourceMapping mapping, SourceCheckpoints checkpoints, Sink sink, Caller caller) {
        super(mapping, checkpoints, sink);
        this.delivery = mapping.source().getDelivery();
        this.caller = caller;
        this.interval = delivery.getIntervalMs() == null ? DEFAULT_INTERVAL
                : Duration.ofMillis(delivery.getIntervalMs());
    }

    Duration interval() {
        return interval;
    }

    @Override
    Duration read(Optional<Optional<String>> checkpoint) {
        String cursor = checkpoint.flatMap(c -> c).orElse(null);
        Map<String, Object> parameters = new HashMap<>();
        if (cursor != null) {
            parameters.put(CURSOR, cursor);
        }
        Map<String, Object> with = delivery.getWith() == null ? null
                : new LinkedHashMap<>(delivery.getWith());
        JsonNode answer = caller.call("poll-" + mapping.source().getName(),
                new OperationStepCallSpec("poll-" + mapping.source().getName(),
                        delivery.getCall(), with),
                parameters);
        JsonNode items = delivery.getItems() == null ? answer
                : Converter.jsonPathFind(answer, delivery.getItems().strip());
        String next = cursor;
        if (delivery.getCursor() != null) {
            JsonNode found = Converter.jsonPathFind(answer, delivery.getCursor().strip());
            if (found != null && found.isValueNode() && !found.isNull()
                    && !found.asString().isEmpty()) {
                next = found.asString();
            }
        }
        boolean skip = checkpoint.isEmpty() && delivery.getCursor() != null
                && !EventDeliverySpec.EARLIEST.equals(delivery.getStartFrom());
        if (!skip && items != null && items.isArray()) {
            for (JsonNode item : items) {
                if (isStopping()) {
                    // Not checkpointed: the next read starts from the same cursor
                    return Duration.ZERO;
                }
                ObjectNode document = JsonNodeFactory.instance.objectNode();
                document.set(ITEM, item);
                Map<String, Object> roots = new HashMap<>();
                roots.put(ITEM, item);
                offer(document, roots);
            }
        }
        if (skip && next == null && items != null && items.isArray() && !items.isEmpty()) {
            // Items skipped without a cursor to read on from: the next answer is the first
            // again, so it is skipped too, until the upstream gives a cursor
            return interval;
        }
        checkpoints.write(name(), next);
        // A cursor that moved over a full answer may have more behind it
        boolean moved = next != null && !next.equals(cursor) && !skip
                && items != null && items.isArray() && !items.isEmpty();
        return moved ? Duration.ZERO : interval;
    }
}
