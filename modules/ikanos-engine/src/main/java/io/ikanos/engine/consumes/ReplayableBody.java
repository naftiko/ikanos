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
package io.ikanos.engine.consumes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.restlet.data.MediaType;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StreamRepresentation;

/**
 * The body of a Restlet request that may be sent more than once: after a {@code 401} with a new
 * token (#1218), or by the adapter's {@code resiliency.retry} (#384). It is copied before the first
 * send, since the client releases what it sent and an in-memory byte array can be read only once.
 */
public final class ReplayableBody {

    private final Representation original;
    private final byte[] bytes;

    private ReplayableBody(Representation original, byte[] bytes) {
        this.original = original;
        this.bytes = bytes;
    }

    /**
     * @param entity the request's body, or {@code null}; read by this call when it has content
     * @return the body to send, or {@code null} when it can be sent only once: a stream from the
     *         caller, as forward mode sends it, or a body that cannot be read
     */
    public static ReplayableBody of(Representation entity) {
        if (!canRead(entity)) {
            return null;
        }
        if (entity == null) {
            return new ReplayableBody(null, null);
        }
        if (!entity.isAvailable() || entity.getSize() == 0) {
            return new ReplayableBody(entity, new byte[0]);
        }
        try (InputStream in = entity.getStream()) {
            return in == null ? null : new ReplayableBody(entity, in.readAllBytes());
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Whether {@code entity} can be read again: there is none, it is empty, or it is not
     * transient. A byte array is in memory, whatever it says: only a caller's stream is refused.
     */
    public static boolean canRead(Representation entity) {
        return entity == null || !entity.isAvailable() || entity.getSize() == 0
                || !entity.isTransient() || entity instanceof ByteArrayRepresentation;
    }

    /** @return whether there is anything to send */
    public boolean hasContent() {
        return bytes != null && bytes.length > 0;
    }

    /**
     * The body for one send, as repeatable within it as the original is: the client reads a body
     * that is not transient twice, to sign its payload ({@code awsSigV4}) and to follow a
     * {@code 307} or {@code 308}, and refuses to do either with a transient one.
     *
     * @return a new body with the same bytes and metadata, or {@code null} when the request has none
     */
    public Representation next() {
        if (original == null) {
            return null;
        }
        return original.isTransient() ? nextTransient()
                : describe(new Repeatable(bytes, original.getMediaType()));
    }

    /**
     * As {@link #next()}, always transient: what an {@code oauth2} adapter sends, which has never
     * followed a {@code 307} or {@code 308} of a call with a body.
     */
    public Representation nextTransient() {
        return original == null ? null
                : describe(new ByteArrayRepresentation(bytes, original.getMediaType()));
    }

    /** Copies the metadata, with the size, so it is sent with {@code Content-Length}. */
    private Representation describe(Representation copy) {
        copy.setSize(bytes.length);
        copy.setCharacterSet(original.getCharacterSet());
        copy.setLanguages(original.getLanguages());
        copy.setEncodings(original.getEncodings());
        copy.setDisposition(original.getDisposition());
        return copy;
    }

    /** Bytes that can be read any number of times, unlike {@link ByteArrayRepresentation}'s. */
    private static final class Repeatable extends StreamRepresentation {

        private final byte[] bytes;

        Repeatable(byte[] bytes, MediaType mediaType) {
            super(mediaType);
            this.bytes = bytes;
        }

        @Override
        public InputStream getStream() {
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public void write(OutputStream out) throws IOException {
            out.write(bytes);
        }
    }
}
