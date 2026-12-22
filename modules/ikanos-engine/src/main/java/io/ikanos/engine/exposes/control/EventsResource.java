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

import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Get;
import org.restlet.resource.Post;
import org.restlet.resource.ServerResource;

import io.ikanos.Capability;
import io.ikanos.engine.events.AsyncApiExport;
import io.ikanos.engine.events.EventsRuntime;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * Control port views of MCP Events for operators (plan item 25), read-only but for the purge:
 *
 * <ul>
 * <li>{@code GET /events/sources}: the consumed sources, aggregate contracts and triggered flows,
 * with what their events did since the capability started;</li>
 * <li>{@code GET /events/subscriptions}: the exposed events and their stored webhook
 * subscriptions, without secrets;</li>
 * <li>{@code GET /events/waits?limit=n}: the open waits of {@code await} steps, the oldest
 * first;</li>
 * <li>{@code GET /events/buffers?limit=n&after=id}: the buffers of stateful triggers, a page at
 * a time;</li>
 * <li>{@code POST /events/purge}: purges ended waits and stale buffer entries at once, which the
 * engine otherwise does every hour.</li>
 * <li>{@code GET /events/asyncapi}: the AsyncAPI 3.1 document of the exposed events (plan item
 * 27), as {@code ikanos export asyncapi} writes it.</li>
 * </ul>
 *
 * <p>Each answers 404 when the capability declares no MCP Events.</p>
 */
public class EventsResource extends ServerResource {

    static final String SOURCES = "sources";
    static final String SUBSCRIPTIONS = "subscriptions";
    static final String WAITS = "waits";
    static final String BUFFERS = "buffers";
    static final String PURGE = "purge";
    static final String ASYNCAPI = "asyncapi";

    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 1_000;

    @Get("json")
    public Representation getView() {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        String view = getReference().getLastSegment(true, false);
        if (SOURCES.equals(view)) {
            return json(events.sourcesView());
        }
        if (SUBSCRIPTIONS.equals(view)) {
            return json(events.subscriptionsView());
        }
        if (ASYNCAPI.equals(view)) {
            try {
                return json(AsyncApiExport.build(capability().getSpec(), null));
            } catch (IllegalArgumentException e) {
                return error(Status.CLIENT_ERROR_NOT_FOUND, e.getMessage());
            }
        }
        if (PURGE.equals(view)) {
            return error(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED,
                    "Purge ended waits and stale buffer entries: POST /events/purge");
        }
        Integer limit = limit();
        if (limit == null) {
            return error(Status.CLIENT_ERROR_BAD_REQUEST, "The limit is from 1 to " + MAX_LIMIT);
        }
        if (WAITS.equals(view)) {
            return json(events.waitsView(limit));
        }
        return json(events.buffersView(getQueryValue("after"), limit));
    }

    @Post
    public Representation purge(Representation ignored) {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        if (!PURGE.equals(getReference().getLastSegment(true, false))) {
            return error(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, "This view is read-only");
        }
        return json(events.purge());
    }

    /** The {@code limit} asked, {@value #DEFAULT_LIMIT} by default, or {@code null} if invalid. */
    private Integer limit() {
        String given = getQueryValue("limit");
        if (given == null) {
            return DEFAULT_LIMIT;
        }
        try {
            int limit = Integer.parseInt(given.strip());
            return limit < 1 || limit > MAX_LIMIT ? null : limit;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private EventsRuntime events() {
        Capability capability = capability();
        return capability == null ? null : capability.getEvents();
    }

    private Capability capability() {
        return (Capability) getContext().getAttributes().get("capability");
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
