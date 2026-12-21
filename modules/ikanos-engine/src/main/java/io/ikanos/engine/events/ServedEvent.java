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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * One event type an exposed MCP adapter serves (plan item 7): its wire name, the log name its
 * events are read under, what {@code events/list} says of it, and what each subscriber gets.
 *
 * @param name the wire name, {@code <adapter namespace>.<key>}
 * @param logName the name its events have in the event log: the contract for an event with
 *        {@code ref}, the wire name for a direct route, which publishes under it
 * @param description what it is, or {@code null}
 * @param inputParameters the subscription arguments, each named
 * @param payload the payload's fields: the contract's, or the event's own
 * @param view what one subscriber receives of an event
 * @param scopes the scopes a subscriber's token must hold; empty for none
 */
public record ServedEvent(String name, String logName, String description,
        List<InputParameterSpec> inputParameters, Map<String, EventPayloadParameterSpec> payload,
        SubscriberView view, List<String> scopes) {

    public ServedEvent {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(logName, "logName");
        Objects.requireNonNull(view, "view");
        inputParameters = List.copyOf(inputParameters);
        payload = payload == null ? Map.of() : payload;
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    /** The arguments a subscriber's filter reads: those it gave, then each declared default. */
    public Map<String, Object> arguments(Map<String, Object> given) {
        Map<String, Object> arguments = new LinkedHashMap<>(given == null ? Map.of() : given);
        for (InputParameterSpec parameter : inputParameters) {
            if (!arguments.containsKey(parameter.getName())
                    && parameter.getDefaultValue() != null) {
                arguments.put(parameter.getName(), IkanosMappers.json().convertValue(
                        parameter.getDefaultValue(), Object.class));
            }
        }
        return arguments;
    }

    /** The subscription arguments of {@code spec}, each given its key as name. */
    static List<InputParameterSpec> named(Map<String, InputParameterSpec> parameters) {
        List<InputParameterSpec> named = new ArrayList<>();
        parameters.forEach((key, parameter) -> {
            if (parameter.getName() == null) {
                parameter.setName(key);
            }
            named.add(parameter);
        });
        return named;
    }
}
