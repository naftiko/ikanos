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

import io.ikanos.spec.events.EventSourceSpec;

/**
 * A consumed adapter that reads its event sources from a message broker itself, such as the
 * Kafka adapter of the {@code ikanos-client-kafka} module: the events runtime opens one consumer
 * per source of a broker delivery type, and reads it as a {@link BrokerSource}.
 */
public interface BrokerClient {

    /**
     * Opens the consumer of one source, which joins its group and reads from the group's
     * committed position.
     *
     * @param name the source's event name, {@code namespace.source}
     * @param source the source, its {@code delivery} the broker's
     * @throws Exception when the consumer cannot be made; the source tries again later
     */
    BrokerConsumer open(String name, EventSourceSpec source) throws Exception;
}
