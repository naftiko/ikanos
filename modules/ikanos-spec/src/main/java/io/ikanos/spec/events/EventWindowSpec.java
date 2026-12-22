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
package io.ikanos.spec.events;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The window of a trigger ({@code on.window}), in processing time: the time the engine received
 * each event.
 *
 * <ul>
 * <li>{@code tumbling}: back-to-back windows of {@code sizeMs}, aligned on the epoch; the flow
 * starts when one closes.</li>
 * <li>{@code hopping}: windows of {@code sizeMs} starting every {@code advanceMs}, so an event
 * falls in several; each starts the flow when it closes.</li>
 * <li>{@code sliding}: each event starts the flow at once with the events of the {@code sizeMs}
 * before it, itself included.</li>
 * <li>{@code session}: a window that closes {@code sizeMs} after its last event, or once it holds
 * {@code maxEvents}.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventWindowSpec {

    public static final String TUMBLING = "tumbling";
    public static final String HOPPING = "hopping";
    public static final String SLIDING = "sliding";
    public static final String SESSION = "session";

    private volatile String kind;
    private volatile Long sizeMs;
    private volatile Long advanceMs;

    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    /** @return the window's length, or a session's quiet period, in milliseconds */
    public Long getSizeMs() { return sizeMs; }
    public void setSizeMs(Long sizeMs) { this.sizeMs = sizeMs; }

    /** @return how far apart hopping windows start, in milliseconds, or {@code null} */
    public Long getAdvanceMs() { return advanceMs; }
    public void setAdvanceMs(Long advanceMs) { this.advanceMs = advanceMs; }
}
