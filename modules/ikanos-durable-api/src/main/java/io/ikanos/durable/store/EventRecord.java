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
import java.util.Arrays;
import java.util.Objects;

/**
 * An event to append to the {@link EventLog}: the SEP-3415 envelope without its cursor, which the
 * log gives it.
 *
 * @param eventId the event's identity, which clients deduplicate on; not unique in the log, since
 *        a source may deliver an event twice
 * @param name the event's name, such as a contract {@code voyages.ship-departed}
 * @param timestamp when the event happened, as its producer reports it
 * @param data the payload, encoded by the caller (as journal payloads are)
 */
public record EventRecord(String eventId, String name, Instant timestamp, byte[] data) {

    /** The longest event ID and name the stores keep, in characters. */
    public static final int MAX_KEY_LENGTH = 255;

    public EventRecord {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(timestamp, "timestamp");
        if (eventId.isBlank() || name.isBlank()) {
            throw new IllegalArgumentException("An event needs an ID and a name");
        }
        if (eventId.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("The ID of event '" + abbreviated(name)
                    + "' is longer than " + MAX_KEY_LENGTH + " characters");
        }
        if (name.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("An event name is longer than " + MAX_KEY_LENGTH
                    + " characters: " + abbreviated(name));
        }
        data = data == null ? new byte[0] : data.clone();
    }

    @Override
    public byte[] data() {
        return data.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof EventRecord event && event.eventId.equals(eventId)
                && event.name.equals(name) && event.timestamp.equals(timestamp)
                && Arrays.equals(event.data, data);
    }

    @Override
    public int hashCode() {
        return Objects.hash(eventId, name, timestamp, Arrays.hashCode(data));
    }

    /** A value cut to its first characters, so an error message stays short. */
    static String abbreviated(String value) {
        return value.length() <= 64 ? value : value.substring(0, 64) + "...";
    }

    @Override
    public String toString() {
        return "EventRecord[" + eventId + ", " + name + ", " + timestamp + ", " + data.length
                + " bytes]";
    }
}
