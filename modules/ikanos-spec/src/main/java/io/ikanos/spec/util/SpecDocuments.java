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
package io.ikanos.spec.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.snakeyaml.engine.v2.api.LoadSettings;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLParser;

/**
 * The limits every Ikanos document is read within: capability files, the files they import, the
 * flows a caller submits in code mode, and the other YAML or JSON documents the engine, the CLI
 * and the embedded API load (#1461).
 *
 * <p>A document is refused before any mapper reads it when it:</p>
 * <ul>
 * <li>is larger than {@link #MAX_DOCUMENT_BYTES}, the YAML parser's own default limit, made
 * explicit and applied to JSON too;</li>
 * <li>nests mappings and lists deeper than {@link #MAX_NESTING_DEPTH} levels, where the
 * recursive deserializers of the spec model would otherwise run out of stack;</li>
 * <li>uses a YAML alias ({@code *name}): Jackson does not resolve aliases, it reads one as a
 * plain string that the spec model drops without error (#923), and a reader that does resolve
 * them can be made to expand a few lines into gigabytes ("billion laughs").</li>
 * </ul>
 *
 * <p>The error names the document, never its content, and gives the line and column of the
 * offending token when there is one.</p>
 */
public final class SpecDocuments {

    /** Bytes an Ikanos document may hold: 3 MiB, the YAML parser's default code point limit. */
    public static final int MAX_DOCUMENT_BYTES = 3 * 1024 * 1024;

    /** Levels of mappings and lists an Ikanos document may nest. */
    public static final int MAX_NESTING_DEPTH = 100;

    private SpecDocuments() {
    }

    /**
     * Reads a document from a file, refusing it before it is read whole when it is too large.
     *
     * @param file the document
     * @return its content, checked by {@link #check(byte[], String)}
     * @throws IOException when the file cannot be read
     * @throws StreamReadException when the document breaks a limit
     */
    public static byte[] read(Path file) throws IOException {
        return check(readWithinSize(file), file.toString());
    }

    /**
     * Reads a JSON document from a file, refusing it before it is read whole when it is too
     * large.
     *
     * @param file the document
     * @return its content, checked by {@link #checkJson(byte[], String)}
     * @throws IOException when the file cannot be read
     * @throws StreamReadException when the document breaks a limit
     */
    public static byte[] readJson(Path file) throws IOException {
        return checkJson(readWithinSize(file), file.toString());
    }

    /**
     * Reads a file up to the size limit, without checking its content: refused from its size
     * when it reports one over the limit, and otherwise read at most one byte past the limit,
     * since a device or a pipe reports a size of 0 whatever it holds.
     *
     * @param file the document
     * @return its content
     * @throws IOException when the file cannot be read
     * @throws StreamReadException when the document is larger than {@link #MAX_DOCUMENT_BYTES}
     */
    public static byte[] readWithinSize(Path file) throws IOException {
        String source = file.toString();
        long size = Files.size(file);
        if (size > MAX_DOCUMENT_BYTES) {
            throw tooLarge(source, size, MAX_DOCUMENT_BYTES);
        }
        try (InputStream in = Files.newInputStream(file)) {
            return readWithinSize(in, source);
        }
    }

    /**
     * Reads a document from a stream, reading at most one byte past the size limit.
     *
     * @param in the document
     * @param source what to call the document in an error, such as its resource path
     * @return its content, checked by {@link #check(byte[], String)}
     * @throws IOException when the stream cannot be read
     * @throws StreamReadException when the document breaks a limit
     */
    public static byte[] read(InputStream in, String source) throws IOException {
        return check(readWithinSize(in, source), source);
    }

    private static byte[] readWithinSize(InputStream in, String source) throws IOException {
        byte[] content = in.readNBytes(MAX_DOCUMENT_BYTES + 1);
        if (content.length > MAX_DOCUMENT_BYTES) {
            throw new StreamReadException(source + ": the document is more than "
                    + MAX_DOCUMENT_BYTES + " bytes, over the " + MAX_DOCUMENT_BYTES
                    + "-byte limit");
        }
        return content;
    }

    /**
     * Checks a YAML document against the limits of an Ikanos document.
     *
     * @param content the document
     * @param source what to call the document in an error, such as its file name
     * @return the same content, so that callers can pass it on to a mapper
     * @throws StreamReadException when the document breaks a limit, or is not well-formed
     */
    public static byte[] check(byte[] content, String source) {
        return check(content, source, MAX_DOCUMENT_BYTES);
    }

    /**
     * Checks a YAML document against the limits of an Ikanos document.
     *
     * @param text the document
     * @param source what to call the document in an error
     * @return the same text
     * @throws StreamReadException when the document breaks a limit, or is not well-formed
     */
    public static String check(String text, String source) {
        check(text.getBytes(StandardCharsets.UTF_8), source);
        return text;
    }

    /**
     * Checks a YAML document against the depth and alias limits, and a size limit of its own,
     * such as the larger one of a consumed contract.
     *
     * @param content the document
     * @param source what to call the document in an error
     * @param maxBytes the most bytes the document may hold
     * @return the same content
     * @throws StreamReadException when the document breaks a limit, or is not well-formed
     */
    public static byte[] check(byte[] content, String source, long maxBytes) {
        if (content.length > maxBytes) {
            throw tooLarge(source, content.length, maxBytes);
        }
        // The parser reads as many code points as the size limit lets in, rather than its default
        int codePoints = (int) Math.min(Integer.MAX_VALUE, Math.max(maxBytes, 1));
        return scan(YAMLFactory.builder()
                .loadSettings(LoadSettings.builder().setCodePointLimit(codePoints).build())
                .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .build().createParser(ObjectReadContext.empty(), content), content, source);
    }

    /**
     * Checks a JSON document against the limits of an Ikanos document. A JSON document is read
     * with a JSON parser, since JSON indented with tabs is not YAML.
     *
     * @param content the document
     * @param source what to call the document in an error
     * @return the same content
     * @throws StreamReadException when the document breaks a limit, or is not well-formed
     */
    public static byte[] checkJson(byte[] content, String source) {
        return checkJson(content, source, MAX_DOCUMENT_BYTES);
    }

    /**
     * Checks a JSON document against the depth limit and a size limit of its own.
     *
     * @param content the document
     * @param source what to call the document in an error
     * @param maxBytes the most bytes the document may hold
     * @return the same content
     * @throws StreamReadException when the document breaks a limit, or is not well-formed
     */
    public static byte[] checkJson(byte[] content, String source, long maxBytes) {
        if (content.length > maxBytes) {
            throw tooLarge(source, content.length, maxBytes);
        }
        return scan(JsonFactory.builder()
                .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .build().createParser(ObjectReadContext.empty(), content), content, source);
    }

    /**
     * Whether a document starts like JSON, past a byte order mark and white space: such a
     * document is read with a JSON parser, since JSON indented with tabs is not YAML.
     *
     * @param content the document
     * @return whether its first character is <code>{</code> or <code>[</code>
     */
    public static boolean looksLikeJson(byte[] content) {
        int i = 0;
        if (content.length >= 3 && (content[0] & 0xFF) == 0xEF && (content[1] & 0xFF) == 0xBB
                && (content[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < content.length && Character.isWhitespace(content[i])) {
            i++;
        }
        return i < content.length && (content[i] == '{' || content[i] == '[');
    }

    private static byte[] scan(JsonParser opened, byte[] content, String source) {
        try (JsonParser parser = opened) {
            int depth = 0;
            JsonToken token;
            while ((token = next(parser, source)) != null) {
                if (parser instanceof YAMLParser yaml && yaml.isCurrentAlias()) {
                    throw refused(parser, source + ": YAML alias '*" + parser.getString()
                            + "' is not supported: Ikanos does not resolve anchors and aliases,"
                            + " so repeat the anchored content instead");
                }
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                    if (++depth > MAX_NESTING_DEPTH) {
                        throw refused(parser, source + ": the document nests mappings and"
                                + " lists deeper than " + MAX_NESTING_DEPTH
                                + " levels, the limit for an Ikanos document");
                    }
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    depth--;
                }
            }
        }
        return content;
    }

    /**
     * The next token, or a refusal that names the document and where it stops being well-formed
     * without the parser's message, which quotes the offending line (a secret in a file binding,
     * for one) whatever {@code INCLUDE_SOURCE_IN_LOCATION} says.
     */
    private static JsonToken next(JsonParser parser, String source) {
        try {
            return parser.nextToken();
        } catch (JacksonException e) {
            TokenStreamLocation at = e.getLocation();
            throw new StreamReadException(source + ": the document is not well-formed "
                    + (parser instanceof YAMLParser ? "YAML" : "JSON")
                    + (at != null && at.getLineNr() > 0 ? " (line: " + at.getLineNr()
                            + ", column: " + at.getColumnNr() + ")" : ""));
        }
    }

    /**
     * A refusal at the parser's current token, located by line and column only: the parser's
     * own location would quote the start of the document, which the YAML parser does even when
     * {@code INCLUDE_SOURCE_IN_LOCATION} is off.
     */
    private static StreamReadException refused(JsonParser parser, String message) {
        TokenStreamLocation at = parser.currentTokenLocation();
        return new StreamReadException(message + " (line: " + at.getLineNr() + ", column: "
                + at.getColumnNr() + ")");
    }

    private static StreamReadException tooLarge(String source, long size, long maxBytes) {
        return new StreamReadException(source + ": the document is " + size + " bytes, over the "
                + maxBytes + "-byte limit");
    }
}
