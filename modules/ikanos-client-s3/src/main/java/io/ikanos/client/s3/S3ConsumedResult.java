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
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.restlet.data.MediaType;
import org.restlet.representation.ByteArrayRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.util.Converter;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Result of one S3 call.
 *
 * <p>A {@code get} holds the object's bytes, read whole with the size cap, and converts them on
 * demand by the operation's {@code outputRawFormat}, as a consumed HTTP answer is converted. Every
 * other action holds the JSON document the invocation built, returned from {@link #document()}
 * directly. A failure carries the HTTP-equivalent status mapped at the source
 * ({@link S3Failures}), a generic reason and no body.</p>
 */
final class S3ConsumedResult implements ConsumedResult {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private final ConsumedOperationView operation;
    private final int status;
    private final String reason;
    private final Throwable cause;
    private final String stepOutcome;
    private final JsonNode nativeDocument;
    private final byte[] object;
    private final String objectType;
    private final Map<String, String> headers;
    private String text;
    private JsonNode converted;

    private S3ConsumedResult(ConsumedOperationView operation, int status, String reason,
            Throwable cause, String stepOutcome, JsonNode nativeDocument, byte[] object,
            String objectType, Map<String, String> headers) {
        this.operation = operation;
        this.status = status;
        this.reason = reason;
        this.cause = cause;
        this.stepOutcome = stepOutcome;
        this.nativeDocument = nativeDocument;
        this.object = object;
        this.objectType = objectType;
        TreeMap<String, String> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers != null) {
            byName.putAll(headers);
        }
        this.headers = byName;
    }

    /** A JSON answer, for every action but {@code get}. */
    static S3ConsumedResult document(ConsumedOperationView operation, JsonNode document,
            Map<String, String> headers) {
        return new S3ConsumedResult(operation, 200, "OK", null, null, document, null, null,
                headers);
    }

    /** The content of an object read by a {@code get}. */
    static S3ConsumedResult object(ConsumedOperationView operation, byte[] bytes,
            String contentType, Map<String, String> headers) {
        return new S3ConsumedResult(operation, 200, "OK", null, null, null, bytes, contentType,
                headers);
    }

    /**
     * A failed call.
     *
     * @param cause what the adapter hands on to telemetry: never the service's message
     * @param stepOutcome the step outcome when the status does not tell it, or {@code null}
     */
    static S3ConsumedResult failure(ConsumedOperationView operation, int status, String reason,
            Throwable cause, String stepOutcome) {
        return new S3ConsumedResult(operation, status, reason, cause, stepOutcome, null, null,
                null, null);
    }

    @Override
    public Outcome outcome() {
        return Outcome.fromHttpStatus(status);
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public String reason() {
        return reason;
    }

    @Override
    public Throwable failureCause() {
        return cause;
    }

    @Override
    public String stepOutcome() {
        return stepOutcome;
    }

    @Override
    public boolean hasBody() {
        return nativeDocument != null || (object != null && object.length > 0);
    }

    @Override
    public String mediaType() {
        if (nativeDocument != null) {
            return "application/json";
        }
        if (object == null) {
            return null;
        }
        String declared = operation.outputMediaType();
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        if (objectType != null && !objectType.isBlank()) {
            return objectType;
        }
        return operation.isBinary() ? "application/octet-stream" : null;
    }

    @Override
    public String text() throws IOException {
        if (text == null) {
            if (nativeDocument != null) {
                text = JSON.writeValueAsString(nativeDocument);
            } else if (object != null) {
                text = new String(object, charset());
            }
        }
        return text;
    }

    @Override
    public JsonNode document() throws IOException {
        if (nativeDocument != null) {
            return nativeDocument;
        }
        if (object == null || object.length == 0 || operation.isBinary()) {
            return null;
        }
        if (converted == null) {
            ByteArrayRepresentation entity = new ByteArrayRepresentation(object, mediaTypeOf());
            entity.setCharacterSet(org.restlet.data.CharacterSet.valueOf(charset().name()));
            converted = Converter.convertToJson(operation.outputRawFormat(),
                    operation.outputSchema(), entity);
        }
        return converted;
    }

    @Override
    public boolean nativeDocument() {
        return nativeDocument != null;
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        byte[] body = object != null ? object
                : nativeDocument != null ? text().getBytes(StandardCharsets.UTF_8) : null;
        if (body == null) {
            return null;
        }
        if (body.length > maxBytes) {
            throw new BinarySizeExceededException(body.length, maxBytes);
        }
        return body;
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    @Override
    public String header(String name) {
        return name != null ? headers.get(name) : null;
    }

    /** The object's media type, or {@code null} when it has none or one Restlet cannot read. */
    MediaType mediaTypeOf() {
        if (objectType == null || objectType.isBlank()) {
            return null;
        }
        try {
            return MediaType.valueOf(objectType);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The charset of the object's media type, UTF-8 when it names none or an unknown one. */
    Charset charset() {
        if (objectType != null) {
            for (String part : objectType.split(";")) {
                String[] pair = part.trim().split("=", 2);
                if (pair.length == 2 && "charset".equals(pair[0].trim().toLowerCase(Locale.ROOT))) {
                    try {
                        return Charset.forName(pair[1].trim().replace("\"", ""));
                    } catch (IllegalArgumentException e) {
                        return StandardCharsets.UTF_8;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }
}
