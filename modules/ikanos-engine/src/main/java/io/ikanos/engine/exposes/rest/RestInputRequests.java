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
package io.ikanos.engine.exposes.rest;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.engine.consumes.ConsumedCallerExposure;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.consumes.mcp.UpstreamTasks;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.execution.Elicitation;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerBinding;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.AgentIdentityResolver;
import io.ikanos.engine.exposes.mcp.InlineRounds;
import io.ikanos.engine.exposes.mcp.InputRequests;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.validation.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * REST operations that ask their caller for input ({@code elicit} steps), answered in rounds.
 *
 * <p>An operation that asks answers {@code 202 Accepted}, with MCP's {@code inputRequests} as its
 * body and a {@code Location} under {@value #PREFIX}: a sealed handle the caller {@code POST}s
 * its {@code inputResponses} to. The answer is the operation's own response once it completes,
 * or another {@code 202} with the next questions. In a durable mode the handle names a hidden
 * execution ({@link InlineRounds}), so steps run before the question, a write included, are
 * restored rather than run again; {@code GET} on the handle replays the last answer and
 * {@code DELETE} cancels. Under {@code none}, the handle carries the operation's input
 * parameters and the answers so far, and each answer replays the operation from the start.</p>
 *
 * <p>The {@code 202} and every answer on the handle carry {@code Cache-Control: no-store} only,
 * whatever the operation's {@code ttlMs} and {@code cacheScope} declare
 * ({@link RestCacheControl#noStore}).</p>
 */
public final class RestInputRequests {

    /** Path prefix of the answer resource, reserved in every REST adapter. */
    public static final String PREFIX = "/_ikanos/executions/";

    /**
     * Largest handle, in characters, carried in a URL under {@code none}. Restlet's Netty listener
     * takes a request line of at most 4 KiB (a fixed limit; headers have their own 8 KiB,
     * {@code http.requestHeaderSize}) and answers 414 beyond: 3 KiB leaves 1 KiB to the method,
     * the mount, {@value #PREFIX} and the protocol version.
     */
    static final int MAX_HANDLE = 3 * 1024;

    /** Request digest every handle is sealed with: what it is bound to sits in the handle. */
    static final String DIGEST = "rest-input";

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final Capability capability;
    private final String namespace;
    private final String mount;
    private final McpRequestState requestState;
    private final InlineRounds inline;
    private final Map<String, ResourceRestlet> restlets = new LinkedHashMap<>();

    /**
     * @param mount the path the adapter is mounted under ({@code path:}), or {@code null} or
     *        {@code /} at the root: the {@code Location} of an answer starts with it
     * @param stopping whether the process is shutting down
     */
    public RestInputRequests(Capability capability, String namespace, String mount,
            BooleanSupplier stopping) {
        this.capability = capability;
        this.namespace = namespace;
        this.mount = mount == null || "/".equals(mount) ? "" : mount;
        this.requestState = McpRequestState.withKey(capability.getSealingKey(),
                capability.getSpecDigest());
        Durability durability = capability.getDurability();
        this.inline = durability != null && durability.isDurable()
                ? new InlineRounds(durability.runner(), Clock.systemUTC(), stopping)
                        .whenCancelled(id -> UpstreamTasks.cancelUnder(capability,
                                durability.runner(), id))
                : null;
    }

    /** Registers the restlet of a resource, so an answer can reach its operations. */
    void register(String resourcePath, ResourceRestlet restlet) {
        restlets.put(resourcePath, restlet);
    }

    /** Whether the operation may ask its caller for input. */
    boolean applies(RestServerOperationSpec operation) {
        return Elicitation.mayAsk(capability, operation.getRef(), operation.getCall(),
                operation.getSteps());
    }

    /** Runs the first round of an operation that may ask. */
    void first(ResourceRestlet restlet, RestServerOperationSpec operation, Request request,
            Response response, Map<String, Object> parameters) {
        String principal = ConsumedCallerExposure.reaches(capability, operation.getRef(),
                operation.getCall(), operation.getSteps()) ? presented(request)
                        : principal(request);
        ObjectNode bound = bound(restlet, operation);
        // The caller's claims (#998) are never written into the handle or the journal: an answer
        // rebuilds them from its own validated token
        JsonNode arguments = MAPPER.valueToTree(withoutCallerRoot(parameters));
        try {
            if (inline != null) {
                InlineRounds.Round round = inline.run(entry(restlet, operation), principal,
                        presented(request), arguments, null, 0, null,
                        () -> restlet.runForRounds(operation, parameters));
                render(round, bound, response);
            } else {
                bound.set("parameters", arguments);
                replay(restlet, operation, parameters, MAPPER.createObjectNode(),
                        MAPPER.createObjectNode(), principal, bound, response);
            }
        } catch (TokenUnavailableException e) {
            noToken(restlet, response, e);
        }
    }

    /**
     * A consumed oauth2 adapter could not get an access token (#260): the round failed, so a
     * retry of its handle is gone, and the caller gets the 503 and its {@code Retry-After}.
     */
    private static void noToken(ResourceRestlet restlet, Response response,
            TokenUnavailableException e) {
        restlet.sendError(response, Status.SERVER_ERROR_SERVICE_UNAVAILABLE, e.getMessage(),
                "Operation in rounds could not get an access token", e);
    }

    /** The answer resource: {@code POST} answers, {@code GET} replays, {@code DELETE} cancels. */
    Restlet answerResource() {
        return new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                Object handle = request.getAttributes().get("handle");
                LiveCaller.runAs(LiveCaller.of(request), () -> answer(request, response,
                        handle != null ? handle.toString() : ""));
                // Every answer on a handle is this caller's: its questions or what its answers
                // completed, never to be served to another caller from a cache
                RestCacheControl.noStore(response);
            }
        };
    }

    void answer(Request request, Response response, String handle) {
        String presented = presented(request);
        McpRequestState.Content state;
        try {
            state = requestState.open(handle, presented, DIGEST);
        } catch (IllegalArgumentException e) {
            gone(response);
            return;
        }
        String principal = state.principal();
        JsonNode bound = state.bound();
        // Adapters of one capability share the sealing key: a handle of another adapter, which
        // may serve the same path and method with other work, is not this adapter's.
        ResourceRestlet restlet = bound != null
                && namespace.equals(bound.path("namespace").asString(null))
                        ? restlets.get(bound.path("resource").asString()) : null;
        RestServerOperationSpec operation = restlet == null ? null
                : restlet.getResourceSpec().getOperations().values().stream()
                        .filter(op -> op.getMethod().equals(bound.path("method").asString()))
                        .findFirst().orElse(null);
        if (operation == null) {
            gone(response);
            return;
        }
        // Each round needs the operation's scopes or claims, as its first one did: a token of
        // the same subject that lost them may not answer, replay or cancel it (#999)
        if (!AccessControl.enforce(AccessControl.effective(restlet.getServerSpec(),
                restlet.getResourceSpec(), operation), request, response)) {
            return;
        }
        Method method = request.getMethod();
        if (state.executionId() == null) {
            if (!Method.POST.equals(method)) {
                response.setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
                return;
            }
            JsonNode responses = responses(request, response);
            if (responses == null) {
                return;
            }
            ObjectNode answers = state.answers().deepCopy();
            for (String key : state.pending()) {
                if (responses.has(key)) {
                    answers.set(key, responses.get(key));
                }
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> parameters =
                    MAPPER.convertValue(bound.path("parameters"), Map.class);
            CallerClaims.putInto(parameters, CallerClaims.of(request));
            // An answer that comes with more scopes raises what the operation is bound to
            replay(restlet, operation, parameters, answers, state.carried().deepCopy(),
                    CallerBinding.raise(principal, presented), (ObjectNode) bound, response);
            return;
        }
        ExecutionId id = new ExecutionId(state.executionId());
        ExecutionRecord record = inline == null ? null
                : inline.find(id, principal)
                        .filter(found -> entry(restlet, operation).equals(found.entry()))
                        .orElse(null);
        // The journal knows what the operation is bound to now: maybe more than this handle
        if (record == null || inline.admitted(id, principal, presented).isEmpty()) {
            gone(response);
            return;
        }
        if (Method.GET.equals(method)) {
            InlineRounds.Round waiting = null;
            if (record.status() == ExecutionStatus.SUSPENDED) {
                Optional<InlineRounds.Round> round = inline.waiting(id, principal, presented);
                if (round.isEmpty()) {
                    gone(response);
                    return;
                }
                waiting = round.get();
            }
            if (waiting != null && waiting.questions() != null) {
                // Sealed for the round that asked them: once the operation asked again, the
                // handle of an earlier round would answer nothing.
                render(waiting, (ObjectNode) bound, response);
            } else {
                // Admitted again once read: a wider answer may have completed it meanwhile
                inline.result(id).filter(outcome -> inline.admitted(id, principal, presented)
                        .isPresent()).ifPresentOrElse(outcome -> write(outcome, response),
                        () -> gone(response));
            }
            return;
        }
        if (Method.DELETE.equals(method)) {
            inline.cancel(id);
            response.setStatus(Status.SUCCESS_NO_CONTENT);
            return;
        }
        if (!Method.POST.equals(method)) {
            response.setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            return;
        }
        if (record.status() == ExecutionStatus.CANCELLED
                || record.status() == ExecutionStatus.FAILED) {
            gone(response);
            return;
        }
        JsonNode responses = responses(request, response);
        if (responses == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> parameters = inline.arguments(id)
                .map(arguments -> (Map<String, Object>) MAPPER.convertValue(arguments, Map.class))
                .orElseGet(LinkedHashMap::new);
        CallerClaims.putInto(parameters, CallerClaims.of(request));
        InlineRounds.Round round;
        try {
            round = inline.run(entry(restlet, operation), principal, presented, null, id,
                    state.round(), responses, () -> restlet.runForRounds(operation, parameters));
        } catch (TokenUnavailableException e) {
            noToken(restlet, response, e);
            return;
        } catch (InlineRounds.NotAdmittedException e) {
            gone(response);
            return;
        }
        render(round, (ObjectNode) bound, response);
    }

    /**
     * The parameters without the caller root ({@link CallerRoot}), which is no input: once
     * serialized it would come back as a plain map, which a claim read refuses, and it would keep
     * the caller's claims in the handle or the journal. An input named {@code auth} is kept.
     */
    static Map<String, Object> withoutCallerRoot(Map<String, Object> parameters) {
        if (parameters == null || !(parameters.get(Resolver.CALLER_ROOT) instanceof CallerRoot)) {
            return parameters;
        }
        Map<String, Object> inputs = new LinkedHashMap<>(parameters);
        inputs.remove(Resolver.CALLER_ROOT);
        return inputs;
    }

    /** Under {@code none}: runs the operation from the start with the answers so far. */
    private void replay(ResourceRestlet restlet, RestServerOperationSpec operation,
            Map<String, Object> parameters, ObjectNode answers, ObjectNode carried,
            String principal, ObjectNode bound, Response response) {
        Map<NodePath, Object> updates = new LinkedHashMap<>();
        answers.properties().forEach(e -> updates.put(new NodePath(e.getKey()), e.getValue()));
        Map<NodePath, Object> state = new LinkedHashMap<>();
        carried.properties().forEach(e -> state.put(new NodePath(e.getKey()), e.getValue()));
        try {
            JsonNode outcome = ExecutionInputs.replaying(updates, state,
                    () -> restlet.runForRounds(operation, parameters));
            write(outcome, response);
        } catch (InputRequiredException e) {
            List<String> pending = new ArrayList<>();
            e.questions().forEach(question -> pending.add(question.key()));
            // A key asked again is open again: its old answer is never replayed for it.
            answers.remove(pending);
            // A URL mode step asked again keeps only its latest answer, so the handle does not
            // grow with each round.
            answers.remove(e.droppedAnswers());
            // State a replay needs, such as an upstream's requestState, travels apart from the
            // answers: an upstream question keyed like it never overwrites it.
            e.carry().forEach(carried::set);
            String handle =
                    requestState.sealReplay(principal, DIGEST, answers, carried, pending, bound);
            if (handle.length() > MAX_HANDLE) {
                restlet.sendError(response, Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE,
                        "This operation asks for input, and its request is too large to carry "
                                + "in the answer URL; declare a durability mode",
                        "Request too large for an input request handle", e);
                return;
            }
            accepted(response, handle, InputRequests.of(e));
        } catch (TokenUnavailableException e) {
            // Under none, a retry replays the operation from the start: 503, never gone (#260)
            noToken(restlet, response, e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void render(InlineRounds.Round round, ObjectNode bound, Response response) {
        if (round.result() != null) {
            write(round.result(), response);
            return;
        }
        List<String> pending = new ArrayList<>();
        round.questions().propertyNames().forEach(pending::add);
        String handle = requestState.seal(round.binding(), DIGEST, MAPPER.createObjectNode(), pending,
                round.executionId().value(), round.round(), bound, round.expiresAt());
        accepted(response, handle, round.questions());
    }

    private void accepted(Response response, String handle, ObjectNode questions) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("status", "input_required");
        body.set("inputRequests", questions);
        response.setStatus(Status.SUCCESS_ACCEPTED);
        response.setLocationRef(mount + PREFIX + handle);
        response.setEntity(body.toString(), MediaType.APPLICATION_JSON);
        // The handle is bound to this caller, whatever the operation's ttlMs and cacheScope say
        RestCacheControl.noStore(response);
    }

    private static void write(JsonNode outcome, Response response) {
        response.setStatus(Status.valueOf(outcome.path("status").asInt(200)));
        if (outcome.has("body")) {
            response.setEntity(outcome.path("body").asString(),
                    MediaType.valueOf(outcome.path("mediaType").asString("application/json")));
        }
    }

    private static void gone(Response response) {
        response.setStatus(Status.CLIENT_ERROR_GONE);
        response.setEntity("{\"error\":\"This input request has expired or is unknown; call "
                + "the operation again\"}", MediaType.APPLICATION_JSON);
    }

    private ObjectNode bound(ResourceRestlet restlet, RestServerOperationSpec operation) {
        ObjectNode bound = MAPPER.createObjectNode();
        bound.put("namespace", namespace);
        bound.put("resource", restlet.getResourceSpec().getPath());
        bound.put("method", operation.getMethod());
        return bound;
    }

    private String entry(ResourceRestlet restlet, RestServerOperationSpec operation) {
        return "rest:" + namespace + " " + operation.getMethod() + " "
                + restlet.getResourceSpec().getPath();
    }

    /**
     * Who the input request is bound to: the owner MCP binds its tasks and {@code requestState}
     * to ({@link AgentIdentityResolver#ownerOf}). Under {@code oauth2} it is the token's issuer
     * and subject, so a token refreshed while a person answers still answers (see
     * {@link #presented} for more); otherwise nobody in particular, and the handle itself is the
     * capability.
     */
    String principal(Request request) {
        return AgentIdentityResolver.ownerOf(namespace, request, Optional.empty());
    }

    /**
     * The binding of a request to its caller's token: what an input request of an operation that
     * reaches a consumed adapter with {@code propagation: exchange} is bound to (#1631), so a
     * token of another client, or with fewer scopes, does not answer it.
     */
    private String presented(Request request) {
        return CallerBinding.of(principal(request), LiveCaller.of(request));
    }

    /**
     * The {@code inputResponses} of an answer: none for an empty body, which asks again. A body
     * that is no JSON object, or whose {@code inputResponses} is missing or no object, answers
     * {@code 400} naming the problem, and this returns {@code null}.
     */
    private static JsonNode responses(Request request, Response response) {
        String text;
        try {
            text = request.getEntity() != null && request.getEntity().isAvailable()
                    ? request.getEntity().getText() : null;
        } catch (IOException e) {
            badRequest(response, "The answer body could not be read: " + e.getMessage());
            return null;
        }
        if (text == null || text.isBlank()) {
            return MAPPER.createObjectNode();
        }
        JsonNode body;
        try {
            body = MAPPER.readTree(text);
        } catch (JacksonException e) {
            badRequest(response, "The answer body is not valid JSON: "
                    + e.getOriginalMessage());
            return null;
        }
        if (!body.isObject()) {
            badRequest(response, "The answer body must be a JSON object with inputResponses");
            return null;
        }
        if (body.isEmpty()) {
            return MAPPER.createObjectNode();
        }
        if (!body.path("inputResponses").isObject()) {
            badRequest(response, "The answer body must carry its answers in an inputResponses "
                    + "object, keyed as inputRequests asked them");
            return null;
        }
        return body.get("inputResponses");
    }

    private static void badRequest(Response response, String message) {
        ObjectNode error = MAPPER.createObjectNode();
        error.put("error", message);
        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        response.setEntity(error.toString(), MediaType.APPLICATION_JSON);
    }
}
