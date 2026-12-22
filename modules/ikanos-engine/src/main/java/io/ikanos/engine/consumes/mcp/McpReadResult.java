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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link ConsumedResult} of one successful {@code resources/read} or {@code prompts/get} of a
 * consumed MCP server.
 *
 * <p>The response document a step reads ({@link #document()}):</p>
 * <ul>
 *   <li>a resource: its single content, parsed as JSON when its {@code mimeType} is JSON
 *       ({@code application/json} or a {@code +json} type), else the {@code contents} array;</li>
 *   <li>a prompt: its {@code messages} array, as the upstream sent it;</li>
 *   <li>a skill: {@code { name, version, markdown }}, from its {@code SKILL.md}.</li>
 * </ul>
 *
 * <p>An exposed resource that re-exposes a consumed one reads the upstream's {@link #contents()}
 * as they are, and its {@link #freshness()}: the upstream's {@code ttlMs}, private when its
 * {@code cacheScope} is.</p>
 */
public final class McpReadResult implements ConsumedResult {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** What was read. */
    enum Kind {
        RESOURCE, PROMPT, SKILL
    }

    private final ConsumedOperationView operation;
    private final JsonNode result;
    private final Kind kind;
    private final long receivedAt;
    /** The document of a skill, or {@code null}. */
    private final JsonNode skill;

    private McpReadResult(ConsumedOperationView operation, JsonNode result, Kind kind,
            long receivedAt, JsonNode skill) {
        this.operation = operation;
        this.result = result;
        this.kind = kind;
        this.receivedAt = receivedAt;
        this.skill = skill;
    }

    /**
     * The result of a {@code resources/read}.
     *
     * @param receivedAt when it came (epoch millis), which its freshness counts from
     */
    static McpReadResult resource(ConsumedOperationView operation, JsonNode result,
            long receivedAt) {
        return new McpReadResult(operation, result, Kind.RESOURCE, receivedAt, null);
    }

    /** The result of a {@code prompts/get}. */
    static McpReadResult prompt(ConsumedOperationView operation, JsonNode result) {
        return new McpReadResult(operation, result, Kind.PROMPT, System.currentTimeMillis(),
                null);
    }

    /**
     * The result of the {@code resources/read} of a skill's {@code SKILL.md}.
     *
     * @param document {@code { name, version, markdown }}, as {@link McpSkills#document} gives it
     */
    static McpReadResult skill(ConsumedOperationView operation, JsonNode result,
            long receivedAt, JsonNode document) {
        return new McpReadResult(operation, result, Kind.SKILL, receivedAt, document);
    }

    /** @return whether this is the result of a {@code resources/read} of a resource */
    public boolean isResource() {
        return kind == Kind.RESOURCE;
    }

    /** @return whether this is the result of a {@code prompts/get} */
    public boolean isPrompt() {
        return kind == Kind.PROMPT;
    }

    /** @return whether this is the fetch of a skill */
    public boolean isSkill() {
        return kind == Kind.SKILL;
    }

    /** @return the {@code SKILL.md} of a skill, as the upstream served it, or {@code null} */
    public String markdown() {
        return skill == null ? null : skill.path("markdown").asString(null);
    }

    /** @return the upstream's {@code contents} of a read, or its {@code messages} of a get */
    public JsonNode contents() {
        return result.path(kind == Kind.PROMPT ? "messages" : "contents");
    }

    /** @return the whole result, as the upstream sent it */
    JsonNode result() {
        return result;
    }

    @Override
    public Outcome outcome() {
        return Outcome.SUCCESS;
    }

    @Override
    public int status() {
        return 200;
    }

    @Override
    public String reason() {
        return "OK";
    }

    @Override
    public boolean hasBody() {
        return contents().isArray() && !contents().isEmpty();
    }

    /** The single content of a read, or {@code null} when it has none or several. */
    private JsonNode single() {
        JsonNode contents = contents();
        return kind == Kind.RESOURCE && contents.isArray() && contents.size() == 1
                ? contents.get(0) : null;
    }

    @Override
    public String mediaType() {
        if (skill != null) {
            return "application/json";
        }
        JsonNode single = single();
        if (single != null && single.hasNonNull("mimeType")) {
            return single.path("mimeType").asString();
        }
        return "application/json";
    }

    /** Whether a media type is JSON: {@code application/json} or a {@code +json} type. */
    static boolean isJson(String mediaType) {
        if (mediaType == null) {
            return false;
        }
        String base = mediaType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return base.equals("application/json") || base.endsWith("+json");
    }

    @Override
    public String text() throws IOException {
        if (skill != null) {
            return JSON.writeValueAsString(skill);
        }
        JsonNode single = single();
        if (single != null && single.has("text")) {
            return single.path("text").asString("");
        }
        return hasBody() ? JSON.writeValueAsString(contents()) : null;
    }

    @Override
    public JsonNode document() {
        if (skill != null) {
            return skill;
        }
        JsonNode single = single();
        if (single != null && single.has("text") && isJson(single.path("mimeType").asString(null))) {
            try {
                return JSON.readTree(single.path("text").asString(""));
            } catch (JacksonException notJson) {
                // A JSON media type over text that is not JSON: the contents as they are
            }
        }
        return contents().isMissingNode() ? JSON.createArrayNode() : contents();
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        JsonNode single = single();
        byte[] bytes;
        if (single != null && single.has("blob")) {
            try {
                bytes = Base64.getDecoder().decode(single.path("blob").asString(""));
            } catch (IllegalArgumentException e) {
                throw new IOException("The upstream's blob is not valid base64", e);
            }
        } else {
            String body = text();
            if (body == null) {
                return null;
            }
            bytes = body.getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length > maxBytes) {
            throw new BinarySizeExceededException(bytes.length, maxBytes);
        }
        return bytes;
    }

    /**
     * Fails when the {@code blob} contents of a read, decoded, come to more than {@code maxBytes}
     * together: an exposed resource that passes them through holds them to its
     * {@code maxBinarySize}, as it holds any binary answer.
     *
     * @throws BinarySizeExceededException when they do
     */
    public void requireBlobsWithin(long maxBytes) throws BinarySizeExceededException {
        if (kind != Kind.RESOURCE) {
            return;
        }
        long total = 0;
        for (JsonNode content : contents()) {
            if (content.has("blob")) {
                total += decodedSize(content.path("blob").asString(""));
            }
        }
        if (total > maxBytes) {
            throw new BinarySizeExceededException(total, maxBytes);
        }
    }

    /** The size of base64 text once decoded, without decoding it. */
    static long decodedSize(String base64) {
        int length = base64.length();
        int padding = 0;
        while (padding < 2 && length - padding > 0 && base64.charAt(length - padding - 1) == '=') {
            padding++;
        }
        return Math.max(0L, (long) length * 3 / 4 - padding);
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    /**
     * The upstream's {@code ttlMs} of a read (a skill's too), less the time since it came, and
     * private when its {@code cacheScope} is; unknown for a get, or a read without one.
     */
    @Override
    public Freshness freshness() {
        if (kind == Kind.PROMPT || !result.path("ttlMs").isNumber()) {
            return Freshness.UNKNOWN;
        }
        boolean privateOnly = "private".equals(result.path("cacheScope").asString(null));
        return new Freshness(Math.max(0L, result.path("ttlMs").asLong()), privateOnly)
                .agedBy(System.currentTimeMillis() - receivedAt);
    }
}
