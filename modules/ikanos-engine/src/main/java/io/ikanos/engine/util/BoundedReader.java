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
package io.ikanos.engine.util;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import org.restlet.representation.Representation;

/**
 * A reader that fails once more than {@code maxChars} characters have been read, so an upstream
 * answer of unknown length (chunked, or a lying {@code Content-Length}) cannot be read whole into
 * memory. Shared by the consumed MCP transport, the consumed {@code oauth2} token manager and the
 * exposed {@code oauth2} token introspection.
 */
public final class BoundedReader extends FilterReader {

    /** Signals that the reader went past its cap. */
    public static final class TooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        TooLargeException(long maxChars) {
            super("Response exceeds " + maxChars + " characters");
        }
    }

    private final long maxChars;
    private long count;

    public BoundedReader(Reader in, long maxChars) {
        super(in);
        this.maxChars = maxChars;
    }

    /**
     * Reads a response entity whole, up to {@code maxChars} characters, and always releases it.
     *
     * @param entity   the entity, may be {@code null}
     * @param maxChars the most characters read
     * @return the text read, or {@code null} when there is no entity, it is longer than
     *         {@code maxChars}, or reading it fails
     */
    public static String readEntity(Representation entity, long maxChars) {
        if (entity == null) {
            return null;
        }
        try {
            if (entity.getSize() > maxChars) {
                return null;
            }
            Reader reader = entity.getReader();
            // Bounded while reading: a chunked answer has no size to check first
            return reader == null ? null : readAll(reader, maxChars);
        } catch (IOException e) {
            return null;
        } finally {
            entity.release();
        }
    }

    /**
     * Reads a response entity whole, up to {@code maxBytes} bytes, and always releases it, telling
     * a body that could not be read whole from one that is too long: an exposed {@code oauth2}
     * introspection answers {@code 503} for the first and {@code 401} for the second (#1444).
     * Unlike {@link #readEntity}, a body shorter than its {@code Content-Length} is a failure, not
     * a shorter text.
     *
     * @param entity   the entity, may be {@code null}
     * @param maxBytes the most bytes read
     * @return the text read, decoded with the entity's character set or else UTF-8, or
     *         {@code null} when there is no entity
     * @throws TooLargeException when the body is longer than {@code maxBytes}
     * @throws IOException       when it ends before its declared size, or reading it fails
     */
    public static String readEntityWhole(Representation entity, int maxBytes) throws IOException {
        if (entity == null) {
            return null;
        }
        try {
            long declared = entity.getSize();
            if (declared > maxBytes) {
                throw new TooLargeException(maxBytes);
            }
            java.io.InputStream in = entity.getStream();
            if (in == null) {
                return null;
            }
            byte[] bytes;
            try (in) {
                // One byte past the cap tells a body of exactly maxBytes from a longer one
                bytes = in.readNBytes(maxBytes + 1);
            }
            if (bytes.length > maxBytes) {
                throw new TooLargeException(maxBytes);
            }
            if (declared >= 0 && bytes.length < declared) {
                throw new IOException("Body ended after " + bytes.length + " of " + declared
                        + " bytes");
            }
            java.nio.charset.Charset charset = entity.getCharacterSet() != null
                    ? entity.getCharacterSet().toCharset()
                    : java.nio.charset.StandardCharsets.UTF_8;
            return new String(bytes, charset);
        } finally {
            entity.release();
        }
    }

    /**
     * Reads {@code reader} whole, closing it.
     *
     * @param reader   the reader to drain
     * @param maxChars the most characters read
     * @return the text read
     * @throws TooLargeException once more than {@code maxChars} characters are read
     * @throws IOException       when reading fails
     */
    public static String readAll(Reader reader, long maxChars) throws IOException {
        StringBuilder out = new StringBuilder();
        try (Reader bounded = new BoundedReader(reader, maxChars)) {
            char[] buffer = new char[8192];
            int n;
            while ((n = bounded.read(buffer)) != -1) {
                out.append(buffer, 0, n);
            }
        }
        return out.toString();
    }

    @Override
    public int read() throws IOException {
        int c = super.read();
        if (c >= 0) {
            count(1);
        }
        return c;
    }

    @Override
    public int read(char[] buffer, int offset, int length) throws IOException {
        int n = super.read(buffer, offset, length);
        if (n > 0) {
            count(n);
        }
        return n;
    }

    private void count(long n) throws TooLargeException {
        count += n;
        if (count > maxChars) {
            throw new TooLargeException(maxChars);
        }
    }
}
