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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.util.FileSignatures.Verdict;

import io.ikanos.validation.FileInputs;
class FileSignaturesTest {

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void pdfShouldMatchItsSignatureOnly() {
        assertEquals(Verdict.MATCHES, FileSignatures.check("application/pdf", ascii("%PDF-1.7")));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("application/pdf",
                ascii("<html>not a pdf</html>")));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("application/pdf", new byte[0]));
    }

    @Test
    void imagesShouldMatchTheirSignatures() {
        assertEquals(Verdict.MATCHES, FileSignatures.check("image/png",
                new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0}));
        assertEquals(Verdict.MATCHES, FileSignatures.check("image/jpeg",
                new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0}));
        assertEquals(Verdict.MATCHES, FileSignatures.check("image/gif", ascii("GIF89a...")));
        assertEquals(Verdict.MATCHES, FileSignatures.check("image/webp",
                ascii("RIFF\0\0\0\0WEBPVP8 ")));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("image/png", ascii("GIF89a")));
    }

    @Test
    void zipBasedFormatsShouldMatchTheZipSignature() {
        byte[] zip = {'P', 'K', 3, 4, 0};
        assertEquals(Verdict.MATCHES, FileSignatures.check(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", zip));
        assertEquals(Verdict.MATCHES, FileSignatures.check("application/zip", zip));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("application/zip", ascii("%PDF-")));
    }

    @Test
    void textShouldHaveNoNul() {
        assertEquals(Verdict.MATCHES, FileSignatures.check("text/csv; charset=utf-8",
                "id,name\n1,Zo\u00eb\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Verdict.MATCHES, FileSignatures.check("application/json",
                ascii("{\"a\":1}")));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("text/plain",
                new byte[] {'a', 0, 'b'}));
    }

    @Test
    void otherTypesShouldBeUnknown() {
        assertEquals(Verdict.UNKNOWN, FileSignatures.check("image/tiff", ascii("II*\0")));
        assertEquals(Verdict.UNKNOWN, FileSignatures.check("application/octet-stream",
                new byte[] {1, 2, 3}));
        assertEquals(Verdict.UNKNOWN, FileSignatures.check(null, new byte[0]));
    }

    @Test
    void textShouldBeAcceptedInAnyCharset() {
        // "cafe;5 euro" in Windows-1252, with e-acute and the euro sign: not valid UTF-8
        byte[] cp1252 = {'c', 'a', 'f', (byte) 0xE9, ';', '5', (byte) 0x80, '\n'};
        assertEquals(Verdict.MATCHES, FileSignatures.check("text/csv", cp1252));
        assertEquals(Verdict.MATCHES, FileSignatures.check("text/plain; charset=utf-16",
                new byte[] {(byte) 0xFF, (byte) 0xFE, 'a', 0}));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("text/csv", ascii("%PDF-1.7")));
        assertEquals(Verdict.MISMATCH, FileSignatures.check("text/csv",
                new byte[] {0x1F, (byte) 0x8B, 8, 0}));
    }

    @Test
    void textShouldBeCheckedOnABoundedPrefixOnly() {
        byte[] large = new byte[FileSignatures.TEXT_PREFIX + 10];
        java.util.Arrays.fill(large, (byte) 'a');
        large[FileSignatures.TEXT_PREFIX + 5] = 0;
        assertEquals(Verdict.MATCHES, FileSignatures.check("text/plain", large));
        large[FileSignatures.TEXT_PREFIX - 1] = 0;
        assertEquals(Verdict.MISMATCH, FileSignatures.check("text/plain", large));
    }

    @Test
    void checkAcceptedShouldRefuseBytesOfAnotherTypeWhateverTheClientDeclared() {
        // accept lists an extension only: the declared type is the client's own label
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(java.util.List.of(".pdf"),
                "application/octet-stream", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n',
                    0x1A, '\n'}));
        assertEquals(Verdict.MATCHES, FileSignatures.checkAccepted(java.util.List.of(".pdf"),
                "application/octet-stream", ascii("%PDF-1.7")));
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(
                java.util.List.of("application/pdf"), "application/pdf", ascii("hello")));
    }

    @Test
    void checkAcceptedShouldFallBackToTheDeclaredTypeForARange() {
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(java.util.List.of("image/*"),
                "image/png", ascii("hello")));
        assertEquals(Verdict.UNKNOWN, FileSignatures.checkAccepted(java.util.List.of("image/*"),
                "image/tiff", ascii("II*\0")));
    }

    @Test
    void checkAcceptedShouldRefuseRecognizedBytesThatARangeDoesNotAllowWhateverTheLabel() {
        // A PDF labelled with an image type this class does not recognize: the label is not
        // enough under a range, as the bytes are of a recognized type that image/* excludes
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(java.util.List.of("image/*"),
                "image/heic", ascii("%PDF-1.7")));
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(java.util.List.of("image/*"),
                "application/pdf", ascii("%PDF-1.7")));
        // A recognized type the range covers, or another entry allows, still passes
        assertEquals(Verdict.UNKNOWN, FileSignatures.checkAccepted(java.util.List.of("image/*"),
                "image/heic", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}));
        assertEquals(Verdict.MATCHES, FileSignatures.checkAccepted(
                java.util.List.of("image/*", "application/pdf"), "image/heic", ascii("%PDF-1.7")));
        assertEquals(Verdict.UNKNOWN, FileSignatures.checkAccepted(
                java.util.List.of("application/*"), "application/octet-stream",
                new byte[] {'P', 'K', 0x03, 0x04}));
    }

    @Test
    void checkAcceptedShouldLetAnyRecognizedTypeThroughTheFullRange() {
        // */* allows any file, as FileInputs.accepts says: only the declared type is checked
        assertEquals(Verdict.MATCHES, FileSignatures.checkAccepted(java.util.List.of("*/*"),
                "application/pdf", ascii("%PDF-1.7")));
        assertEquals(Verdict.MATCHES, FileSignatures.checkAccepted(java.util.List.of("*/*"),
                "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}));
        assertEquals(Verdict.UNKNOWN, FileSignatures.checkAccepted(java.util.List.of("*/*"),
                "application/octet-stream", new byte[] {'P', 'K', 0x03, 0x04}));
        // The declared type is still held to the bytes
        assertEquals(Verdict.MISMATCH, FileSignatures.checkAccepted(java.util.List.of("*/*"),
                "image/png", ascii("%PDF-1.7")));
    }

    @Test
    void checkAcceptedShouldNotRefuseWhenAnEntryIsNotRecognized() {
        assertEquals(Verdict.UNKNOWN, FileSignatures.checkAccepted(
                java.util.List.of(".pdf", ".xyz123"), "application/octet-stream",
                ascii("anything")));
    }
}
