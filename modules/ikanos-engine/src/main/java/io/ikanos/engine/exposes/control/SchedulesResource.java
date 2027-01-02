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
package io.ikanos.engine.exposes.control;

import java.util.NoSuchElementException;

import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Get;
import org.restlet.resource.Post;
import org.restlet.resource.ServerResource;

import io.ikanos.Capability;
import io.ikanos.engine.events.EventsRuntime;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * Control port resource for the schedules of flows ({@code on.schedule}), beside the views of
 * {@link EventsResource}:
 *
 * <ul>
 * <li>{@code GET /events/schedules}: each schedule with its flow, form, next time, whether it is
 * paused, the last time this replica handled and what it fired and skipped;</li>
 * <li>{@code POST /events/schedules/{flow}/pause} and {@code .../resume}: pauses the schedule of
 * the flow {@code namespace.flow}, or resumes it; answers the schedule;</li>
 * <li>{@code POST /events/schedules/{flow}/run}: starts the flow now, without moving the
 * schedule: 202 when it started, 409 with the reason when it did not (a run still going, or
 * {@code on.when} not holding), 503 while the start cannot be recorded;</li>
 * <li>{@code POST /events/schedules/{scheduleId}/cancel}: cancels a schedule a caller created at
 * run time on a {@code schedulable} flow, listed with {@code kind: agent}: the 500
 * oldest, with {@code truncated: true} when there are more.</li>
 * </ul>
 *
 * <p>Each answers 404 when the capability declares no MCP Events, or the flow no schedule.</p>
 */
public class SchedulesResource extends ServerResource {

    static final String PAUSE = "pause";
    static final String RESUME = "resume";
    static final String RUN = "run";
    static final String CANCEL = "cancel";

    @Get("json")
    public Representation getSchedules() {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        if (getRequestAttributes().get("flow") != null) {
            return error(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED,
                    "Pause, resume or run a schedule: POST /events/schedules/{flow}/{pause|"
                            + "resume|run}");
        }
        return json(events.schedulesView());
    }

    @Post
    public Representation act(Representation ignored) {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        Object flowAttribute = getRequestAttributes().get("flow");
        Object action = getRequestAttributes().get("action");
        if (flowAttribute == null || action == null) {
            return error(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED,
                    "The list is read-only: POST /events/schedules/{flow}/{pause|resume|run}");
        }
        String flow = org.restlet.data.Reference.decode(flowAttribute.toString());
        try {
            switch (action.toString()) {
                case PAUSE:
                    return json(events.pauseSchedule(flow, true));
                case RESUME:
                    return json(events.pauseSchedule(flow, false));
                case RUN:
                    ObjectNode started = events.runSchedule(flow);
                    setStatus(started.path("started").asBoolean() ? Status.SUCCESS_ACCEPTED
                            : Status.CLIENT_ERROR_CONFLICT);
                    return json(started);
                case CANCEL:
                    // Of a schedule a caller created: the path names it, not a flow
                    return json(events.cancelSchedule(flow));
                default:
                    return error(Status.CLIENT_ERROR_NOT_FOUND, "No action '" + action
                            + "' on a schedule: pause, resume, run or cancel");
            }
        } catch (NoSuchElementException e) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            return error(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, e.getMessage());
        }
    }

    private EventsRuntime events() {
        Capability capability = (Capability) getContext().getAttributes().get("capability");
        return capability == null ? null : capability.getEvents();
    }

    private Representation error(Status status, String message) {
        setStatus(status);
        ObjectNode node = IkanosMappers.json().createObjectNode();
        node.put("error", message);
        return json(node);
    }

    private static Representation json(ObjectNode node) {
        return new StringRepresentation(node.toString(), MediaType.APPLICATION_JSON);
    }
}
