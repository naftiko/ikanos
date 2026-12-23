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
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.util.Converter;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.TextDecoding;
import io.ikanos.spec.consumes.DelimitedSpec;
import io.ikanos.spec.consumes.file.FileOperationSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The body of a file {@code write} or {@code append}: checked when the capability loads,
 * rendered from the call parameters when a call is prepared, and turned into the bytes of the
 * file under the write lock, where an append can read the header of the file it extends.
 *
 * <p>The body forms are those of an HTTP request body that make sense for a file, rendered by the
 * same helpers: a {@code json} body becomes a JSON document, written in the file's format; a
 * {@code text}, {@code xml} or {@code sparql} body, or a raw string, is the rendered string; a
 * {@code binary} body is the decoded bytes of a base64 value. Form bodies are refused.</p>
 */
final class FileBodies {

    /** The formats a {@code json} body can be written as. */
    private static final Set<String> DOCUMENT_FORMATS = Set.of("json", "yaml", "xml", "csv",
            "tsv", "psv");

    /** The formats an {@code append} of a {@code json} body adds rows to. */
    private static final Set<String> ROW_FORMATS = Set.of("csv", "tsv", "psv");

    /** The text body types, written as the rendered string. */
    private static final Set<String> TEXT_TYPES = Set.of("text", "xml", "sparql");

    /** How much of a delimited file an append reads to find its header row. */
    static final int HEADER_PREFIX_BYTES = 64 * 1024;

    private FileBodies() {
    }

    /**
     * A rendered body: the bytes of a {@code binary} body, the string of a text body, or the
     * document of a {@code json} body, serialized once the file's format and header are known.
     */
    record Body(byte[] bytes, String text, JsonNode document) {
    }

    /** A body that cannot be written in the file's format: the caller's data is at fault. */
    static final class BodyException extends IOException {

        private static final long serialVersionUID = 1L;

        BodyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Refuse at load a body a call could never write: a missing body, a form body, or a
     * {@code json} body for a format that cannot hold a document, or appended to a file that is
     * not delimited.
     */
    static void check(String where, String action, String format, Object body) {
        if (body == null) {
            throw new IllegalArgumentException(where + ": action " + action + " needs a body");
        }
        if (body instanceof String) {
            return;
        }
        if (!(body instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(where + ": body must be a string or an object"
                    + " with type and data");
        }
        String type = String.valueOf(map.containsKey("type") ? map.get("type") : "json");
        if ("binary".equalsIgnoreCase(type) || TEXT_TYPES.contains(type.toLowerCase())) {
            if (!(map.get("data") instanceof String)) {
                throw new IllegalArgumentException(where + ": a " + type
                        + " body needs a string in data");
            }
            return;
        }
        if (!"json".equalsIgnoreCase(type)) {
            throw new IllegalArgumentException(where + ": a " + type + " body cannot be written"
                    + " to a file; use json, text or binary");
        }
        if (!DOCUMENT_FORMATS.contains(format)) {
            throw new IllegalArgumentException(where + ": a json body cannot be written as "
                    + format + "; use a text or binary body, or name a json, yaml, xml, csv,"
                    + " tsv or psv file");
        }
        if (FileOperationSpec.APPEND.equals(action) && !ROW_FORMATS.contains(format)) {
            throw new IllegalArgumentException(where + ": a json body appends rows to a csv,"
                    + " tsv or psv file only; use a text body to append to a " + format
                    + " file");
        }
    }

    /**
     * Render a body from the call parameters, with the helpers of the HTTP request body: a
     * placeholder in a string template must have a value.
     *
     * @throws IllegalArgumentException when a placeholder has no value, the JSON does not parse
     *         or the base64 does not decode
     */
    static Body render(String operationName, Object spec, Map<String, Object> parameters) {
        if (spec instanceof String template) {
            return new Body(null, renderText(operationName, template, parameters), null);
        }
        Map<?, ?> map = (Map<?, ?>) spec;
        String type = String.valueOf(map.containsKey("type") ? map.get("type") : "json");
        Object data = map.get("data");
        if ("binary".equalsIgnoreCase(type)) {
            return new Body(HttpClientAdapter.binaryBytes(map, parameters, operationName), null,
                    null);
        }
        if (TEXT_TYPES.contains(type.toLowerCase())) {
            return new Body(null, renderText(operationName, (String) data, parameters), null);
        }
        if (data instanceof String template) {
            requireValues(operationName, template, parameters);
            try {
                return new Body(null, null, IkanosMappers.json().readTree(
                        Resolver.resolveJsonTemplate(template, parameters)));
            } catch (JacksonException e) {
                throw new IllegalArgumentException("The json body of operation '"
                        + operationName + "' is not valid JSON", e);
            }
        }
        return new Body(null, null, Resolver.resolveJsonData(data, parameters));
    }

    private static String renderText(String operationName, String template,
            Map<String, Object> parameters) {
        requireValues(operationName, template, parameters);
        return Resolver.resolveMustacheTemplate(template, parameters);
    }

    private static void requireValues(String operationName, String template,
            Map<String, Object> parameters) {
        List<String> missing = Resolver.missingVariables(template, parameters);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Missing body parameters for operation '"
                    + operationName + "': " + missing);
        }
    }

    /**
     * The bytes a body puts in the file. Text is encoded in the declared character set, UTF-8 by
     * default. A document is written in the file's format; appended to a delimited file that
     * holds something, it is written as rows in the order of that file's header, without a
     * header, on a new line.
     *
     * @param appendTo the file appended to, or {@code null} for a write
     * @param existing the size of the file appended to
     * @throws BodyException when the document cannot be written in the format
     * @throws IOException when the file appended to cannot be read
     */
    static byte[] bytes(Body body, String format, DelimitedSpec delimited, Charset charset,
            Path appendTo, long existing) throws IOException {
        if (body.bytes() != null) {
            return body.bytes();
        }
        Charset encoding = charset != null ? charset : StandardCharsets.UTF_8;
        String text = body.text();
        if (text == null) {
            text = serialize(body.document(), format, delimited, encoding, appendTo, existing);
        }
        if (appendTo != null && existing > 0) {
            encoding = appendEncoding(encoding, appendTo);
        }
        try {
            return TextDecoding.encode(text, encoding);
        } catch (IllegalArgumentException e) {
            throw new BodyException("The body holds a character " + encoding.name()
                    + " cannot encode", e);
        }
    }

    /**
     * The character set of text appended to a file that holds something. The UTF-16 encoder
     * writes a byte-order mark before its text: appended, that mark would land in the middle of
     * the file, in big-endian order whatever the order of the file. The text is written in the
     * order of the file's own mark instead (big-endian without one), with no mark.
     */
    static Charset appendEncoding(Charset charset, Path file) throws IOException {
        if (!StandardCharsets.UTF_16.equals(charset)) {
            return charset;
        }
        byte[] mark;
        try (InputStream in = Files.newInputStream(file)) {
            mark = in.readNBytes(2);
        }
        boolean littleEndian = mark.length == 2 && (mark[0] & 0xFF) == 0xFF
                && (mark[1] & 0xFF) == 0xFE;
        return littleEndian ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE;
    }

    private static String serialize(JsonNode document, String format, DelimitedSpec delimited,
            Charset charset, Path appendTo, long existing) throws IOException {
        boolean rows = appendTo != null && existing > 0 && ROW_FORMATS.contains(format);
        byte[] prefix = rows ? readPrefix(appendTo) : null;
        boolean newline = rows && endsWithNewline(appendTo, existing,
                appendEncoding(charset, appendTo));
        try {
            if (!rows) {
                return Converter.convertJsonToText(format, document, delimited);
            }
            String head = TextDecoding.decode(prefix, charset, charset);
            char separator = switch (format) {
                case "tsv" -> '\t';
                case "psv" -> '|';
                default -> ',';
            };
            List<String> columns = Converter.readDelimitedHeader(head, separator, delimited);
            String text = Converter.convertJsonToDelimited(document, separator, delimited,
                    columns, false);
            return newline ? text : "\n" + text;
        } catch (IOException | RuntimeException e) {
            throw new BodyException("The json body cannot be written as " + format + ": "
                    + e.getMessage(), e);
        }
    }

    private static byte[] readPrefix(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes(HEADER_PREFIX_BYTES);
        }
    }

    /** Whether a file ends with a line break, as {@code encoding} writes one. */
    private static boolean endsWithNewline(Path file, long size, Charset encoding)
            throws IOException {
        byte[] newline = TextDecoding.encode("\n", encoding);
        if (size < newline.length) {
            return false;
        }
        try (var channel = Files.newByteChannel(file)) {
            channel.position(size - newline.length);
            java.nio.ByteBuffer last = java.nio.ByteBuffer.allocate(newline.length);
            while (last.hasRemaining() && channel.read(last) > 0) {
                // read the whole tail
            }
            return !last.hasRemaining() && java.util.Arrays.equals(last.array(), newline);
        }
    }
}
