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

import java.security.SecureRandom;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.ikanos.durable.EventIds;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Publishes the events of {@code emit} steps (plan item 12).
 *
 * <p>The payload is checked against the contract's {@code outputParameters}. In a durable mode
 * the event goes through the outbox: it is appended to the event log in the transaction that
 * journals the step's outcome, under an ID derived from the execution and the step, so a replay
 * of the step publishes it once with the same ID. Without a journal it is appended at once,
 * under a random ID.</p>
 */
public final class EventEmitter {

    private static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final EventLog log;
    private final Map<String, EventContractSpec> contracts;
    private final Clock clock;
    private final Runnable appended;

    /**
     * @param log the event log
     * @param contracts the aggregate contracts, by {@code namespace.contract}
     * @param appended called after an event is appended directly, to wake the log's readers
     */
    private volatile java.util.function.Consumer<String> onEmit = contract -> {
    };

    /** Sets what is told the contract of each event published. */
    void onEmit(java.util.function.Consumer<String> listener) {
        this.onEmit = listener;
    }

    EventEmitter(EventLog log, Map<String, EventContractSpec> contracts, Clock clock,
            Runnable appended) {
        this.log = log;
        this.contracts = Map.copyOf(contracts);
        this.clock = clock;
        this.appended = appended;
    }

    /**
     * Publishes an event of {@code event}, the contract as {@code namespace.contract}.
     *
     * @param values the payload, before its check against the contract
     * @return the step output: the event's {@code eventId} and {@code name}
     * @throws IllegalArgumentException when the payload does not match the contract
     */
    public ObjectNode emit(String event, JsonNode values) {
        EventContractSpec contract = contracts.get(event);
        if (contract == null) {
            throw new IllegalStateException("No aggregate declares the event contract '" + event
                    + "'");
        }
        ObjectNode data = EventPayloads.check("event '" + event + "'",
                contract.getOutputParameters(), values);
        Optional<ExecutionId> execution = DurableScope.rootExecution();
        Optional<String> step = DurableScope.actionKey();
        String eventId = execution.isPresent() && step.isPresent()
                ? EventIds.emitted(event, execution.get().value(), step.get(), null)
                : randomId();
        EventRecord record = new EventRecord(eventId, event, clock.instant(),
                EventPayloads.encode(data, EventTrace.current()));
        if (!DurableScope.publish(record)) {
            log.append(List.of(record));
            appended.run();
        }
        onEmit.accept(event);
        ObjectNode output = MAPPER.createObjectNode();
        output.put("eventId", eventId);
        output.put("name", event);
        return output;
    }

    private static String randomId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return EventIds.PREFIX + HexFormat.of().formatHex(bytes);
    }
}
