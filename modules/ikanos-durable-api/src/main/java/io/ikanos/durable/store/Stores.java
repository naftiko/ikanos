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

import java.util.Objects;

/**
 * The storage a durable mode runs on, opened by a {@link StoreProvider}.
 *
 * <p>Closing releases what the provider opened, such as a database file. Stores held in process
 * memory have nothing to release.</p>
 *
 * @param journal the journal of each execution
 * @param index the execution index
 * @param queue runnable executions and due timers
 * @param inbox signals and updates
 * @param blobs large payloads
 * @param events the events the capability publishes; a set opened without one carries
 *        {@link EventLog#unsupported}
 * @param subscriptions the webhook subscriptions of the events the capability serves; a set
 *        opened without them carries {@link SubscriptionStore#unsupported}
 * @param schedules the schedules callers created at run time; a set opened without them
 *        carries {@link ScheduleStore#unsupported}
 * @param onClose what {@link #close()} runs; it must tolerate being run twice
 */
public record Stores(JournalStore journal, ExecutionIndex index, WorkQueue queue,
        SignalInbox inbox, BlobStore blobs, EventLog events, SubscriptionStore subscriptions,
        ScheduleStore schedules, Runnable onClose) implements AutoCloseable {

    /** Why a store set opened without an event log refuses events. */
    static final String NO_EVENT_LOG = "These stores keep no event log";

    /** Why a store set opened without a subscription store refuses subscriptions. */
    static final String NO_SUBSCRIPTIONS = "These stores keep no event subscriptions";

    /** Why a store set opened without a schedule store refuses schedules. */
    static final String NO_SCHEDULES = "These stores keep no schedules";

    public Stores {
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(queue, "queue");
        Objects.requireNonNull(inbox, "inbox");
        Objects.requireNonNull(blobs, "blobs");
        events = events == null ? EventLog.unsupported(NO_EVENT_LOG) : events;
        subscriptions = subscriptions == null
                ? SubscriptionStore.unsupported(NO_SUBSCRIPTIONS) : subscriptions;
        schedules = schedules == null ? ScheduleStore.unsupported(NO_SCHEDULES) : schedules;
        onClose = onClose == null ? () -> { } : onClose;
    }

    /** Stores without a schedule store. */
    public Stores(JournalStore journal, ExecutionIndex index, WorkQueue queue, SignalInbox inbox,
            BlobStore blobs, EventLog events, SubscriptionStore subscriptions, Runnable onClose) {
        this(journal, index, queue, inbox, blobs, events, subscriptions, null, onClose);
    }

    /** Stores without a subscription store. */
    public Stores(JournalStore journal, ExecutionIndex index, WorkQueue queue, SignalInbox inbox,
            BlobStore blobs, EventLog events, Runnable onClose) {
        this(journal, index, queue, inbox, blobs, events, null, null, onClose);
    }

    /** Stores without an event log. */
    public Stores(JournalStore journal, ExecutionIndex index, WorkQueue queue, SignalInbox inbox,
            BlobStore blobs, Runnable onClose) {
        this(journal, index, queue, inbox, blobs, null, onClose);
    }

    /** Stores without an event log, with nothing to release on close. */
    public Stores(JournalStore journal, ExecutionIndex index, WorkQueue queue, SignalInbox inbox,
            BlobStore blobs) {
        this(journal, index, queue, inbox, blobs, null, null, null, null);
    }

    /** Releases what the provider opened; the stores must not be used afterwards. */
    @Override
    public void close() {
        onClose.run();
    }
}
