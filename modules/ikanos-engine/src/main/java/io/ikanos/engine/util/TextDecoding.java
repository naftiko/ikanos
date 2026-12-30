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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;

/**
 * Decodes the bytes of a text body with the {@code charset} a consumed operation declares (#74),
 * shared by the {@code http} and {@code file} adapters so that both read the same bytes the same
 * way.
 *
 * <p>A byte-order mark wins over the declared character set: a UTF-16 mark selects UTF-16 in its
 * byte order, and a UTF-8 mark selects UTF-8. The mark itself is dropped, so the parsers never see
 * it. Without a mark, the declared character set applies, else the fallback.</p>
 */
public final class TextDecoding {

    private TextDecoding() {}

    /**
     * The character set a {@code charset} value names.
     *
     * @param name the declared name, may be {@code null}
     * @return the character set, or {@code null} when {@code name} is {@code null} or blank
     * @throws IllegalArgumentException when the name is not a character set this runtime knows
     */
    public static Charset charset(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return Charset.forName(name.trim());
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            throw new IllegalArgumentException("Unknown charset '" + name + "'", e);
        }
    }

    /**
     * Decode a text body. Bytes that the character set cannot map are replaced, as when a text
     * body is read without a declared character set.
     *
     * @param bytes    the body, may be {@code null}
     * @param declared the declared character set, or {@code null}
     * @param fallback the character set when there is neither a mark nor a declared one
     * @return the text, without a leading byte-order mark; {@code null} when {@code bytes} is
     */
    public static String decode(byte[] bytes, Charset declared, Charset fallback) {
        if (bytes == null) {
            return null;
        }
        int offset = 0;
        Charset charset = declared != null ? declared : fallback;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            charset = StandardCharsets.UTF_8;
            offset = 3;
        } else if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        } else if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        }
        return new String(bytes, offset, bytes.length - offset, charset);
    }

    /**
     * Encode text for a file or a body.
     *
     * @param text    the text
     * @param charset the character set, or {@code null} for UTF-8
     * @return the bytes
     * @throws IllegalArgumentException when a character cannot be written in {@code charset}, so
     *         that a write never silently replaces it
     */
    public static byte[] encode(String text, Charset charset) {
        Charset target = charset != null ? charset : StandardCharsets.UTF_8;
        try {
            ByteBuffer buffer = target.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(text));
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "The text has a character that " + target.name() + " cannot write", e);
        }
    }
}
