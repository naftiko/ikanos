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
 * A schedule a caller created at run time on a flow: what the store keeps of it.
 *
 * @param id the schedule's identifier, unique in the store
 * @param flow the flow it runs, as {@code namespace.flow}
 * @param owner who created it, as the engine names the owner of state bound to a caller; never a
 *        credential
 * @param subject the subject of who created it, for audit, or {@code null}
 * @param clientId the client it was created through, for audit, or {@code null}
 * @param form {@code at}, {@code cron} or {@code everyMs}
 * @param expression the form's value: an instant, a cron expression or a period in milliseconds
 * @param timezone the zone a cron is read in, or {@code null}
 * @param nextAt the next scheduled time
 * @param expiresAt when the schedule ends: nothing fires after it
 * @param createdAt when it was created
 * @param lastAt the scheduled time handled last, or {@code null} before the first
 * @param lastStatus what became of that time, or {@code null}
 * @param data the inputs the flow runs with, as the engine encodes and encrypts them
 */
public record StoredSchedule(String id, String flow, String owner, String subject, String clientId,
        String form, String expression, String timezone, Instant nextAt, Instant expiresAt,
        Instant createdAt, Instant lastAt, String lastStatus, byte[] data) {

    public StoredSchedule {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(form, "form");
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(nextAt, "nextAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(data, "data");
        data = data.clone();
    }

    @Override
    public byte[] data() {
        return data.clone();
    }

    /** This schedule after a scheduled time was handled: its next time and what became of it. */
    public StoredSchedule advancedTo(Instant next, Instant handled, String status) {
        return new StoredSchedule(id, flow, owner, subject, clientId, form, expression, timezone,
                next, expiresAt, createdAt, handled, status, data);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof StoredSchedule that && id.equals(that.id)
                && flow.equals(that.flow) && owner.equals(that.owner)
                && Objects.equals(subject, that.subject)
                && Objects.equals(clientId, that.clientId) && form.equals(that.form)
                && expression.equals(that.expression) && Objects.equals(timezone, that.timezone)
                && nextAt.equals(that.nextAt) && expiresAt.equals(that.expiresAt)
                && createdAt.equals(that.createdAt) && Objects.equals(lastAt, that.lastAt)
                && Objects.equals(lastStatus, that.lastStatus) && Arrays.equals(data, that.data);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, flow, owner, subject, clientId, form, expression, timezone, nextAt,
                expiresAt, createdAt, lastAt, lastStatus, Arrays.hashCode(data));
    }

    @Override
    public String toString() {
        // Never the data (a caller's inputs, even if encrypted) nor who owns it
        return "StoredSchedule[id=" + id + ", flow=" + flow + ", nextAt=" + nextAt + "]";
    }
}
