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
import java.util.List;

/** The consumer of one broker source, used by one thread, except {@link #wakeup}. */
public interface BrokerConsumer extends AutoCloseable {

    /**
     * The next records, waiting at most {@code timeout} for some.
     *
     * @return the records, in their order within each partition; empty when none came
     * @throws Exception when the broker cannot be read, or {@link #wakeup} was called
     */
    List<BrokerRecord> poll(Duration timeout) throws Exception;

    /**
     * Records in the broker that the records given, and every one before them in their
     * partitions, are processed, so that the group reads on after them.
     *
     * @throws Exception when the commit fails, as when the partitions moved to another member
     */
    void commit(List<BrokerRecord> processed) throws Exception;

    /** Breaks a {@link #poll} in progress, from another thread. */
    void wakeup();

    /** Leaves the group, without committing. */
    @Override
    void close();
}
