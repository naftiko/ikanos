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

import java.time.Instant;
import java.util.Map;

/**
 * One record of a broker source.
 *
 * @param topic the topic it was read from
 * @param partition its partition
 * @param offset its offset in the partition
 * @param key its key as UTF-8 text, or {@code null}
 * @param value its value, or {@code null} for a tombstone (a deleted key)
 * @param headers its headers, each value as UTF-8 text, the last one of a repeated name
 * @param timestamp its time, as the broker reports it
 */
public record BrokerRecord(String topic, int partition, long offset, String key, byte[] value,
        Map<String, String> headers, Instant timestamp) {

    public BrokerRecord {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }
}
