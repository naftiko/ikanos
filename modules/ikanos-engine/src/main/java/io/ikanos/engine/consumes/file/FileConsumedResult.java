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
package io.ikanos.engine.consumes.file;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.consumes.RestletBackedResult;
import io.ikanos.engine.consumes.http.HttpConsumedResult.CappedInputStream;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Result of one file operation (#74), shaped like the result of an HTTP {@code GET} of the same
 * file, so that exposers and steps read both alike.
 *
 * <ul>
 *   <li>A parsed format holds the decoded text, returned by {@link #text()} as an HTTP body is,
 *       and the JSON document the shared converter made of it.</li>
 *   <li>{@code protobuf} and {@code avro} hold the raw bytes and the document; their
 *       {@link #text()} is the document as JSON, since their bytes are not text.</li>
 *   <li>{@code binary} holds only the file: {@link #bytes(long)} reads it under the cap, and
 *       {@link #restletStream(long)} streams it to a REST answer, never buffered.</li>
 * </ul>
 *
 * <p>A failure carries an HTTP-equivalent status mapped at the source (404 for a missing file,
 * 502 for content the adapter cannot use, 413 for a write over {@code maxSize}), a reason that
 * never names the absolute path, and no body.</p>
 */
final class FileConsumedResult implements ConsumedResult, RestletBackedResult {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private final ConsumedOperationView operation;
    private final int status;
    private final String reason;
    private final Throwable cause;
    private final String mediaType;
    private final String text;
    private final JsonNode document;
    private final byte[] raw;
    private final Path binary;
    private String documentText;
    private boolean streamed;

    private FileConsumedResult(ConsumedOperationView operation, int status, String reason,
            Throwable cause, String mediaType, String text, JsonNode document, byte[] raw,
            Path binary) {
        this.operation = operation;
        this.status = status;
        this.reason = reason;
        this.cause = cause;
        this.mediaType = mediaType;
        this.text = text;
        this.document = document;
        this.raw = raw;
        this.binary = binary;
    }

    /** A parsed text file: its text and its document. */
    static FileConsumedResult parsed(ConsumedOperationView operation, String mediaType,
            String text, JsonNode document) {
        return new FileConsumedResult(operation, 200, "OK", null, mediaType, text, document,
                null, null);
    }

    /** A protobuf or avro file: its bytes and its document. */
    static FileConsumedResult decoded(ConsumedOperationView operation, String mediaType,
            byte[] raw, JsonNode document) {
        return new FileConsumedResult(operation, 200, "OK", null, mediaType, null, document, raw,
                null);
    }

    /** A JSON document the adapter built, such as a listing or the outcome of a write. */
    static FileConsumedResult document(ConsumedOperationView operation, JsonNode document) {
        return new FileConsumedResult(operation, 200, "OK", null, "application/json", null,
                document, null, null);
    }

    /** A binary file, read or streamed only when an exposer asks for it. */
    static FileConsumedResult binary(ConsumedOperationView operation, String mediaType,
            Path file) {
        return new FileConsumedResult(operation, 200, "OK", null, mediaType, null, null, null,
                file);
    }

    /** A failure, with its HTTP-equivalent status. */
    static FileConsumedResult failure(ConsumedOperationView operation, int status, String reason,
            Throwable cause) {
        return new FileConsumedResult(operation, status, reason, cause, null, null, null, null,
                null);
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

    /** A file being written that never settled (503) gave no answer: {@code unreachable}. */
    @Override
    public String stepOutcome() {
        return status == 503 ? "unreachable" : null;
    }

    @Override
    public boolean hasBody() {
        return text != null || document != null || raw != null || binary != null;
    }

    @Override
    public String mediaType() {
        return mediaType;
    }

    @Override
    public String text() throws IOException {
        if (text != null || document == null) {
            return text;
        }
        if (documentText == null) {
            documentText = JSON.writeValueAsString(document);
        }
        return documentText;
    }

    @Override
    public JsonNode document() {
        return document;
    }

    /** @return the decoded text of a text file, as read, or {@code null} (for the cache) */
    String parsedText() {
        return text;
    }

    /** @return the bytes of a Protobuf or Avro file, or {@code null} (for the cache) */
    byte[] raw() {
        return raw;
    }

    /** The document is built here, from the file, not converted back from text. */
    @Override
    public boolean nativeDocument() {
        return text == null && document != null;
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        byte[] bytes;
        if (binary != null) {
            long size = sizeOf(binary);
            if (size > maxBytes) {
                throw new BinarySizeExceededException(size, maxBytes);
            }
            try (InputStream in = new CappedInputStream(Files.newInputStream(binary), maxBytes)) {
                return in.readAllBytes();
            }
        }
        if (raw != null) {
            bytes = raw;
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

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    @Override
    public Status restletStatus() {
        return Status.valueOf(status);
    }

    /**
     * The body an unmapped REST answer forwards: the text as read (decoded), or the bytes of a
     * protobuf or avro file, with the media type of the file.
     */
    @Override
    public Representation restletEntity() {
        MediaType type = mediaType != null ? MediaType.valueOf(mediaType) : null;
        if (raw != null) {
            return new ByteArrayRepresentation(raw, type, raw.length);
        }
        try {
            String body = text();
            return body == null ? null : new StringRepresentation(body, type);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read the file content", e);
        }
    }

    /** A binary file streamed from disk under the cap, once. */
    @Override
    public Representation restletStream(long maxBytes) throws IOException {
        if (binary == null || streamed) {
            return null;
        }
        long size = sizeOf(binary);
        if (size > maxBytes) {
            throw new BinarySizeExceededException(size, maxBytes);
        }
        streamed = true;
        InputRepresentation out = new InputRepresentation(
                new CappedInputStream(Files.newInputStream(binary), maxBytes),
                mediaType != null ? MediaType.valueOf(mediaType) : null);
        out.setSize(size);
        return out;
    }

    private static long sizeOf(Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (NoSuchFileException e) {
            throw new IOException("The file is no longer there", e);
        }
    }
}
