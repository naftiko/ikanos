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

import java.util.Locale;
import java.util.Map;
import org.restlet.data.MediaType;
import org.restlet.service.MetadataService;
import io.ikanos.engine.util.ConversionFormat;

/**
 * The format of a file (#74): the declared {@code outputRawFormat}, else the one its extension
 * names, else {@code binary}; and the media type the adapter reports for it.
 */
final class FileFormats {

    /** The {@code outputRawFormat} value of raw bytes. */
    static final String BINARY = "binary";

    /** Default extensions of each parsed format, as the brief lists them. */
    private static final Map<String, String> BY_EXTENSION = Map.ofEntries(
            Map.entry("json", "json"),
            Map.entry("xml", "xml"),
            Map.entry("yaml", "yaml"),
            Map.entry("yml", "yaml"),
            Map.entry("csv", "csv"),
            Map.entry("tsv", "tsv"),
            Map.entry("tab", "tsv"),
            Map.entry("psv", "psv"),
            Map.entry("html", "html"),
            Map.entry("htm", "html"),
            Map.entry("md", "markdown"),
            Map.entry("markdown", "markdown"),
            Map.entry("pb", "protobuf"),
            Map.entry("binpb", "protobuf"),
            Map.entry("avro", "avro"));

    /** Media type of each parsed format. */
    private static final Map<String, String> MEDIA_TYPES = Map.ofEntries(
            Map.entry("json", "application/json"),
            Map.entry("xml", "application/xml"),
            Map.entry("yaml", "application/yaml"),
            Map.entry("csv", "text/csv"),
            Map.entry("tsv", "text/tab-separated-values"),
            Map.entry("psv", "text/plain"),
            Map.entry("html", "text/html"),
            Map.entry("markdown", "text/markdown"),
            Map.entry("protobuf", "application/x-protobuf"),
            Map.entry("avro", "application/avro"));

    private static final MetadataService METADATA = new MetadataService();

    private FileFormats() {}

    /**
     * @param declared the declared {@code outputRawFormat}, or {@code null}
     * @param fileName the file name, or a path whose last segment is one
     * @return the format, lower case: one of {@link ConversionFormat}'s labels or {@code binary}
     */
    static String of(String declared, String fileName) {
        if (declared != null && !declared.isBlank()) {
            return declared.trim().toLowerCase(Locale.ROOT);
        }
        String format = BY_EXTENSION.get(extension(fileName));
        return format != null ? format : BINARY;
    }

    /** @return whether a format is parsed into JSON, rather than passed through as bytes */
    static boolean isParsed(String format) {
        return !BINARY.equals(format);
    }

    /** @return whether a format is parsed from bytes (protobuf, avro) rather than from text */
    static boolean isBinaryEncoded(String format) {
        ConversionFormat fmt = ConversionFormat.fromDisplay(format);
        return fmt == ConversionFormat.PROTOBUF || fmt == ConversionFormat.AVRO;
    }

    /**
     * The media type of a file: the declared one wins; a parsed format has its own; raw bytes take
     * the one their extension names, else {@code application/octet-stream}.
     */
    static String mediaType(String declared, String format, String fileName) {
        if (declared != null && !declared.isBlank()) {
            return declared.trim();
        }
        String own = MEDIA_TYPES.get(format);
        if (own != null) {
            return own;
        }
        return guessMediaType(fileName);
    }

    /** The media type an extension names, else {@code application/octet-stream}. */
    static String guessMediaType(String fileName) {
        String ext = extension(fileName);
        String parsed = BY_EXTENSION.get(ext);
        if (parsed != null) {
            return MEDIA_TYPES.get(parsed);
        }
        MediaType known = ext.isEmpty() ? null : METADATA.getMediaType(ext);
        return known != null ? known.getName() : MediaType.APPLICATION_OCTET_STREAM.getName();
    }

    /** The extension of the last path segment, lower case, without the dot; empty when none. */
    static String extension(String fileName) {
        if (fileName == null) {
            return "";
        }
        String name = fileName.substring(Math.max(fileName.lastIndexOf('/'),
                fileName.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 ? ""
                : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
