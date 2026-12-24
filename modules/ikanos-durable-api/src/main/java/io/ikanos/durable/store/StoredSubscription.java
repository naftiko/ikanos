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
 * One webhook subscription, as a {@link SubscriptionStore} keeps it.
 *
 * @param id the subscription's identifier
 * @param name the event it subscribes to
 * @param value the subscription, encoded and encrypted by the engine
 * @param expiresAt when it expires unless refreshed, or {@code null} for never
 * @param createdAt when it was first stored
 * @param cursor its delivery position, kept apart from the value so that a replica saves it
 *        alone ({@link SubscriptionStore#updateCursor}), or {@code null} when none was saved apart
 */
public record StoredSubscription(String id, String name, byte[] value, Instant expiresAt,
        Instant createdAt, String cursor) {

    /** A subscription with no cursor saved apart from its value. */
    public StoredSubscription(String id, String name, byte[] value, Instant expiresAt,
            Instant createdAt) {
        this(id, name, value, expiresAt, createdAt, null);
    }

    public StoredSubscription {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(createdAt, "createdAt");
        value = value.clone();
    }

    @Override
    public byte[] value() {
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof StoredSubscription that && id.equals(that.id)
                && name.equals(that.name) && java.util.Arrays.equals(value, that.value)
                && Objects.equals(expiresAt, that.expiresAt) && createdAt.equals(that.createdAt)
                && Objects.equals(cursor, that.cursor);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, java.util.Arrays.hashCode(value), expiresAt, createdAt,
                cursor);
    }

    @Override
    public String toString() {
        // Never the value: it holds a signing secret, even if encrypted
        return "StoredSubscription[id=" + id + ", name=" + name + "]";
    }
}
