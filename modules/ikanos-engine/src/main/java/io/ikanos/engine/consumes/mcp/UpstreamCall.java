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
package io.ikanos.engine.consumes.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.consumes.InterruptedCallException;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.Executions;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One {@code tools/call} to an upstream MCP server that may answer with a task or ask for input
 * (Execution &amp; Resolution Model §7.14.12).
 *
 * <p>Inside a journaled run (a task, or a journal-backed inline call), the call declares the tasks
 * extension and runs a small journaled run of its own: {@code create} sends the call; then, round
 * after round, {@code await@n} polls an upstream task, {@code answer@n} retries a multi round-trip
 * request with the answers and the upstream's {@code requestState}, or {@code update@n} sends the
 * answers to an upstream task through {@code tasks/update}. A restart restores what was journaled,
 * so the tool is never called twice. Without a journal, the call is sent directly and declares no
 * tasks; an upstream question carries the upstream's {@code requestState} in the caller's sealed
 * state, and the replayed call sends it back.</p>
 *
 * <p>When the tool declares {@code mayElicit: true}, the call also declares the elicitation
 * capability, and an upstream's questions pass through to the caller, keyed under the calling
 * step's path. An upstream that asks without the declaration fails the call. In a journaled run,
 * a send carries only the answers of the caller's latest round, and only once: an upstream that
 * asks the same key again, after rejecting an answer, asks the caller again.</p>
 */
final class UpstreamCall {

    /** Key, under the calling step's path, of the upstream's {@code requestState} when no journal is kept. */
    static final String UPSTREAM_STATE = "upstream-state";

    /** Bounds of the polling interval of an upstream task. */
    static final Duration MIN_POLL = Duration.ofMillis(250);
    static final Duration MAX_POLL = Duration.ofSeconds(30);

    private static final String TASKS = "io.modelcontextprotocol/tasks";

    /** The only input request an upstream may send, and its only mode Ikanos passes on. */
    private static final String ELICITATION_CREATE = "elicitation/create";
    private static final String FORM = "form";

    /** Field of a send and its outcome: the caller's round whose answers it sent. */
    private static final String ANSWERED_IN = "answeredIn";

    /**
     * Field of a task reply: when Ikanos received the {@code create} reply, by its own clock, in
     * epoch milliseconds. Not the upstream's creation time.
     */
    static final String CREATED_AT = "createdAt";
    private static final ObjectMapper JSON = IkanosMappers.json();

    private final McpClientAdapter adapter;
    private final RestletUpstreamTransport transport;
    private final String toolName;
    private final ObjectNode arguments;
    private final Map<String, Object> templates;
    private final boolean mayElicit;
    private final String prefix;
    private final Map<String, JsonNode> answers;
    private final Map<String, JsonNode> carried;
    private final Map<String, JsonNode> latest;
    private final int latestRound;

    UpstreamCall(McpClientAdapter adapter, RestletUpstreamTransport transport, String toolName,
            ObjectNode arguments, Map<String, Object> templates, boolean mayElicit) {
        this.adapter = adapter;
        this.transport = transport;
        this.toolName = toolName;
        this.arguments = arguments;
        this.templates = templates;
        this.mayElicit = mayElicit;
        this.prefix = Executions.currentKeyPrefix();
        this.answers = answersUnder(prefix, ExecutionInputs.answers());
        this.carried = answersUnder(prefix, ExecutionInputs.carried());
        this.latest = answersUnder(prefix, ExecutionInputs.latestAnswers());
        this.latestRound = ExecutionInputs.latestRound();
    }

    /** Runs the call and returns the upstream's {@code CallToolResult}. */
    JsonNode run() {
        if (!DurableScope.isJournaled()) {
            return direct();
        }
        ExecutionResult result = DurableScope.runJournaled(interpreter(), action -> {
            String step = action.path().value();
            ObjectNode payload = (ObjectNode) action.action();
            try {
                if (sendsTheTool(step) && action.resumed() && !adapter.isIdempotent(toolName)) {
                    // Sent by a run before this one, which recorded no answer: the upstream may
                    // have run the tool already
                    throw new ActionFailedException(new Failure(
                            InterruptedCallException.FAILURE_CLASS,
                            InterruptedCallException.of(adapter.getNamespace() + "." + toolName)
                                    .getMessage()));
                }
                if (step.equals("create")) {
                    return reply(call(null, null, true));
                }
                if (step.startsWith("answer")) {
                    ObjectNode reply = reply(call(payload.get("requestState"),
                            payload.get("responses"), true));
                    reply.set(ANSWERED_IN, payload.get(ANSWERED_IN));
                    return reply;
                }
                if (step.startsWith("update")) {
                    update(payload.path("taskId").asString(), payload.get("responses"));
                    ObjectNode task = payload.deepCopy();
                    task.remove("responses");
                    task.put("kind", "task");
                    return task;
                }
                return await(payload);
            } catch (InsufficientScopeException e) {
                // Recorded under its own class (#1220), so the run names the scopes
                throw new ActionFailedException(new Failure(
                        InsufficientScopeException.FAILURE_CLASS, e.toRecord()), e);
            } catch (McpClientException e) {
                throw new ActionFailedException(new Failure("upstream", e.getMessage()), e);
            } catch (TokenUnavailableException e) {
                // Recorded under its own class (#260): the run answers it as a missing token,
                // 503 or an error result, not as an upstream failure
                throw new ActionFailedException(new Failure(TokenUnavailableException.FAILURE_CLASS,
                        e.toRecord()), e);
            }
        }).orElseThrow();
        if (result instanceof ExecutionResult.Completed completed) {
            return (JsonNode) completed.result();
        }
        if (result instanceof ExecutionResult.Suspended suspended) {
            throw questions((JsonNode) suspended.awaiting().get(0).request(), Map.of());
        }
        Failure failure = ((ExecutionResult.Failed) result).failure();
        if (InterruptedCallException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw new InterruptedCallException(failure.message());
        }
        if (TokenUnavailableException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw TokenUnavailableException.fromRecord(failure.message());
        }
        if (InsufficientScopeException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw InsufficientScopeException.fromRecord(failure.message());
        }
        throw new McpClientException(failure.message());
    }

    /**
     * Without a journal: one call, an upstream question carried in the caller's sealed state. An
     * upstream that asks without a {@code requestState} still gets its answers: the carried
     * state is then JSON {@code null}, which says the upstream asked, and no {@code requestState}
     * goes back.
     */
    private JsonNode direct() {
        // Carried apart from the answers: an upstream question keyed like it is still answered.
        JsonNode state = carried.get(UPSTREAM_STATE);
        ObjectNode responses = JSON.createObjectNode();
        answers.forEach(responses::set);
        JsonNode result = call(state, state != null ? responses : null, false);
        String type = resultType(result);
        if (McpResultType.INPUT_REQUIRED.wireValue().equals(type)) {
            requireDeclared(result.path("inputRequests"));
            JsonNode requestState = result.path("requestState");
            throw questions(result.path("inputRequests"), Map.of(prefix + UPSTREAM_STATE,
                    hasState(requestState) ? requestState : JSON.getNodeFactory().nullNode()));
        }
        if (!McpResultType.COMPLETE.wireValue().equals(type)) {
            throw new McpClientException(describe() + " answered '" + type
                    + "' outside a journaled run; declare a durability mode to wait on it");
        }
        return result;
    }

    /** The sub-run's Interpreter: each round's reply decides the next action. */
    private Interpreter interpreter() {
        return view -> {
            JsonNode reply = outcome(view, NodePath.of("create"));
            if (reply == null) {
                return List.of(new Command.ScheduleAction(NodePath.of("create"),
                        JSON.createObjectNode(), null));
            }
            // The caller's round whose answers the last send used: an upstream that asks again
            // gets only answers of a later round, never one it already had.
            int used = 0;
            for (int round = 1;; round++) {
                String kind = reply.path("kind").asString();
                switch (kind) {
                    case "result" -> {
                        return List.of(new Command.Complete(reply.get("result")));
                    }
                    case "failed" -> {
                        // The action's own error class, such as token-unavailable (#260)
                        return List.of(new Command.Fail(new Failure(
                                reply.path("errorClass").asString("upstream"),
                                reply.path("message").asString("The upstream task failed"))));
                    }
                    case "task" -> {
                        NodePath await = NodePath.of("await").visit(round);
                        JsonNode next = outcome(view, await);
                        if (next == null) {
                            return List.of(new Command.ScheduleAction(await, reply, null));
                        }
                        reply = next;
                    }
                    case "ask", "task-ask" -> {
                        boolean task = kind.equals("task-ask");
                        NodePath send = NodePath.of(task ? "update" : "answer").visit(round);
                        JsonNode next = outcome(view, send);
                        if (next == null) {
                            ObjectNode responses = latestRound > used
                                    ? responsesTo(reply.path("inputRequests"))
                                    : JSON.createObjectNode();
                            if (responses.isEmpty()) {
                                return List.of(new Command.AwaitUpdate(
                                        NodePath.of("answers").visit(round),
                                        reply.path("inputRequests")));
                            }
                            ObjectNode payload = JSON.createObjectNode();
                            payload.set("responses", responses);
                            payload.put(ANSWERED_IN, latestRound);
                            if (task) {
                                payload.put("taskId", reply.path("taskId").asString());
                                payload.set("namespace", reply.get("namespace"));
                                if (reply.has("credentials")) {
                                    payload.set("credentials", reply.get("credentials"));
                                }
                                payload.set("pollIntervalMs", reply.get("pollIntervalMs"));
                                payload.set("ttlMs", reply.get("ttlMs"));
                                if (reply.has(CREATED_AT)) {
                                    payload.set(CREATED_AT, reply.get(CREATED_AT));
                                }
                            } else if (reply.has("requestState")) {
                                payload.set("requestState", reply.get("requestState"));
                            }
                            return List.of(new Command.ScheduleAction(send, payload, null));
                        }
                        used = next.path(ANSWERED_IN).asInt(used);
                        reply = next;
                    }
                    default -> {
                        return List.of(new Command.Fail(new Failure("upstream",
                                "Unexpected upstream reply: " + kind)));
                    }
                }
            }
        };
    }

    /**
     * The upstream task a sub-run waits on, walked as {@link #interpreter} walks it: the last
     * reply, when it names a task polled or asking and nothing answered it since; otherwise
     * {@code null}, for a sub-run that ended, that waits on a multi round-trip request, or that
     * is not an upstream call's.
     */
    static JsonNode openTask(ExecutionView view) {
        JsonNode reply = outcome(view, NodePath.of("create"));
        for (int round = 1; reply != null; round++) {
            String kind = reply.path("kind").asString();
            NodePath next;
            switch (kind) {
                case "task" -> next = NodePath.of("await").visit(round);
                case "task-ask" -> next = NodePath.of("update").visit(round);
                case "ask" -> next = NodePath.of("answer").visit(round);
                default -> {
                    return null;
                }
            }
            JsonNode after = outcome(view, next);
            if (after == null) {
                return kind.startsWith("task") && reply.hasNonNull("taskId") ? reply : null;
            }
            reply = after;
        }
        return null;
    }

    private static JsonNode outcome(ExecutionView view, NodePath path) {
        var outcome = view.outcome(path);
        if (outcome.isEmpty()) {
            return null;
        }
        if (outcome.get() instanceof ActionOutcome.Failed failed) {
            ObjectNode node = JSON.createObjectNode();
            node.put("kind", "failed");
            node.put("errorClass", failed.failure().errorClass());
            node.put("message", failed.failure().message());
            return node;
        }
        return (JsonNode) ((ActionOutcome.Succeeded) outcome.get()).value();
    }

    /**
     * Sends {@code tools/call}, with the answers to an earlier round when there are any, and the
     * upstream's {@code requestState} when it sent one: an upstream that asked without one gets
     * its {@code inputResponses} alone (SEP-2322).
     */
    private JsonNode call(JsonNode requestState, JsonNode responses, boolean journaled) {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", arguments);
        if (hasState(requestState)) {
            params.set("requestState", requestState);
            params.set("inputResponses", responses != null ? responses : JSON.createObjectNode());
        } else if (responses != null) {
            params.set("inputResponses", responses);
        }
        ObjectNode capabilities = params.putObject("_meta")
                .putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        if (mayElicit) {
            capabilities.putObject("elicitation");
        }
        if (journaled) {
            capabilities.putObject("extensions").putObject(TASKS);
        }
        Supplier<JsonNode> send = () -> transport.call("tools/call", toolName, params, templates);
        return journaled ? adapter.sendInAction("tools/call", toolName,
                () -> adapter.mayBeSentAgain(toolName), send) : send.get();
    }

    /** The reply of a {@code tools/call}, as the sub-run journals it. */
    private ObjectNode reply(JsonNode result) {
        String type = resultType(result);
        ObjectNode reply = JSON.createObjectNode();
        if (McpResultType.TASK.wireValue().equals(type)) {
            reply.put("kind", "task");
            reply.put("taskId", result.path("taskId").asString());
            // Names the adapter, so cancelling the caller can cancel this task (UpstreamTasks).
            reply.put("namespace", adapter.getNamespace());
            // And what its credentials take from this invocation, sealed, for that cancel.
            String credentials = adapter.sealCredentials(templates);
            if (credentials != null) {
                reply.put("credentials", credentials);
            }
            reply.set("pollIntervalMs", result.get("pollIntervalMs"));
            reply.set("ttlMs", result.get("ttlMs"));
            // Journaled with the task: a wait resumed after a restart ends at the same time
            reply.put(CREATED_AT, System.currentTimeMillis());
        } else if (McpResultType.INPUT_REQUIRED.wireValue().equals(type)) {
            requireDeclared(result.path("inputRequests"));
            reply.put("kind", "ask");
            reply.set("inputRequests", result.path("inputRequests"));
            if (hasState(result.path("requestState"))) {
                reply.set("requestState", result.path("requestState"));
            }
        } else if (McpResultType.COMPLETE.wireValue().equals(type)) {
            reply.put("kind", "result");
            reply.set("result", result);
        } else {
            // Neither a task, a question nor a result: its content is no step output.
            throw new McpClientException(describe() + " answered '" + type
                    + "', which is not a result type Ikanos handles");
        }
        return reply;
    }

    /**
     * Whether the sub-run's action at {@code step} calls the tool, so that a run before this one
     * may have had it run: {@code create} and each {@code answer@n} retry. {@code await@n} only
     * polls, and {@code update@n} sends the caller's answers to the task the tool already
     * started, keyed by the upstream's request keys: an upstream that got them once takes them
     * again as the same answers, or asks again. Both are sent again on resume.
     */
    static boolean sendsTheTool(String step) {
        return step.equals("create") || step.startsWith("answer");
    }

    /**
     * When the wait on {@code task} gives up, in epoch milliseconds: when Ikanos received
     * the {@code create} reply ({@link #CREATED_AT}, journaled with it) plus its
     * {@code ttlMs}, so a wait resumed after a restart or a failover does not outlive the task.
     * A task journaled without that time counts from {@code now}; one without a {@code ttlMs}
     * waits until it ends.
     */
    static long deadline(JsonNode task, long now) {
        long ttl = task.path("ttlMs").asLong(0);
        long createdAt = task.path(CREATED_AT).asLong(now);
        return ttl > 0 ? createdAt + ttl : Long.MAX_VALUE;
    }

    /** Polls an upstream task until it ends, asks, or outlives its ttl. */
    private ObjectNode await(ObjectNode task) throws InterruptedException {
        String taskId = task.path("taskId").asString();
        long interval = Math.clamp(task.path("pollIntervalMs").asLong(1000),
                MIN_POLL.toMillis(), MAX_POLL.toMillis());
        long deadline = deadline(task, System.currentTimeMillis());
        try {
            while (true) {
                ObjectNode params = JSON.createObjectNode();
                params.put("taskId", taskId);
                JsonNode state = poll(taskId, params);
                String status = state.path("status").asString();
                switch (status) {
                    case "completed" -> {
                        ObjectNode reply = JSON.createObjectNode();
                        reply.put("kind", "result");
                        reply.set("result", state.path("result"));
                        return reply;
                    }
                    case "failed", "cancelled" -> {
                        ObjectNode reply = JSON.createObjectNode();
                        reply.put("kind", "failed");
                        reply.put("message", describe() + " task " + status
                                + (state.has("error") ? ": " + state.path("error").path("message")
                                        .asString() : ""));
                        return reply;
                    }
                    case "input_required" -> {
                        requireDeclared(state.path("inputRequests"));
                        ObjectNode reply = task.deepCopy();
                        reply.put("kind", "task-ask");
                        reply.set("inputRequests", state.path("inputRequests"));
                        return reply;
                    }
                    default -> {
                        if (System.currentTimeMillis() > deadline) {
                            ObjectNode reply = JSON.createObjectNode();
                            reply.put("kind", "failed");
                            reply.put("message", describe() + " task expired before it ended");
                            return reply;
                        }
                        if (state.has("pollIntervalMs")) {
                            interval = Math.clamp(state.path("pollIntervalMs").asLong(interval),
                                    MIN_POLL.toMillis(), MAX_POLL.toMillis());
                        }
                        Thread.sleep(interval);
                    }
                }
            }
        } catch (InterruptedException e) {
            // Our own task was cancelled: cancel the upstream one too, best effort.
            try {
                ObjectNode params = JSON.createObjectNode();
                params.put("taskId", taskId);
                transport.call("tasks/cancel", taskId, params, templates);
            } catch (RuntimeException ignored) {
                // The upstream may have ended or be unreachable: nothing more to do.
            }
            throw e;
        }
    }

    /** One poll, sent again as the adapter's {@code resiliency.retry} says. */
    private JsonNode poll(String taskId, ObjectNode params) throws InterruptedException {
        try {
            return adapter.sendInAction("tasks/get", toolName, () -> true,
                    () -> transport.call("tasks/get", taskId, params, templates));
        } catch (McpClientException e) {
            if (transport.retryPolicy() != null && Thread.interrupted()) {
                // Cancelled while it waited to poll again: ends as a wait between two polls does
                InterruptedException interrupted = new InterruptedException(e.getMessage());
                interrupted.initCause(e);
                throw interrupted;
            }
            throw e;
        }
    }

    private void update(String taskId, JsonNode responses) {
        ObjectNode params = JSON.createObjectNode();
        params.put("taskId", taskId);
        params.set("inputResponses", responses);
        // The same answers under the same keys: sent again as on resume (sendsTheTool)
        adapter.sendInAction("tasks/update", toolName, () -> true,
                () -> transport.call("tasks/update", taskId, params, templates));
    }

    /**
     * The answers the caller gave to these upstream requests in its latest round, keyed as the
     * upstream asked.
     */
    private ObjectNode responsesTo(JsonNode requests) {
        ObjectNode responses = JSON.createObjectNode();
        for (String key : requests.propertyNames()) {
            JsonNode answer = latest.get(key);
            if (answer != null) {
                responses.set(key, answer);
            }
        }
        return responses;
    }

    /** The upstream's questions, keyed under the calling step's path, passed through unchanged. */
    private InputRequiredException questions(JsonNode requests, Map<String, JsonNode> carry) {
        List<InputRequiredException.Question> questions = new ArrayList<>();
        for (String key : requests.propertyNames()) {
            questions.add(new InputRequiredException.Question(prefix + keyOf(key), null,
                    requests.get(key)));
        }
        return new InputRequiredException(questions, carry);
    }

    /**
     * Fails the call unless the tool may ask and each of its input requests is one Ikanos declared
     * to the upstream and passes to its caller as its own: an {@code elicitation/create} in form
     * mode. Any other request, such as {@code sampling/createMessage} or a URL-mode elicitation, is
     * a capability neither Ikanos nor its caller declared.
     */
    private void requireDeclared(JsonNode requests) {
        if (!mayElicit) {
            throw new McpClientException(describe() + " asked for input, which it may only do "
                    + "when the consumed tool declares mayElicit: true");
        }
        if (requests.isMissingNode()) {
            return;
        }
        if (!requests.isObject()) {
            throw new McpClientException(describe() + " sent inputRequests that are not an object");
        }
        for (String key : requests.propertyNames()) {
            JsonNode request = requests.get(key);
            String method = request.path("method").asString("");
            if (!ELICITATION_CREATE.equals(method)) {
                throw new McpClientException(describe() + " asked '" + key + "' with '" + method
                        + "', but Ikanos only declares elicitation/create to an upstream");
            }
            // Form is the mode of a request that names none.
            String mode = request.path("params").path("mode").asString(FORM);
            if (!FORM.equals(mode)) {
                throw new McpClientException(describe() + " asked '" + key + "' with a '" + mode
                        + "' mode elicitation, but Ikanos only passes form mode to its caller");
            }
        }
    }

    /** Whether an upstream sent this {@code requestState}: a value, neither absent nor null. */
    private static boolean hasState(JsonNode requestState) {
        return requestState != null && !requestState.isNull() && !requestState.isMissingNode();
    }

    private String describe() {
        return "Upstream MCP tool " + adapter.getNamespace() + "." + toolName;
    }

    private static String resultType(JsonNode result) {
        return result.path(McpResultType.FIELD).asString(McpResultType.COMPLETE.wireValue());
    }

    /**
     * The answers whose key starts with {@code prefix}, the prefix removed and the upstream's own
     * key restored ({@link #keyOf}).
     */
    private static Map<String, JsonNode> answersUnder(String prefix,
            Map<NodePath, Object> answers) {
        Map<String, JsonNode> own = new LinkedHashMap<>();
        answers.forEach((path, value) -> {
            if (path.value().startsWith(prefix)) {
                own.put(upstreamKey(path.value().substring(prefix.length())),
                        JSON.valueToTree(value));
            }
        });
        return own;
    }

    /** Marks an upstream key encoded by {@link #keyOf}. */
    private static final String ENCODED = "~";

    /**
     * The caller-side form of an upstream's input request key, appended to the calling step's
     * path. Upstream keys are opaque, but the caller's answers are keyed by node paths: a key
     * that is not a valid relative path ({@code /confirm}, {@code confirm/}, {@code a//b}, blank)
     * or that starts with {@value #ENCODED} is encoded as {@value #ENCODED} and its base64url,
     * and {@link #upstreamKey} restores it. Other keys are kept as they are.
     */
    static String keyOf(String upstreamKey) {
        if (!upstreamKey.startsWith(ENCODED) && isRelativePath(upstreamKey)) {
            return upstreamKey;
        }
        return ENCODED + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                upstreamKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The upstream's own key for a caller-side key made by {@link #keyOf}. */
    static String upstreamKey(String key) {
        if (!key.startsWith(ENCODED)) {
            return key;
        }
        try {
            return new String(java.util.Base64.getUrlDecoder().decode(key.substring(1)),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return key;
        }
    }

    private static boolean isRelativePath(String key) {
        try {
            new NodePath(key);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
