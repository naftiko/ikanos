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
package io.ikanos.durable.store;

import java.time.Instant;
import java.util.Objects;

/**
 * An event as the {@link EventLog} holds it.
 *
 * @param sequence its place in the log, from 1: the cursor a reader resumes after. Sequence order
 *        is commit order, so no event is ever committed below a sequence a reader has passed
 * @param recordedAt the store time at which it was appended, which retention reads
 * @param event the event
 */
public record LoggedEvent(long sequence, Instant recordedAt, EventRecord event) {

    public LoggedEvent {
        Objects.requireNonNull(recordedAt, "recordedAt");
        Objects.requireNonNull(event, "event");
        if (sequence < 1) {
            throw new IllegalArgumentException("An event sequence starts at 1: " + sequence);
        }
    }
}
