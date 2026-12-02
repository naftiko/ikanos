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

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.restlet.data.MediaType;
import org.restlet.service.MetadataService;

/**
 * Whether a file's bytes look like its declared media type, from their first bytes (experimental,
 * files extension). Only a few common types are recognized: PDF, PNG, JPEG, GIF, WebP, ZIP and
 * the formats built on it (OOXML, ODF, EPUB, JAR), gzip, and text ({@code text/*}, JSON, XML,
 * YAML, CSV). Text is checked leniently, in any charset: its first {@value #TEXT_PREFIX} bytes
 * must hold no NUL and not start as one of the binary formats above. Any other type is
 * {@link Verdict#UNKNOWN}: its bytes are not checked. Only a bounded prefix is ever read.
 */
public final class FileSignatures {

    /** What the bytes say about the declared type. */
    public enum Verdict {
        /** The bytes start as the type's format does. */
        MATCHES,
        /** The bytes do not start as the type's format does. */
        MISMATCH,
        /** The type is not one this class recognizes. */
        UNKNOWN
    }

    private static final byte[] PDF = ascii("%PDF-");
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] GIF87 = ascii("GIF87a");
    private static final byte[] GIF89 = ascii("GIF89a");
    private static final byte[] RIFF = ascii("RIFF");
    private static final byte[] WEBP = ascii("WEBP");
    private static final byte[] ZIP = {'P', 'K', 0x03, 0x04};
    private static final byte[] EMPTY_ZIP = {'P', 'K', 0x05, 0x06};
    private static final byte[] GZIP = {0x1F, (byte) 0x8B};

    /** How many leading bytes the text check reads. */
    static final int TEXT_PREFIX = 8192;

    private static final MetadataService METADATA = new MetadataService();

    private FileSignatures() {
    }

    /**
     * Checks {@code bytes} against what an input's {@code accept} allows, not against the type the
     * client declared: a client may label a file as it likes, and an {@code accept} entry may be
     * a dot-prefixed extension, whose media type comes from Restlet's {@link MetadataService}.
     * The bytes must fit one media type of the entries (exact ones, and extensions mapped to
     * their type). A range such as {@code image/*}, or an entry whose type is not recognized,
     * leaves the declared type as the only thing to check.
     *
     * @return {@link Verdict#MATCHES} when the bytes fit one entry, {@link Verdict#MISMATCH} when
     *         every entry is recognized and refuses them, otherwise what the declared type says
     */
    public static Verdict checkAccepted(List<String> accept, String declaredType, byte[] bytes) {
        Set<String> candidates = new LinkedHashSet<>();
        boolean open = false;
        for (String entry : accept) {
            String pattern = entry.trim().toLowerCase(Locale.ROOT);
            if (pattern.startsWith(".")) {
                MediaType mapped = METADATA.getMediaType(pattern.substring(1));
                if (mapped != null) {
                    candidates.add(essence(mapped.getName()));
                } else {
                    open = true;
                }
            } else if (pattern.endsWith("/*")) {
                open = true;
            } else {
                candidates.add(essence(pattern));
            }
        }
        boolean mismatch = false;
        for (String candidate : candidates) {
            Verdict verdict = check(candidate, bytes);
            if (verdict == Verdict.MATCHES) {
                return Verdict.MATCHES;
            }
            if (verdict == Verdict.UNKNOWN) {
                open = true;
            } else {
                mismatch = true;
            }
        }
        if (mismatch && !open) {
            return Verdict.MISMATCH;
        }
        // A range, or an entry whose type is not recognized, leaves the declared type to check,
        // but bytes of a recognized type that no entry allows are refused whatever the label says
        String detected = detect(bytes);
        if (detected != null && !fitsAny(accept, detected)) {
            return Verdict.MISMATCH;
        }
        return declaredType != null && !declaredType.isBlank() ? check(declaredType, bytes)
                : Verdict.UNKNOWN;
    }

    /** Checks {@code bytes} against the declared {@code mediaType}. */
    public static Verdict check(String mediaType, byte[] bytes) {
        String type = essence(mediaType);
        switch (type) {
            case "application/pdf":
                return verdict(startsWith(bytes, 0, PDF));
            case "image/png":
                return verdict(startsWith(bytes, 0, PNG));
            case "image/jpeg":
                return verdict(startsWith(bytes, 0, JPEG));
            case "image/gif":
                return verdict(startsWith(bytes, 0, GIF87) || startsWith(bytes, 0, GIF89));
            case "image/webp":
                return verdict(startsWith(bytes, 0, RIFF) && startsWith(bytes, 8, WEBP));
            case "application/gzip", "application/x-gzip":
                return verdict(startsWith(bytes, 0, GZIP));
            case "application/json", "application/xml", "application/yaml",
                    "application/x-yaml", "application/x-ndjson":
                return verdict(isText(bytes));
            default:
                break;
        }
        if (type.startsWith("text/") || type.endsWith("+json") || type.endsWith("+xml")) {
            return verdict(isText(bytes));
        }
        if (isZipBased(type)) {
            return verdict(startsWith(bytes, 0, ZIP) || startsWith(bytes, 0, EMPTY_ZIP));
        }
        return Verdict.UNKNOWN;
    }

    /** The media type of bytes that start with a signature this class recognizes, or null. */
    private static String detect(byte[] bytes) {
        if (startsWith(bytes, 0, PDF)) {
            return "application/pdf";
        } else if (startsWith(bytes, 0, PNG)) {
            return "image/png";
        } else if (startsWith(bytes, 0, JPEG)) {
            return "image/jpeg";
        } else if (startsWith(bytes, 0, GIF87) || startsWith(bytes, 0, GIF89)) {
            return "image/gif";
        } else if (startsWith(bytes, 0, RIFF) && startsWith(bytes, 8, WEBP)) {
            return "image/webp";
        } else if (startsWith(bytes, 0, GZIP)) {
            return "application/gzip";
        } else if (startsWith(bytes, 0, ZIP) || startsWith(bytes, 0, EMPTY_ZIP)) {
            return "application/zip";
        }
        return null;
    }

    /**
     * Whether an entry of {@code accept} allows a file of the {@code detected} type: the type
     * itself, a range that covers it (the full range covers any type), an extension that maps to it, or, for a ZIP container, any
     * ZIP-based type. An extension this class cannot map allows it, as nothing can be said.
     */
    private static boolean fitsAny(List<String> accept, String detected) {
        boolean zip = "application/zip".equals(detected);
        for (String entry : accept) {
            String pattern = entry.trim().toLowerCase(Locale.ROOT);
            if (pattern.startsWith(".")) {
                MediaType mapped = METADATA.getMediaType(pattern.substring(1));
                if (mapped == null) {
                    return true;
                }
                pattern = essence(mapped.getName());
            }
            if ("*/*".equals(pattern)) {
                return true;
            } else if (pattern.endsWith("/*")) {
                if (detected.startsWith(pattern.substring(0, pattern.length() - 1))) {
                    return true;
                }
            } else if (essence(pattern).equals(detected) || (zip && isZipBased(essence(pattern)))
                    || ("application/gzip".equals(detected)
                            && "application/x-gzip".equals(essence(pattern)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isZipBased(String type) {
        return "application/zip".equals(type) || "application/x-zip-compressed".equals(type)
                || "application/epub+zip".equals(type) || "application/java-archive".equals(type)
                || type.startsWith("application/vnd.openxmlformats-officedocument.")
                || type.startsWith("application/vnd.oasis.opendocument.");
    }

    /**
     * Whether {@code bytes} may be text, in any charset: no NUL in their first
     * {@value #TEXT_PREFIX} bytes, and no start of a binary format. UTF-16 text, which holds
     * NULs, is accepted with its byte order mark.
     */
    private static boolean isText(byte[] bytes) {
        if (startsWith(bytes, 0, UTF16_LE_BOM) || startsWith(bytes, 0, UTF16_BE_BOM)) {
            return true;
        }
        for (byte[] binary : BINARY) {
            if (startsWith(bytes, 0, binary)) {
                return false;
            }
        }
        int end = Math.min(bytes.length, TEXT_PREFIX);
        for (int i = 0; i < end; i++) {
            if (bytes[i] == 0) {
                return false;
            }
        }
        return true;
    }

    private static final byte[] UTF16_LE_BOM = {(byte) 0xFF, (byte) 0xFE};
    private static final byte[] UTF16_BE_BOM = {(byte) 0xFE, (byte) 0xFF};

    /** Starts of binary formats that text never has. */
    private static final byte[][] BINARY = {PDF, PNG, JPEG, GIF87, GIF89, ZIP, EMPTY_ZIP, GZIP,
        {0x7F, 'E', 'L', 'F'}};

    private static Verdict verdict(boolean matches) {
        return matches ? Verdict.MATCHES : Verdict.MISMATCH;
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        if (bytes.length < offset + prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String essence(String mediaType) {
        if (mediaType == null) {
            return "";
        }
        int semicolon = mediaType.indexOf(';');
        return (semicolon >= 0 ? mediaType.substring(0, semicolon) : mediaType).trim()
                .toLowerCase(Locale.ROOT);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
