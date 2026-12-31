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
import java.util.Optional;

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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Control port resource for the dead letters of MCP Events (plan item 30): the events of consumed
 * sources that could not be processed, and the runs of flows that failed because the capability
 * changed before they ended, whatever started them.
 *
 * <p>{@code GET /events/dead-letters} lists them, the oldest first, at most {@code limit}
 * ({@value #DEFAULT_LIMIT} by default, {@value #MAX_LIMIT} at most). {@code GET
 * /events/dead-letters/{id}} gives one. {@code POST /events/dead-letters/{id}} replays it: 202
 * with what the replay started, 404 for an unknown one, 409 for one that cannot be replayed, 503
 * while the capability stops.</p>
 */
public class DeadLettersResource extends ServerResource {

    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 1_000;

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    @Get("json")
    public Representation getDeadLetters() {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        String id = id();
        if (id != null) {
            Optional<ObjectNode> entry = events.getDeadLetter(id);
            if (entry.isEmpty()) {
                return error(Status.CLIENT_ERROR_NOT_FOUND, "No dead letter '" + id + "'");
            }
            return json(entry.get());
        }
        int limit;
        try {
            String given = getQueryValue("limit");
            limit = given == null ? DEFAULT_LIMIT : Integer.parseInt(given.strip());
        } catch (NumberFormatException e) {
            return error(Status.CLIENT_ERROR_BAD_REQUEST, "The limit is not a number");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            return error(Status.CLIENT_ERROR_BAD_REQUEST, "The limit is from 1 to " + MAX_LIMIT);
        }
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode items = root.putArray("deadLetters");
        events.listDeadLetters(limit).forEach(items::add);
        return json(root);
    }

    @Post
    public Representation replay(Representation ignored) {
        EventsRuntime events = events();
        if (events == null) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, "This capability declares no MCP Events");
        }
        String id = id();
        if (id == null) {
            return error(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED,
                    "Replay one dead letter: POST /events/dead-letters/{id}");
        }
        try {
            ObjectNode started = events.replay(id);
            setStatus(Status.SUCCESS_ACCEPTED);
            return json(started);
        } catch (NoSuchElementException e) {
            return error(Status.CLIENT_ERROR_NOT_FOUND, e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(Status.CLIENT_ERROR_CONFLICT, e.getMessage());
        } catch (IllegalStateException e) {
            return error(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, e.getMessage());
        }
    }

    private EventsRuntime events() {
        Capability capability = (Capability) getContext().getAttributes().get("capability");
        return capability == null ? null : capability.getEvents();
    }

    private String id() {
        Object id = getRequestAttributes().get("id");
        return id == null ? null : org.restlet.data.Reference.decode(id.toString());
    }

    private Representation error(Status status, String message) {
        setStatus(status);
        ObjectNode node = MAPPER.createObjectNode();
        node.put("error", message);
        return json(node);
    }

    private static Representation json(ObjectNode node) {
        return new StringRepresentation(node.toString(), MediaType.APPLICATION_JSON);
    }
}
