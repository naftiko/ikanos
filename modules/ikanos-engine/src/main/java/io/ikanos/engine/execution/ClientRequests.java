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
package io.ikanos.engine.execution;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;

/**
 * The requests a {@code sample} or {@code roots} step sends its caller, and the checks on the
 * answers: a {@code sampling/createMessage} request for a completion from the client's model,
 * and a {@code roots/list} request for the client's roots (MCP {@code 2026-07-28} input
 * requests). Each is asked under the step's key, as an {@code elicit} step's question is, and the
 * answer, once checked, becomes the step's output.
 *
 * <p>The answer comes from the client, which may hand it to its user or its model to fill in:
 * it is checked for the shape of the result it claims to be, and only the members of that shape
 * reach later steps.</p>
 */
public final class ClientRequests {

    /** The method of an elicitation input request. */
    public static final String ELICITATION_METHOD = "elicitation/create";

    /** The method of a sampling input request. */
    public static final String SAMPLING_METHOD = "sampling/createMessage";

    /** The method of a roots input request. */
    public static final String ROOTS_METHOD = "roots/list";

    /**
     * What a client must declare to be sent a sampling request: its {@code sampling}
     * capability. Listed next to the elicitation modes ({@code form}, {@code url}) among what an
     * entry may ask for ({@link Elicitation#modes}).
     */
    public static final String SAMPLING = "sampling";

    /** What a client must declare to be sent a roots request: its {@code roots} capability. */
    public static final String ROOTS = "roots";

    private static final ObjectMapper JSON = IkanosMappers.json();

    private ClientRequests() {
    }

    /**
     * What a client must declare to be sent the input request {@code request}: {@link #SAMPLING}
     * or {@link #ROOTS} for those methods, else the elicitation mode it names, form when it names
     * none.
     */
    public static String requirementOf(JsonNode request) {
        String method = request.path("method").asString(ELICITATION_METHOD);
        if (SAMPLING_METHOD.equals(method)) {
            return SAMPLING;
        }
        if (ROOTS_METHOD.equals(method)) {
            return ROOTS;
        }
        return request.path("params").path("mode").asString("form");
    }

    /**
     * The {@code sampling/createMessage} request of a {@code sample} step: each message's text
     * and the system prompt rendered against {@code parameters}, as an {@code elicit} step's
     * message is.
     *
     * @throws IllegalStateException naming the variables nothing provides
     */
    static ObjectNode sampleRequest(OperationStepSampleSpec step, Map<String, Object> parameters) {
        ObjectNode request = JSON.createObjectNode();
        request.put("method", SAMPLING_METHOD);
        ObjectNode params = request.putObject("params");
        ArrayNode messages = params.putArray("messages");
        if (step.getMessages() != null) {
            for (int i = 0; i < step.getMessages().size(); i++) {
                OperationStepSampleSpec.Message message = step.getMessages().get(i);
                ObjectNode sent = messages.addObject();
                sent.put("role", message.getRole());
                ObjectNode content = sent.putObject("content");
                content.put("type", "text");
                content.put("text", Elicitation.render(step.getName(), message.getText(),
                        "text of message " + i, parameters, null));
            }
        }
        if (step.getSystemPrompt() != null) {
            params.put("systemPrompt", Elicitation.render(step.getName(), step.getSystemPrompt(),
                    "systemPrompt", parameters, null));
        }
        if (step.getMaxTokens() != null) {
            params.put("maxTokens", step.getMaxTokens());
        }
        if (step.getTemperature() != null) {
            params.put("temperature", step.getTemperature());
        }
        if (step.getStopSequences() != null) {
            ArrayNode stops = params.putArray("stopSequences");
            step.getStopSequences().forEach(stops::add);
        }
        if (step.getModelPreferences() != null) {
            params.set("modelPreferences", JSON.valueToTree(step.getModelPreferences()));
        }
        return request;
    }

    /** The {@code roots/list} request of a {@code roots} step. */
    static ObjectNode rootsRequest() {
        ObjectNode request = JSON.createObjectNode();
        request.put("method", ROOTS_METHOD);
        request.putObject("params");
        return request;
    }

    /**
     * The output of a {@code sample} step from the caller's answer, a {@code CreateMessageResult}:
     * {@code text}, the text blocks of its content joined, then its {@code model},
     * {@code stopReason}, {@code role} and {@code content}. Nothing else of the answer is kept.
     *
     * @throws IllegalArgumentException when the answer is not a {@code CreateMessageResult}
     *         written by the model: an object with a {@code content} block (or a list of them),
     *         each with a {@code type}, a {@code model} name and, when present, the role
     *         {@code assistant}
     */
    public static ObjectNode sampleOutput(OperationStepSampleSpec step, Object answer) {
        return sampleOutput("Step '" + step.getName() + "': the answer to its sampling request ",
                answer);
    }

    private static ObjectNode sampleOutput(String what, Object answer) {
        JsonNode result = tree(answer);
        if (result == null || !result.isObject()) {
            throw new IllegalArgumentException(what + "is not a CreateMessageResult object");
        }
        JsonNode role = result.get("role");
        if (role != null && !OperationStepSampleSpec.ASSISTANT.equals(role.asString(null))) {
            throw new IllegalArgumentException(what + "must have the role assistant");
        }
        JsonNode model = result.get("model");
        if (model == null || !model.isString()) {
            throw new IllegalArgumentException(what + "names no model");
        }
        JsonNode content = result.get("content");
        if (content == null || !(content.isObject() || content.isArray())
                || (content.isArray() && content.isEmpty())) {
            throw new IllegalArgumentException(what + "has no content");
        }
        StringBuilder text = new StringBuilder();
        boolean hasText = false;
        for (JsonNode block : content.isArray() ? content : JSON.createArrayNode().add(content)) {
            if (!block.isObject() || !block.path("type").isString()) {
                throw new IllegalArgumentException(what + "has a content block without a type");
            }
            if ("text".equals(block.get("type").asString())) {
                if (!block.path("text").isString()) {
                    throw new IllegalArgumentException(what + "has a text block without text");
                }
                text.append(block.get("text").asString());
                hasText = true;
            }
        }
        ObjectNode output = JSON.createObjectNode();
        if (hasText) {
            output.put("text", text.toString());
        }
        output.put("model", model.asString());
        JsonNode stopReason = result.get("stopReason");
        if (stopReason != null && stopReason.isString()) {
            output.put("stopReason", stopReason.asString());
        }
        output.put("role", OperationStepSampleSpec.ASSISTANT);
        output.set("content", content.deepCopy());
        return output;
    }

    /**
     * The output of a {@code roots} step from the caller's answer, a {@code ListRootsResult}:
     * {@code roots}, each with its {@code uri} and, when the client gave one, its {@code name}.
     * Nothing else of the answer is kept.
     *
     * @throws IllegalArgumentException when the answer is not a {@code ListRootsResult}: an
     *         object whose {@code roots} is a list of objects, each with a {@code file://} URI
     *         and, when present, a string name
     */
    public static ObjectNode rootsOutput(OperationStepRootsSpec step, Object answer) {
        return rootsOutput("Step '" + step.getName() + "': the answer to its roots request ",
                answer);
    }

    private static ObjectNode rootsOutput(String what, Object answer) {
        JsonNode result = tree(answer);
        if (result == null || !result.isObject() || !result.path("roots").isArray()) {
            throw new IllegalArgumentException(what + "is not a ListRootsResult with roots");
        }
        ObjectNode output = JSON.createObjectNode();
        ArrayNode roots = output.putArray("roots");
        for (JsonNode root : result.get("roots")) {
            if (!root.isObject() || !root.path("uri").isString()
                    || !isFileUri(root.get("uri").asString())) {
                throw new IllegalArgumentException(what + "has a root without a file:// uri");
            }
            ObjectNode kept = roots.addObject();
            kept.put("uri", root.get("uri").asString());
            JsonNode name = root.get("name");
            if (name != null && !name.isNull()) {
                if (!name.isString()) {
                    throw new IllegalArgumentException(what + "has a root whose name is not text");
                }
                kept.put("name", name.asString());
            }
        }
        return output;
    }

    /**
     * Checks the answer {@code answer} to the input request {@code request}, asked under
     * {@code key}, before it is delivered to a journaled run: a sampling answer must be a
     * {@code CreateMessageResult} and a roots answer a {@code ListRootsResult}, as
     * {@link #sampleOutput} and {@link #rootsOutput} check when the step runs. Checked first, a
     * malformed answer is refused with the round still open, so a corrected answer can still
     * come in; delivered, it would fail the run, after the writes before the question. An
     * elicitation answer is not checked here: its step decides.
     *
     * @throws IllegalArgumentException naming the key and what is wrong with the answer
     */
    public static void checkAnswer(String key, JsonNode request, JsonNode answer) {
        if (request == null) {
            return;
        }
        String method = request.path("method").asString(ELICITATION_METHOD);
        if (SAMPLING_METHOD.equals(method)) {
            sampleOutput("Input response '" + key + "': the answer to its sampling request ",
                    answer);
        } else if (ROOTS_METHOD.equals(method)) {
            rootsOutput("Input response '" + key + "': the answer to its roots request ", answer);
        }
    }

    private static boolean isFileUri(String uri) {
        try {
            URI parsed = new URI(uri);
            return parsed.getScheme() != null
                    && "file".equals(parsed.getScheme().toLowerCase(Locale.ROOT));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static JsonNode tree(Object answer) {
        if (answer == null) {
            return null;
        }
        return answer instanceof JsonNode node ? node : JSON.valueToTree(answer);
    }
}
