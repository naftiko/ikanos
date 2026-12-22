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
 * An entry of a {@link ClientStateStore}.
 *
 * @param value the stored bytes, as written
 * @param version the version of this write, never {@link ClientStateStore#ABSENT}
 * @param expiresAt the expiry, in store time, or {@code null} when the entry never expires
 */
public record ClientEntry(byte[] value, long version, Instant expiresAt) {

    public ClientEntry {
        Objects.requireNonNull(value, "value");
        value = value.clone();
    }

    /** The stored bytes; a copy, so the entry stays as read. */
    @Override
    public byte[] value() {
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ClientEntry entry && version == entry.version
                && java.util.Arrays.equals(value, entry.value)
                && Objects.equals(expiresAt, entry.expiresAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(java.util.Arrays.hashCode(value), version, expiresAt);
    }

    @Override
    public String toString() {
        // Never the value: it may be a sealed secret, and is opaque either way.
        return "ClientEntry[version=" + version + ", expiresAt=" + expiresAt + "]";
    }
}
