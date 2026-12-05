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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.util.StdConverter;

/**
 * A {@code sample} step: asks the caller of the current invocation for a completion from its
 * language model, and continues with the answer as the step's output: {@code text}, the text of
 * the completion, then {@code model}, {@code stopReason}, {@code role} and {@code content} as the
 * client returned them.
 *
 * <p>Over MCP it becomes a {@code sampling/createMessage} input request, sent only to a client
 * that declares the {@code sampling} capability; otherwise the request is answered with
 * {@code -32021}. Each message's {@code text} and the {@code systemPrompt} are Mustache
 * templates, rendered when the request is asked against the inputs and the outputs of the steps
 * that ran before it, as an {@code elicit} step's message is.</p>
 */
@JsonDeserialize(converter = OperationStepSampleSpec.ShapeCheck.class)
public class OperationStepSampleSpec extends OperationStepSpec
        implements OperationStepInputRequestSpec {

    /** The role of a message the user wrote. */
    public static final String USER = "user";

    /** The role of a message the model wrote. */
    public static final String ASSISTANT = "assistant";

    private volatile String requestKey;
    private volatile List<Message> messages;
    private volatile String systemPrompt;
    private volatile Integer maxTokens;
    private volatile Double temperature;
    private volatile List<String> stopSequences;
    private volatile Map<String, Object> modelPreferences;

    /** One message of the conversation sent to the client's model. */
    public static class Message {

        private volatile String role;
        private volatile String text;

        public Message() {
        }

        public Message(String role, String text) {
            this.role = role;
            this.text = text;
        }

        /** {@code user} or {@code assistant}. */
        public String getRole() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        /** The text of the message, a Mustache template. */
        public String getText() {
            return text;
        }

        public void setText(String text) {
            this.text = text;
        }
    }

    public OperationStepSampleSpec() {
        this(null, null, null);
    }

    public OperationStepSampleSpec(String name, List<Message> messages, Integer maxTokens) {
        super("sample", name);
        this.messages = messages != null ? new ArrayList<>(messages) : null;
        this.maxTokens = maxTokens;
    }

    @Override
    public String getRequestKey() {
        return requestKey;
    }

    public void setRequestKey(String requestKey) {
        this.requestKey = requestKey;
    }

    /** The conversation sent to the model, in order; at least one message. */
    public List<Message> getMessages() {
        return messages;
    }

    public void setMessages(List<Message> messages) {
        this.messages = messages != null ? new ArrayList<>(messages) : null;
    }

    /** The system prompt the server asks for, a Mustache template; the client may change it. */
    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    /** The most tokens the model may generate. */
    public Integer getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(Integer maxTokens) {
        this.maxTokens = maxTokens;
    }

    /** The sampling temperature the server asks for, or {@code null}. */
    public Double getTemperature() {
        return temperature;
    }

    public void setTemperature(Double temperature) {
        this.temperature = temperature;
    }

    /** Sequences that stop the generation, or {@code null}. */
    public List<String> getStopSequences() {
        return stopSequences;
    }

    public void setStopSequences(List<String> stopSequences) {
        this.stopSequences = stopSequences != null ? new ArrayList<>(stopSequences) : null;
    }

    /**
     * The server's model preferences, sent as written: {@code hints} (a list of
     * {@code {name}}), {@code costPriority}, {@code speedPriority} and
     * {@code intelligencePriority} (each between 0 and 1). The client decides the model.
     */
    public Map<String, Object> getModelPreferences() {
        return modelPreferences;
    }

    public void setModelPreferences(Map<String, Object> modelPreferences) {
        this.modelPreferences = modelPreferences != null
                ? new LinkedHashMap<>(modelPreferences) : null;
    }

    /**
     * What is wrong with the step, as the schema states it: at least one message, each with a
     * role among {@code user} and {@code assistant} and a text, and a positive
     * {@code maxTokens}.
     *
     * @return the problems, empty when there are none
     */
    static List<String> shapeErrors(List<Message> messages, Integer maxTokens) {
        List<String> errors = new ArrayList<>();
        if (messages == null || messages.isEmpty()) {
            errors.add("it needs at least one message");
        } else {
            for (int i = 0; i < messages.size(); i++) {
                Message message = messages.get(i);
                if (message == null) {
                    errors.add("message " + i + " is empty");
                    continue;
                }
                if (!USER.equals(message.getRole()) && !ASSISTANT.equals(message.getRole())) {
                    errors.add("message " + i + " needs the role user or assistant");
                }
                if (message.getText() == null) {
                    errors.add("message " + i + " needs a text");
                }
            }
        }
        if (maxTokens == null || maxTokens < 1) {
            errors.add("it needs a positive maxTokens");
        }
        return errors;
    }

    /** Refuses at load a step without the shape the schema requires. */
    static final class ShapeCheck
            extends StdConverter<OperationStepSampleSpec, OperationStepSampleSpec> {
        @Override
        public OperationStepSampleSpec convert(OperationStepSampleSpec step) {
            List<String> errors = shapeErrors(step.messages, step.maxTokens);
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException("The sample step '" + step.getName()
                        + "' is invalid: " + String.join(", ", errors));
            }
            return step;
        }
    }
}
