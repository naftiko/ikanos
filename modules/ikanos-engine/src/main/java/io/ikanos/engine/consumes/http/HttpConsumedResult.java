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
package io.ikanos.engine.consumes.http;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Encoding;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.EmptyRepresentation;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.util.Series;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.consumes.RestletBackedResult;
import io.ikanos.engine.util.ConversionFormat;
import io.ikanos.engine.util.Converter;
import io.ikanos.engine.util.TextDecoding;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;

/**
 * {@link ConsumedResult} backed by a Restlet {@link Response} from a consumed HTTP operation.
 *
 * <p>This class holds what {@code OperationStepExecutor.HandlingContext} used to expose as public
 * fields. The text, binary and media-type behaviour is unchanged:</p>
 *
 * <ul>
 *   <li>{@link #text()} buffers the entity once. As before, a non-{@link StringRepresentation}
 *       entity is replaced by a {@link StringRepresentation} of the same text, so the REST exposer
 *       can still forward it after it has been read.</li>
 *   <li>{@link #bytes(long)} is the bounded binary read from {@code capability-binary-content.md}
 *       (fail fast on an advertised size above the cap, enforce the cap while reading, idempotent).
 *   </li>
 *   <li>{@link #mediaType()} for a binary operation applies the §4.3.1 precedence.</li>
 * </ul>
 */
public class HttpConsumedResult implements ConsumedResult, RestletBackedResult {

    private final HttpClientOperationSpec operationSpec;
    private final ConsumedOperationView operation;
    private final Response response;
    private final long sentAt;
    private final long receivedAt;

    private String text;
    private boolean textRead;
    private JsonNode document;
    private boolean documentRead;
    private byte[] bytes;
    private boolean streamed;

    /**
     * @param operationSpec the consumed operation, or {@code null} when none is bound
     * @param response      the Restlet response, filled by the HTTP client
     */
    public HttpConsumedResult(HttpClientOperationSpec operationSpec, Response response) {
        this(operationSpec, response, System.currentTimeMillis(), System.currentTimeMillis());
    }

    /**
     * @param operationSpec the consumed operation, or {@code null} when none is bound
     * @param response      the Restlet response, filled by the HTTP client
     * @param sentAt        when the request was sent, in epoch milliseconds
     * @param receivedAt    when the HTTP client returned the response, in epoch milliseconds
     */
    HttpConsumedResult(HttpClientOperationSpec operationSpec, Response response, long sentAt,
            long receivedAt) {
        this.sentAt = sentAt;
        this.receivedAt = receivedAt;
        this.operationSpec = operationSpec;
        this.operation = operationSpec != null
                ? ConsumedOperationView.of(operationSpec, operationSpec.getOutputMediaType(),
                        operationSpec.getMaxBinarySize(), operationSpec.getDelimited(),
                        operationSpec.getCharset())
                : ConsumedOperationView.NONE;
        this.response = response;
    }

    /** @return the consumed operation spec, or {@code null} */
    public HttpClientOperationSpec getOperationSpec() {
        return operationSpec;
    }

    /** @return the underlying Restlet response */
    public Response getResponse() {
        return response;
    }

    /** @return the Restlet request that produced this result, or {@code null} */
    public Request getRequest() {
        return response != null ? response.getRequest() : null;
    }

    private Representation entity() {
        return response != null ? response.getEntity() : null;
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    @Override
    public Outcome outcome() {
        return Outcome.fromHttpStatus(status());
    }

    @Override
    public int status() {
        Status status = restletStatus();
        return status != null ? status.getCode() : 0;
    }

    @Override
    public String reason() {
        Status status = restletStatus();
        return status != null ? status.getReasonPhrase() : null;
    }

    @Override
    public boolean hasBody() {
        Representation entity = entity();
        return entity != null && !(entity instanceof EmptyRepresentation);
    }

    @Override
    public String mediaType() {
        if (operation.isBinary()) {
            return resolveBinaryMediaType();
        }
        Representation entity = entity();
        return entity != null && entity.getMediaType() != null
                ? entity.getMediaType().getName()
                : null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code Content-Length} and {@code Content-Type} fall back to the size and media type of
     * the entity, where the connector may have moved them.</p>
     */
    @Override
    public String header(String name) {
        if (response == null || name == null) {
            return null;
        }
        String value = response.getHeaders().getFirstValue(name, true);
        if (value != null) {
            return value;
        }
        Representation entity = entity();
        if (entity == null) {
            return null;
        }
        if ("Content-Length".equalsIgnoreCase(name) && entity.getSize() >= 0) {
            return Long.toString(entity.getSize());
        }
        if ("Content-Type".equalsIgnoreCase(name) && entity.getMediaType() != null) {
            return entity.getMediaType().toString();
        }
        return null;
    }

    /**
     * Freshness from the upstream's {@code Cache-Control}, {@code Expires}, {@code Date} and
     * {@code Age} headers, read raw so that {@link Freshness#parse} sees exactly what the upstream
     * sent (an invalid {@code Expires} such as {@code 0} included). A non-2xx answer gets a TTL of
     * 0, whatever its headers say, so that a transient error is never reused; its {@code private}
     * still narrows the scope. As RFC 9111 4.2.3 computes the current age, {@code Age} is corrected
     * by the time from sending the request to getting the response (the HTTP client may download
     * the whole body in that time), and the freshness is then aged by the time spent since (the
     * resident time, such as reading a body the client streams), so a caller that asks after
     * reading the body gets only what is left.
     */
    @Override
    public Freshness freshness() {
        if (response == null) {
            return Freshness.UNKNOWN;
        }
        Series<Header> headers = response.getHeaders();
        Freshness upstream = Freshness.parse(headers.getValues("Cache-Control", ",", true),
                headers.getFirstValue("Expires", true), headers.getFirstValue("Date", true),
                headers.getFirstValue("Age", true), sentAt, receivedAt);
        if (!isSuccessful() || variesOnEverything(headers.getValues("Vary", ",", true))) {
            // RFC 9111 4.1: an answer with Vary: * never matches a later request, so it is never
            // reused, whatever its freshness
            return new Freshness(0L, upstream.privateOnly());
        }
        return upstream.agedBy(System.currentTimeMillis() - receivedAt);
    }

    /** Whether a {@code Vary} header lists {@code *}. */
    private static boolean variesOnEverything(String vary) {
        if (vary == null) {
            return false;
        }
        for (String field : vary.split(",")) {
            if (field.trim().equals("*")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String text() throws IOException {
        if (textRead) {
            return text;
        }
        Representation entity = entity();
        if (entity == null) {
            textRead = true;
            return null;
        }
        text = decodedText(entity);
        if (!(entity instanceof StringRepresentation)) {
            response.setEntity(new StringRepresentation(text, entity.getMediaType()));
        }
        textRead = true;
        return text;
    }

    /**
     * The text of the entity. With a declared {@code charset} (#74), its bytes are decoded with it,
     * whatever the upstream {@code Content-Type} says, a UTF-16 byte-order mark still winning;
     * otherwise as the entity's own character set gives it.
     */
    private String decodedText(Representation entity) throws IOException {
        java.nio.charset.Charset declared = TextDecoding.charset(operation.charset());
        if (declared == null) {
            return entity.getText();
        }
        try (InputStream in = entity.getStream()) {
            return in == null ? null
                    : TextDecoding.decode(in.readAllBytes(), declared, declared);
        }
    }

    /**
     * Converts the body to JSON using the operation's {@code outputRawFormat}. Protobuf and Avro
     * are read from the stream when the text has not been buffered yet, as the REST exposer did
     * before; every other format is converted from {@link #text()}.
     */
    @Override
    public JsonNode document() throws IOException {
        if (documentRead) {
            return document;
        }
        Representation entity = entity();
        if (entity == null || operation.isBinary()) {
            documentRead = true;
            return null;
        }
        String format = operation.outputRawFormat();
        String schema = operation.outputSchema();
        ConversionFormat fmt = ConversionFormat.fromDisplay(format);
        if (!textRead && (fmt == ConversionFormat.PROTOBUF || fmt == ConversionFormat.AVRO)) {
            document = Converter.convertToJson(format, schema, entity);
        } else {
            String body = text();
            document = body == null || body.isEmpty()
                    ? null
                    : Converter.convertToJson(format, schema, body, operation.delimited());
        }
        documentRead = true;
        return document;
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        if (bytes != null) {
            return bytes;
        }

        Representation entity = entity();
        if (entity == null || entity.isEmpty()) {
            return null;
        }

        // Fail fast when the upstream advertises a size beyond the cap, avoiding a read.
        long advertised = entity.getSize();
        if (advertised > 0 && advertised > maxBytes) {
            throw new BinarySizeExceededException(advertised, maxBytes);
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream(
                advertised > 0 && advertised <= maxBytes ? (int) advertised : 8192);
        byte[] chunk = new byte[8192];
        long total = 0;
        try (InputStream in = entity.getStream()) {
            int read;
            while ((read = in.read(chunk)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new BinarySizeExceededException(total, maxBytes);
                }
                buffer.write(chunk, 0, read);
            }
        }

        bytes = buffer.toByteArray();
        return bytes;
    }

    /**
     * Binary media type precedence (§4.3.1): declared {@code outputMediaType}, then a specific
     * upstream {@code Content-Type}, then the upstream type even if generic, then
     * {@code application/octet-stream}.
     *
     * @return the resolved media type; never {@code null}
     */
    String resolveBinaryMediaType() {
        String declared = operation.outputMediaType();
        if (declared != null && !declared.isBlank()) {
            return declared.trim();
        }

        Representation entity = entity();
        String upstream = entity != null && entity.getMediaType() != null
                ? entity.getMediaType().getName()
                : null;

        if (upstream != null && !upstream.isBlank()
                && !MediaType.APPLICATION_OCTET_STREAM.getName().equalsIgnoreCase(upstream)
                && !"binary/octet-stream".equalsIgnoreCase(upstream)) {
            return upstream;
        }

        if (upstream != null && !upstream.isBlank()) {
            return upstream;
        }

        return MediaType.APPLICATION_OCTET_STREAM.getName();
    }

    @Override
    public Representation restletEntity() {
        return entity();
    }

    @Override
    public Representation restletStream(long maxBytes) throws IOException {
        if (streamed || bytes != null || textRead || documentRead) {
            return null;
        }
        Representation entity = entity();
        if (entity == null || entity.isEmpty() || !entity.isAvailable()) {
            return null;
        }
        // Fail fast when the upstream advertises a size beyond the cap, before anything is sent
        long advertised = advertisedSize(entity);
        if (advertised > maxBytes) {
            // Nothing will read it: release it, so the client connection goes back to its pool
            entity.release();
            throw new BinarySizeExceededException(advertised, maxBytes);
        }
        InputStream in = entity.getStream();
        if (in == null) {
            return null;
        }
        streamed = true;
        InputRepresentation out = new InputRepresentation(new CappedInputStream(in, maxBytes),
                entity.getMediaType());
        out.setSize(advertised);
        return out;
    }

    /**
     * The size the upstream advertises for {@code entity}: the entity's, else its
     * {@code Content-Length}, which the HTTP client leaves out of the entity; unknown when the
     * body is content-encoded, since the length then counts the encoded bytes.
     */
    private long advertisedSize(Representation entity) {
        if (entity.getEncodings().stream().anyMatch(e -> !Encoding.IDENTITY.equals(e))) {
            return Representation.UNKNOWN_SIZE;
        }
        if (entity.getSize() >= 0) {
            return entity.getSize();
        }
        String length = header("Content-Length");
        if (length != null) {
            try {
                long size = Long.parseLong(length.trim());
                if (size >= 0) {
                    return size;
                }
            } catch (NumberFormatException e) {
                // Left unknown, as for a chunked body
            }
        }
        return Representation.UNKNOWN_SIZE;
    }

    /**
     * A stream that fails once more than {@code maxBytes} were read from it: an upstream that
     * sends more than it advertised, or advertises nothing, cannot get past the cap while its body
     * is streamed on. The {@code file} adapter streams a binary file through it too (#74), so a
     * file that grows while it is sent cannot get past the cap either.
     */
    public static final class CappedInputStream extends FilterInputStream {

        private final long maxBytes;
        private long total;

        /**
         * @param in       the stream to read
         * @param maxBytes the cap in bytes
         */
        public CappedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) {
                count(skipped);
            }
            return skipped;
        }

        private void count(long read) throws BinarySizeExceededException {
            total += read;
            if (total > maxBytes) {
                throw new BinarySizeExceededException(total, maxBytes);
            }
        }
    }

    @Override
    public void release() {
        if (response != null && response.getEntity() != null) {
            response.getEntity().release();
        }
    }

    @Override
    public Status restletStatus() {
        return response != null ? response.getStatus() : null;
    }

    /** Restlet keeps the connection failure on the status, e.g. a refused connection. */
    @Override
    public Throwable failureCause() {
        Status status = restletStatus();
        return status != null ? status.getThrowable() : null;
    }
}
