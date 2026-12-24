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
package io.ikanos.durable;

import java.util.List;
import java.util.Objects;

import io.ikanos.durable.store.EventRecord;

/**
 * The value of an action that publishes events, such as an {@code emit} step: a durable runner
 * journals {@code value} as the action's outcome and appends {@code events} to the event log in
 * the same transaction (the outbox), so the events become readable exactly when the outcome
 * commits. A replay restores {@code value} and publishes nothing again.
 *
 * <p>Only a durable runner can publish: the {@code none} runner keeps no log, so an executor
 * running without a journal appends its events itself and returns a plain value.</p>
 *
 * @param value the action's outcome, as an action that publishes nothing would return it
 * @param events the events to publish with it, in order
 */
public record Publication(Object value, List<EventRecord> events) {

    public Publication {
        events = List.copyOf(Objects.requireNonNull(events, "events"));
    }
}
