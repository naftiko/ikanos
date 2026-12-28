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
package io.ikanos.client.s3;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.restlet.representation.ByteArrayRepresentation;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.JsonBodyMarkers;

/**
 * Renders the {@code body} of a {@code put} into the bytes and media type of the object, with the
 * helpers of a consumed HTTP request body: {@code json} (a template whose substituted values are
 * JSON-encoded, or inline data), {@code text} and {@code xml} (a template), {@code binary} (the
 * decoded bytes of a base64 value) and a raw string (a template, sent as UTF-8 text). A
 * placeholder of a string template must have a value. No message quotes a value.
 */
final class S3Bodies {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The body types a {@code put} accepts. */
    static final Set<String> TYPES = Set.of("json", "text", "xml", "binary");

    /** The bytes of an object and their media type. */
    record Body(byte[] bytes, String mediaType) {
    }

    private S3Bodies() {
    }

    /**
     * @return why a declared body cannot be written, or {@code null} when it can
     */
    static String check(Object spec) {
        if (spec instanceof String) {
            return null;
        }
        if (!(spec instanceof Map<?, ?> map)) {
            return "is neither a string nor a body object";
        }
        Object type = map.get("type");
        if (type == null || !TYPES.contains(String.valueOf(type).toLowerCase(Locale.ROOT))) {
            return "has type '" + type + "': use json, text, xml or binary";
        }
        Object data = map.get("data");
        if (data == null) {
            return "has no data";
        }
        if (!"json".equalsIgnoreCase(String.valueOf(type)) && !(data instanceof String)) {
            return "needs a string template in data";
        }
        if (!(data instanceof String)) {
            // As on an HTTP body: a misused $onlyIf, $first or $keep fails the load, not a call
            List<String> markers = JsonBodyMarkers.findErrors(data);
            if (!markers.isEmpty()) {
                return "misuses a body marker: " + String.join("; ", markers);
            }
        }
        return null;
    }

    /**
     * @param where the operation, for messages
     * @param spec the declared body, already checked with {@link #check}
     * @param parameters the call parameters
     * @return the rendered body
     * @throws IllegalArgumentException when a placeholder has no value, the JSON does not parse
     *         or the base64 does not decode
     */
    static Body render(String where, Object spec, Map<String, Object> parameters) {
        if (spec instanceof String template) {
            return new Body(text(where, template, parameters).getBytes(StandardCharsets.UTF_8),
                    "text/plain; charset=UTF-8");
        }
        Map<?, ?> map = (Map<?, ?>) spec;
        String type = String.valueOf(map.get("type")).toLowerCase(Locale.ROOT);
        Object data = map.get("data");
        switch (type) {
            case "binary" -> {
                ByteArrayRepresentation entity =
                        HttpClientAdapter.binaryEntity(map, parameters, where);
                byte[] bytes;
                try {
                    bytes = entity.getStream().readAllBytes();
                } catch (IOException e) {
                    // A byte array in memory does not fail to read
                    throw new IllegalStateException(e);
                }
                return new Body(bytes, entity.getMediaType().toString());
            }
            case "text" -> {
                return new Body(text(where, (String) data, parameters)
                        .getBytes(StandardCharsets.UTF_8), "text/plain; charset=UTF-8");
            }
            case "xml" -> {
                return new Body(text(where, (String) data, parameters)
                        .getBytes(StandardCharsets.UTF_8), "application/xml; charset=UTF-8");
            }
            default -> {
                return new Body(json(where, data, parameters), "application/json");
            }
        }
    }

    private static byte[] json(String where, Object data, Map<String, Object> parameters) {
        JsonNode tree;
        if (data instanceof String template) {
            requireValues(where, template, parameters);
            try {
                tree = JSON.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        // A placeholder in a member name must not repeat another member
                        .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .readValue(Resolver.resolveJsonTemplate(template, parameters));
            } catch (JacksonException e) {
                throw new IllegalArgumentException("The json body of " + where
                        + " is not valid JSON, or repeats a member");
            }
        } else {
            tree = Resolver.resolveJsonData(data, parameters);
        }
        return JSON.writeValueAsBytes(tree);
    }

    private static String text(String where, String template, Map<String, Object> parameters) {
        requireValues(where, template, parameters);
        String text = Resolver.resolveMustacheTemplate(template, parameters);
        return text != null ? text : "";
    }

    private static void requireValues(String where, String template,
            Map<String, Object> parameters) {
        List<String> missing = Resolver.missingVariables(template, parameters);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Unresolved template parameters in the body of "
                    + where + ": " + missing);
        }
    }
}
