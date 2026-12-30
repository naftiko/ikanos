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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The shared text decoding of the {@code charset} option (#74). */
class TextDecodingTest {

    private static final Charset LATIN_1 = StandardCharsets.ISO_8859_1;

    @Test
    void decodeShouldReadLatin1TextWithTheDeclaredCharset() {
        byte[] bytes = "Caf\u00e9;cr\u00e8me".getBytes(LATIN_1);

        assertEquals("Caf\u00e9;cr\u00e8me", TextDecoding.decode(bytes, LATIN_1,
                StandardCharsets.UTF_8));
    }

    @Test
    void decodeShouldSelectUtf16WhenTheBodyStartsWithAUtf16ByteOrderMark() {
        byte[] text = "sku,name".getBytes(StandardCharsets.UTF_16LE);
        byte[] bytes = new byte[text.length + 2];
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xFE;
        System.arraycopy(text, 0, bytes, 2, text.length);

        assertEquals("sku,name", TextDecoding.decode(bytes, LATIN_1, StandardCharsets.UTF_8));
    }

    @Test
    void decodeShouldDropAUtf8ByteOrderMark() {
        byte[] bytes = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'i', 'd'};

        assertEquals("id", TextDecoding.decode(bytes, null, StandardCharsets.UTF_8));
    }

    @Test
    void decodeShouldUseTheFallbackWhenNoCharsetIsDeclared() {
        byte[] bytes = "\u00e9".getBytes(StandardCharsets.UTF_8);

        assertEquals("\u00e9", TextDecoding.decode(bytes, null, StandardCharsets.UTF_8));
    }

    @Test
    void charsetShouldRefuseAnUnknownName() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TextDecoding.charset("klingon-1"));

        assertEquals("Unknown charset 'klingon-1'", e.getMessage());
    }

    @Test
    void charsetShouldReturnNullWhenNoneIsDeclared() {
        assertNull(TextDecoding.charset(null));
    }

    @Test
    void encodeShouldWriteTheDeclaredCharset() {
        assertArrayEquals(new byte[] {(byte) 0xE9}, TextDecoding.encode("\u00e9", LATIN_1));
    }

    @Test
    void encodeShouldRefuseACharacterTheCharsetCannotWrite() {
        assertThrows(IllegalArgumentException.class,
                () -> TextDecoding.encode("\u20ac", StandardCharsets.US_ASCII));
    }
}
