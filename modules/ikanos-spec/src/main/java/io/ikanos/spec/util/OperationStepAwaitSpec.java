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
package io.ikanos.spec.util;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An {@code await} step: suspends the flow until an event of {@code event} (or one of
 * {@code events}) that holds {@code match} arrives, or until {@code timeoutMs} passes. Its output
 * is {@code {event, timedOut}}; once {@code timeoutMs} passed, the flow fails, or goes on with
 * {@code timedOut: true} under {@code onTimeout: continue}. {@code lookbackMs} is declared and
 * validated only.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OperationStepAwaitSpec extends OperationStepSpec {

    private volatile String event;
    private volatile List<String> events;
    private volatile String match;
    private volatile Long lookbackMs;
    private volatile Long timeoutMs;
    private volatile String onTimeout;

    /** {@code onTimeout}: the step fails once {@code timeoutMs} passed (the default). */
    public static final String TIMEOUT_FAIL = "fail";
    /** {@code onTimeout}: the step ends with {@code timedOut: true}, and the flow goes on. */
    public static final String TIMEOUT_CONTINUE = "continue";

    public OperationStepAwaitSpec() {
        this(null);
    }

    public OperationStepAwaitSpec(String name) {
        super("await", name);
    }

    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    public List<String> getEvents() {
        return events;
    }

    public void setEvents(List<String> events) {
        this.events = events != null ? List.copyOf(events) : null;
    }

    /** @return the awaited events, from {@code event} or {@code events}, in order */
    @JsonIgnore
    public List<String> getEventNames() {
        List<String> names = new ArrayList<>();
        if (event != null) {
            names.add(event);
        }
        if (events != null) {
            names.addAll(events);
        }
        return names;
    }

    /** @return the guard over the arriving event ({@code event}), the inputs and earlier steps */
    public String getMatch() {
        return match;
    }

    public void setMatch(String match) {
        this.match = match;
    }

    public Long getLookbackMs() {
        return lookbackMs;
    }

    public void setLookbackMs(Long lookbackMs) {
        this.lookbackMs = lookbackMs;
    }

    public Long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(Long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /** @return what the step does once {@code timeoutMs} passed: {@code fail} or {@code continue} */
    public String getOnTimeout() {
        return onTimeout;
    }

    public void setOnTimeout(String onTimeout) {
        this.onTimeout = onTimeout;
    }

    /** @return whether the flow goes on, with {@code timedOut: true}, once the wait times out */
    @JsonIgnore
    public boolean continuesOnTimeout() {
        return TIMEOUT_CONTINUE.equals(onTimeout);
    }
}
