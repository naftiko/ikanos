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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.xml.XmlMapper;
import tools.jackson.dataformat.protobuf.ProtobufMapper;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchema;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;
import tools.jackson.dataformat.avro.AvroMapper;
import tools.jackson.dataformat.csv.CsvMapper;
import tools.jackson.dataformat.csv.CsvSchema;
import tools.jackson.databind.MappingIterator;
import org.apache.avro.Schema;
import org.apache.avro.io.DatumReader;
import org.apache.avro.io.Decoder;
import org.apache.avro.io.DecoderFactory;
import org.restlet.representation.Representation;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericRecord;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import com.jayway.jsonpath.spi.json.Jackson3JsonNodeJsonProvider;
import com.jayway.jsonpath.spi.mapper.Jackson3MappingProvider;
import io.ikanos.spec.OutputParameterSpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableBody;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Code;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Utility class for converting between different data formats (XML, YAML, CSV, Protocol Buffer,
 * Avro) and JSON, with support for JSONPath extraction.
 */
public class Converter {

    private static final Logger logger = LoggerFactory.getLogger(Converter.class);

    /**
     * Shared by every conversion and JSONPath read: a mapper is costly to build, with a cold
     * serializer cache, and a Jackson 3 mapper cannot change once built (#919).
     */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /**
     * The JSONPath configuration every read uses, built once from {@link #MAPPER}: it is
     * thread-safe, and building one per field read was most of the CPU and garbage of reshaping a
     * large answer (#919).
     */
    private static final Configuration JSON_PATH = Configuration.builder()
            .jsonProvider(new Jackson3JsonNodeJsonProvider(MAPPER))
            .mappingProvider(new Jackson3MappingProvider(MAPPER)).build();

    /**
     * Upper bound on a single {@code colspan}/{@code rowspan}, so that an oversized attribute cannot
     * make the grid allocate a large number of cells before it is clamped to the header count.
     */
    private static final int MAX_MERGED_CELL_SPAN = 1000;

    /**
     * Upper bound on the header levels read for a table: each level adds its text to the name of
     * every column below it, so a deep stack of header rows must not grow the names without end.
     */
    private static final int MAX_HEADER_LEVELS = 8;

    /**
     * Upper bound on the length of a column name read from a table header: a cell spanning many
     * columns names each of them, so its text must not be copied whole into every key of every
     * row.
     */
    private static final int MAX_HEADER_NAME_LENGTH = 1024;

    /**
     * Upper bound on the length of all the column names of a table header together. Every row
     * object repeats them as its keys, so when one long header cell names many columns, each name
     * is cut to a share of this budget, though never below {@code MIN_HEADER_NAME_SHARE}.
     */
    private static final int MAX_HEADER_NAMES_TOTAL_LENGTH = 64 * 1024;

    private static final int MIN_HEADER_NAME_SHARE = 16;

    /** Convert various formats to JSON */
    public static JsonNode convertToJson(String format, String schema, Representation entity)
            throws IOException {
        ConversionFormat fmt = ConversionFormat.fromDisplay(format);

        if (fmt == null && format != null) {
            throw new IOException("Unsupported \"" + format + "\" format specified");
        }

        // null format defaults to JSON
        if (fmt == null) {
            fmt = ConversionFormat.JSON;
        }

        return switch (fmt) {
            case PROTOBUF -> {
                if (schema == null || schema.isEmpty()) {
                    throw new IOException(
                            "Protobuf format requires outputSchema to be specified in operation specification");
                }
                yield Converter.convertProtobufToJson(entity.getStream(), schema);
            }
            case AVRO -> {
                if (schema == null || schema.isEmpty()) {
                    throw new IOException(
                            "Avro format requires outputSchema to be specified in operation specification");
                }
                yield Converter.convertAvroToJson(entity.getStream(), schema);
            }
            // Only the text formats go through the reader: reading it consumes the representation's
            // stream (Restlet returns null from getStream() afterwards), which the two binary formats
            // above still need.
            default -> Converter.convertTextToJson(fmt, schema, entity.getReader());
        };
    }

    /**
     * Convert a text-based response to a JSON tree, given the declared output format.
     *
     * <p>Handles every text-representable format (XML, YAML, CSV, TSV, PSV, HTML, Markdown,
     * JSON). Binary formats (Protobuf, Avro) cannot be round-tripped through a
     * {@link String} and will throw.</p>
     *
     * @param format the declared {@code outputRawFormat} (may be {@code null} for JSON)
     * @param schema the declared {@code outputSchema} (used by HTML/Markdown selectors)
     * @param text   the raw response body as a string
     * @return the parsed JSON tree
     * @throws IOException if parsing or conversion fails
     */
    public static JsonNode convertToJson(String format, String schema, String text)
            throws IOException {
        ConversionFormat fmt = ConversionFormat.fromDisplay(format);

        if (fmt == null && format != null) {
            throw new IOException("Unsupported \"" + format + "\" format specified");
        }

        // null format defaults to JSON
        if (fmt == null) {
            fmt = ConversionFormat.JSON;
        }

        return switch (fmt) {
            case PROTOBUF, AVRO -> throw new IOException(fmt.display
                    + " format cannot be converted from a text string; "
                    + "use the Representation-based overload instead");
            default -> Converter.convertTextToJson(fmt, schema, new StringReader(text));
        };
    }

    /**
     * Convert a text body to JSON, dropping a leading byte-order mark first.
     *
     * <p>A UTF-8 BOM survives text decoding as the character U+FEFF, which the text parsers treat as
     * content: JSON refuses such a body outright, and the delimited formats fold the mark into the
     * first column name. The XML and YAML parsers consume the mark themselves, so their body is read
     * as it is.</p>
     *
     * <p>Called for the text formats only: the binary ones (Protobuf, Avro) must be handed the raw
     * representation stream, which reading a reader would consume.</p>
     */
    private static JsonNode convertTextToJson(ConversionFormat fmt, String schema, Reader reader)
            throws IOException {
        Reader body = fmt == ConversionFormat.XML || fmt == ConversionFormat.YAML
                ? reader
                : Converter.skipByteOrderMark(reader);

        return switch (fmt) {
            case XML -> Converter.convertXmlToJson(body);
            case YAML -> Converter.convertYamlToJson(body);
            case CSV -> Converter.convertDelimitedToJson(body, ',');
            case TSV -> Converter.convertDelimitedToJson(body, '\t');
            case PSV -> Converter.convertDelimitedToJson(body, '|');
            case HTML -> Converter.convertHtmlToJson(body, schema);
            case MARKDOWN -> Converter.convertMarkdownToJson(body, schema);
            case JSON -> MAPPER.readTree(body);
            case PROTOBUF, AVRO -> throw new IOException(fmt.display
                    + " format cannot be converted from a text string; "
                    + "use the Representation-based overload instead");
        };
    }

    /**
     * Drops one leading byte-order mark from a text body.
     *
     * <p>A UTF-8 BOM survives text decoding as the character U+FEFF, which the JSON and delimited
     * parsers treat as content. A body that does not start with the mark is pushed back untouched,
     * so it parses exactly as before.</p>
     */
    private static Reader skipByteOrderMark(Reader reader) throws IOException {
        PushbackReader pushback = new PushbackReader(reader, 1);
        int first = pushback.read();
        if (first != -1 && first != '\uFEFF') {
            pushback.unread(first);
        }

        return pushback;
    }

    /**
     * Convert XML input stream to JsonNode using Jackson XML support.
     * 
     * @param xmlReader Reader containing XML data
     * @return JsonNode representing the parsed XML structure
     * @throws IOException if XML parsing fails
     */
    public static JsonNode convertXmlToJson(Reader xmlReader) throws IOException {
        XmlMapper xmlMapper = XmlMapper.builder().configureForJackson2().build();
        return xmlMapper.readTree(xmlReader);
    }

    /**
     * Convert YAML input stream to JsonNode using Jackson YAML support. No schema is required for
     * YAML parsing.
     * 
     * @param yamlReader Reader containing YAML data
     * @return JsonNode representing the parsed YAML structure
     * @throws IOException if YAML parsing fails
     */
    public static JsonNode convertYamlToJson(Reader yamlReader) throws IOException {
        ObjectMapper yamlMapper = IkanosMappers.yaml();
        return yamlMapper.readTree(yamlReader);
    }

    /**
     * Convert delimited text input to a JsonNode (array of objects) using Jackson CSV support.
     * Supports any single-character column separator (comma for CSV, tab for TSV, pipe for PSV).
     * Assumes first row contains headers. Returns an ArrayNode where each element is an object
     * mapping header-&gt;value for that row.
     *
     * @param reader Reader containing delimited data
     * @param separator the column separator character
     * @return JsonNode (ArrayNode) representing parsed rows
     * @throws IOException if parsing fails
     */
    public static JsonNode convertDelimitedToJson(Reader reader, char separator)
            throws IOException {
        CsvMapper csvMapper = CsvMapper.builder().configureForJackson2().build();
        CsvSchema schema = CsvSchema.emptySchema().withHeader().withColumnSeparator(separator);

        MappingIterator<JsonNode> it =
                csvMapper.readerFor(JsonNode.class).with(schema).readValues(reader);

        ObjectMapper mapper = MAPPER;
        ArrayNode arr = mapper.createArrayNode();

        while (it.hasNext()) {
            JsonNode row = it.next();
            arr.add(row);
        }

        return arr;
    }

    /**
     * Convert CSV input (reader) to a JsonNode (array of objects). Convenience delegation to
     * {@link #convertDelimitedToJson(Reader, char)} with comma separator.
     *
     * @param csvReader Reader containing CSV data
     * @return JsonNode (ArrayNode) representing CSV rows
     * @throws IOException if CSV parsing fails
     */
    public static JsonNode convertCsvToJson(Reader csvReader) throws IOException {
        return convertDelimitedToJson(csvReader, ',');
    }

    /**
     * Convert HTML input to JsonNode using JSoup and a shared table contract.
     *
     * @param htmlReader Reader containing HTML data
     * @param cssSelector optional selector provided via outputSchema
     * @return JsonNode containing a tables array where each entry is an array of row objects
     * @throws IOException if HTML parsing fails
     */
    public static JsonNode convertHtmlToJson(Reader htmlReader, String cssSelector)
            throws IOException {
        ObjectMapper mapper = MAPPER;
        ObjectNode result = mapper.createObjectNode();
        ArrayNode tables = mapper.createArrayNode();

        Document document = Jsoup.parse(readFully(htmlReader));
        Elements selectedTables = resolveHtmlTables(document, cssSelector);

        for (Element table : selectedTables) {
            List<String> headers = extractHtmlHeaders(table);
            if (headers.isEmpty()) {
                continue;
            }

            List<List<String>> rows = extractHtmlRows(table, headers);
            tables.add(mapRowsToTable(headers, rows, mapper));
        }

        result.set("tables", tables);
        return result;
    }

    /**
     * Convert Markdown input to JsonNode and extract front matter, tables, and sections using the
     * commonmark parser with GFM tables extension.
     *
     * @param markdownReader Reader containing Markdown data
     * @return JsonNode with frontMatter, tables, and sections
     * @throws IOException if parsing fails
     */
    public static JsonNode convertMarkdownToJson(Reader markdownReader) throws IOException {
        return convertMarkdownToJson(markdownReader, null);
    }

    /**
     * Convert Markdown input to JsonNode and extract front matter, tables, and sections using the
     * commonmark parser with GFM tables extension.
     *
     * @param markdownReader Reader containing Markdown data
     * @param sectionFilter optional heading prefix to scope section extraction; when non-null, only
     *        sections whose heading starts with this value are included
     * @return JsonNode with frontMatter, tables, and sections
     * @throws IOException if parsing fails
     */
    public static JsonNode convertMarkdownToJson(Reader markdownReader, String sectionFilter)
            throws IOException {
        ObjectMapper mapper = MAPPER;
        ObjectNode result = mapper.createObjectNode();

        String markdown = readFully(markdownReader).replace("\r\n", "\n");
        MarkdownDocumentParts parts = splitMarkdownFrontMatter(markdown, mapper);

        List<Extension> extensions = List.of(TablesExtension.create());
        Parser parser = Parser.builder().extensions(extensions).build();
        Node document = parser.parse(parts.body());

        result.set("frontMatter", parts.frontMatter());
        result.set("tables", extractTablesFromAst(document, mapper));
        result.set("sections", extractSectionsFromAst(document, mapper, sectionFilter));
        return result;
    }

    /**
     * Convert Protocol Buffer input stream to JsonNode using Jackson Protobuf support. Loads the
     * proto schema file from local filesystem or classpath resources and uses it to deserialize the
     * binary data.
     * 
     * Schema resolution order: 1. Local filesystem: {schemaFilename} (path relative to current
     * working directory) 2. Classpath resource: {schemaFilename} (resource path)
     * 
     * Users can include folder names in the outputSchema value (e.g.,
     * "schemas/test-records.proto"). This supports both development (classpath resources) and
     * production (Docker volumes).
     * 
     * @param protoBufInputStream InputStream containing binary Protocol Buffer data
     * @param schemaFilename path to the .proto schema file to load
     * @return JsonNode representing the parsed Protocol Buffer data
     * @throws IOException if Proto parsing fails or schema file not found in any location
     */
    public static JsonNode convertProtobufToJson(InputStream protoBufInputStream,
            String schemaFilename) throws IOException {
        try {
            InputStream schemaInputStream = loadSchemaFile(schemaFilename);

            if (schemaInputStream == null) {
                throw new IOException("Proto schema file not found: " + schemaFilename
                        + " (searched in current directory and classpath)");
            }

            // Parse the schema
            ProtobufSchema schema = ProtobufSchemaLoader.std.load(schemaInputStream);

            // Create a ProtobufMapper with the schema and deserialize the binary data to JsonNode
            ProtobufMapper mapper = ProtobufMapper.builder().configureForJackson2().build();
            return mapper.readerFor(JsonNode.class).with(schema).readValue(protoBufInputStream);
        } catch (JacksonException | IOException e) {
            throw new IOException("Failed to deserialize Protocol Buffer: " + e.getMessage(), e);
        }
    }

    /**
     * Convert Avro binary data to JsonNode using Jackson Avro support. Loads the Avro schema file
     * from local filesystem or classpath resources and uses it to deserialize the binary data.
     * 
     * Schema resolution order: 1. Local filesystem: {schemaFilename} (path relative to current
     * working directory) 2. Classpath resource: {schemaFilename} (resource path)
     * 
     * Users can include folder names in the outputSchema value (e.g., "schemas/records.avsc"). This
     * supports both development (classpath resources) and production (Docker volumes).
     * 
     * @param avroInputStream InputStream containing binary Avro data
     * @param schemaFilename path to the .avsc (Avro schema) file to load
     * @return JsonNode representing the parsed Avro data
     * @throws IOException if Avro parsing fails or schema file not found in any location
     */
    public static JsonNode convertAvroToJson(InputStream avroInputStream, String schemaFilename)
            throws IOException {
        try {
            InputStream schemaInputStream = loadSchemaFile(schemaFilename);

            if (schemaInputStream == null) {
                throw new IOException("Avro schema file not found: " + schemaFilename
                        + " (searched in current directory and classpath)");
            }

            // Parse the Avro schema
            Schema schema = new Schema.Parser().parse(schemaInputStream);

            // Decode the Avro binary data
            Decoder decoder = DecoderFactory.get().binaryDecoder(avroInputStream, null);
            DatumReader<GenericRecord> datumReader = new GenericDatumReader<>(schema);
            GenericRecord record = datumReader.read(null, decoder);

            // Convert GenericRecord to JsonNode using AvroMapper
            AvroMapper mapper = AvroMapper.builder().configureForJackson2().build();
            return mapper.valueToTree(record);
        } catch (JacksonException | IOException e) {
            throw new IOException("Failed to deserialize Avro data: " + e.getMessage(), e);
        }
    }

    /**
     * Load a schema file from local filesystem or classpath resources. Attempts to load from local
     * filesystem first, then falls back to classpath resources.
     * 
     * @param schemaFilename the path to the schema file to load (can include folder names)
     * @return InputStream for the schema file, or null if not found anywhere
     * @throws IOException if there are I/O errors reading the file
     */
    public static InputStream loadSchemaFile(String schemaFilename) throws IOException {
        // Try loading from local filesystem first (for Docker/production environments)
        java.io.File localFile = new java.io.File(schemaFilename);
        if (localFile.exists() && localFile.isFile()) {
            return new java.io.FileInputStream(localFile);
        }

        // Fall back to classpath resources (for development/testing)
        InputStream resourceStream =
                Converter.class.getClassLoader().getResourceAsStream(schemaFilename);

        return resourceStream;
    }

    /**
     * Apply maximum length constraint to a JsonNode string value if specified in the spec.
     * 
     * @param spec The output parameter specification containing maxLength constraint
     * @param node The JsonNode to potentially truncate
     * @return The node truncated to maxLength if applicable, or the original node
     */
    public static JsonNode applyMaxLengthIfNeeded(OutputParameterSpec spec, JsonNode node) {
        if (node == null || node.isNull() || spec == null) {
            return node;
        }

        String maxLength = spec.getMaxLength();
        if (maxLength != null && node.isString()) {
            try {
                int max = Integer.parseInt(maxLength);
                String s = node.asString();
                if (s.length() > max) {
                    return MAPPER.getNodeFactory().stringNode(s.substring(0, max));
                }
            } catch (NumberFormatException nfe) {
                // ignore invalid maxLength
            }
        }

        return node;
    }

    /**
     * Simple JSON path extractor supporting paths like $.a.b[0].c — where $ refers to the provided
     * root node (not the entire document unless that is the root).
     * 
     * @param root The root JsonNode to extract from
     * @param mapping The JSONPath expression
     * @return The extracted JsonNode, or NullNode if path not found
     */
    public static JsonNode jsonPathExtract(JsonNode root, String mapping) {
        JsonNode found = jsonPathFind(root, mapping);
        return found != null && found.isMissingNode() ? NullNode.instance : found;
    }

    /**
     * Same as {@link #jsonPathExtract(JsonNode, String)}, but tells a path that does not resolve
     * apart from one that resolves to JSON {@code null}.
     *
     * @param root The root JsonNode to extract from
     * @param mapping The JSONPath expression
     * @return The extracted JsonNode, or {@link MissingNode} if the path is empty, not found or
     *         invalid
     */
    static JsonNode jsonPathFind(JsonNode root, String mapping) {
        return jsonPathFind(root, mapping, true);
    }

    /**
     * Same as {@link #jsonPathFind(JsonNode, String)}, with or without the retry in bracket
     * notation for property names with spaces. A mapping bound to the caller's inputs is read
     * without it (#1104): the retry rewrites the text it is given, and would rewrite an inserted
     * input, quotes included.
     */
    static JsonNode jsonPathFind(JsonNode root, String mapping, boolean retryWithBrackets) {
        return jsonPathFind(root, mapping, retryWithBrackets, null);
    }

    /**
     * Same as {@link #jsonPathFind(JsonNode, String, boolean)}, for a mapping bound to the
     * caller's inputs: a failure is logged, and remembered, under the mapping as authored, so
     * that the log never carries the caller's values and each distinct input does not take a
     * place in the set of mappings warned about (#1104).
     *
     * @param authored the mapping as written, with its placeholders, when {@code mapping} is its
     *        bound text; {@code null} when {@code mapping} is as written
     */
    static JsonNode jsonPathFind(JsonNode root, String mapping, boolean retryWithBrackets,
            String authored) {
        if (mapping == null || mapping.isEmpty()) {
            return MissingNode.getInstance();
        }

        String m = mapping.trim();

        if (m.equals("$") || m.equals("$.")) {
            return root == null ? MissingNode.getInstance() : root;
        }

        try {
            return JsonPath.using(JSON_PATH).parse(root).read(m, JsonNode.class);
        } catch (PathNotFoundException pnfe) {
            return MissingNode.getInstance();
        } catch (Exception e) {
            // If the path contains properties with spaces, try to fix it by converting to bracket
            // notation
            if (retryWithBrackets && e.getMessage() != null
                    && e.getMessage().contains("bracket notion")) {
                String fixedMapping = fixJsonPathWithSpaces(m);

                if (!fixedMapping.equals(m)) {
                    try {
                        return JsonPath.using(JSON_PATH).parse(root).read(fixedMapping,
                                JsonNode.class);
                    } catch (PathNotFoundException pnfe) {
                        return MissingNode.getInstance();
                    } catch (Exception e2) {
                        warnOnce(fixedMapping, e2);
                        return MissingNode.getInstance();
                    }
                }
            }
            // For any other exception, the path does not resolve: said once per mapping, so that
            // a mistake does not look like an absent value (#1104)
            if (authored != null) {
                warnOnceBound(authored, e);
            } else {
                warnOnce(m, e);
            }
            return MissingNode.getInstance();
        }
    }

    /** Most mappings warned about, so that the set stays bounded. */
    static final int MAX_WARNED_MAPPINGS = 1000;

    private static final java.util.Set<String> WARNED_MAPPINGS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Log a warning the first time a mapping bound to the caller's inputs fails to evaluate,
     * naming it as authored. The exception's message is left out: it may quote the bound text,
     * and with it the caller's values.
     */
    static void warnOnceBound(String authored, Exception e) {
        if (WARNED_MAPPINGS.size() < MAX_WARNED_MAPPINGS && WARNED_MAPPINGS.add(authored)) {
            logger.warn("JSONPath mapping '{}' could not be evaluated with the caller's inputs and"
                    + " resolves to null ({})", authored, e.getClass().getSimpleName());
        } else {
            logger.debug("JSONPath mapping '{}' could not be evaluated with the caller's inputs"
                    + " ({})", authored, e.getClass().getSimpleName());
        }
    }

    /**
     * Log a warning the first time a mapping fails to evaluate. The set of mappings warned about
     * is bounded: past {@link #MAX_WARNED_MAPPINGS}, the failure is logged at debug level only.
     */
    static void warnOnce(String mapping, Exception e) {
        if (WARNED_MAPPINGS.size() < MAX_WARNED_MAPPINGS && WARNED_MAPPINGS.add(mapping)) {
            logger.warn("JSONPath mapping '{}' could not be evaluated and resolves to null: {}",
                    mapping, e.getMessage());
        } else {
            logger.debug("JSONPath mapping '{}' could not be evaluated: {}", mapping,
                    e.getMessage(), e);
        }
    }

    /**
     * Whether a JSONPath reads one value at most: no filter, wildcard, deep scan, slice or index
     * list. An expression that does not compile counts as definite.
     */
    static boolean isDefinitePath(String mapping) {
        if (mapping == null || mapping.isBlank()) {
            return true;
        }
        String m = mapping.trim();
        if (m.equals("$") || m.equals("$.")) {
            return true;
        }
        try {
            return JsonPath.isPathDefinite(m);
        } catch (Exception e) {
            try {
                return JsonPath.isPathDefinite(fixJsonPathWithSpaces(m));
            } catch (Exception e2) {
                return true;
            }
        }
    }

    /**
     * Why a JSONPath mapping does not compile, the way {@link #jsonPathFind} would read it
     * (including its retry in bracket notation for property names with spaces), or {@code null}
     * when it compiles.
     */
    public static String findCompileError(String mapping) {
        return findCompileError(mapping, true);
    }

    /**
     * Same as {@link #findCompileError(String)}, with or without the retry in bracket notation,
     * as {@link #jsonPathFind(JsonNode, String, boolean)} reads the mapping.
     */
    public static String findCompileError(String mapping, boolean retryWithBrackets) {
        if (mapping == null || mapping.isBlank()) {
            return null;
        }
        String m = mapping.trim();
        if (m.equals("$") || m.equals("$.")) {
            return null;
        }
        try {
            JsonPath.compile(m);
            return null;
        } catch (Exception e) {
            String fixed = retryWithBrackets ? fixJsonPathWithSpaces(m) : m;
            if (!fixed.equals(m)) {
                try {
                    JsonPath.compile(fixed);
                    return null;
                } catch (Exception e2) {
                    // Report the error of the expression as written
                }
            }
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    /**
     * Convert JSONPath expressions with spaces in property names to bracket notation. For example:
     * $.foo bar.baz becomes $['foo bar'].baz
     * 
     * @param mapping The JSONPath expression to fix
     * @return The fixed JSONPath expression with bracket notation for properties with spaces
     */
    public static String fixJsonPathWithSpaces(String mapping) {
        if (mapping == null || !mapping.contains(" ")) {
            return mapping;
        }

        // Pattern to match dot-notation properties that contain spaces (not already in brackets)
        // Matches: . followed by characters that aren't special chars but contain a space
        String result = mapping;

        // Replace patterns like .foo bar with .['foo bar']
        // Using regex to find dot followed by a property name with spaces
        result = result.replaceAll("\\.([^.\\[\\]]+\\s+[^.\\[\\]]*)(?=[\\].\\[$]|$)", ".['$1']");

        return result;
    }

    private static String readFully(Reader reader) throws IOException {
        StringWriter writer = new StringWriter();
        reader.transferTo(writer);
        return writer.toString();
    }

    private static Elements resolveHtmlTables(Document document, String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            return document.select("table");
        }

        Elements scoped = document.select(cssSelector);
        Elements tables = new Elements();
        for (Element element : scoped) {
            if ("table".equalsIgnoreCase(element.tagName())) {
                tables.add(element);
            } else {
                tables.addAll(element.select("table"));
            }
        }
        return tables;
    }

    private static List<String> extractHtmlHeaders(Element table) {
        return sanitizeHeaders(uniqueHeaders(headerGrid(table).columnNames()));
    }

    /**
     * The header levels that name the table's columns, laid out on a grid: those of the table's
     * own {@code thead}, else the ones the table's own rows start with.
     *
     * <p>A grouped table names its columns over several rows — {@code Region} next to a
     * {@code Sales} header that spans the two quarters below it — so the levels are read as a
     * whole rather than from the first row alone.</p>
     *
     * <p>Only the table's direct children are inspected. A {@code table} nested inside a cell is a
     * different table: its header rows belong to it, and must not name the outer columns.</p>
     */
    static HeaderGrid headerGrid(Element table) {
        for (Element thead : directChildren(table, "thead")) {
            HeaderGrid grid = headerLevels(directChildren(thead, "tr"));
            if (!grid.isEmpty()) {
                return grid;
            }
        }

        return headerLevels(tableRows(table));
    }

    /**
     * Read the header levels the given rows start with.
     *
     * <p>The first level is the first row that carries {@code th} cells, as it always was, even
     * when an empty corner {@code td} sits next to them. The rows right below it are read as
     * further levels only while all of this holds:</p>
     * <ul>
     *   <li>the levels above still call for one: a cell with text of the level just read spans
     *       several columns, so the columns it groups are named on the next row, or a cell spans rows
     *       that are not read yet;</li>
     *   <li>the row is made of {@code th} cells, beside blank corner {@code td} cells at most: a
     *       {@code td} with text is a row label, not a column name;</li>
     *   <li>each of its cells with text sits under one cell of the level above that spans several
     *       columns, the group it breaks down, or under blank cells only, such as a corner: a row
     *       such as {@code Europe} spanning {@code Country | Sales}, or {@code Team A} under
     *       {@code Name} alone, opens a section of the body instead;</li>
     *   <li>fewer than {@code MAX_HEADER_LEVELS} levels are read, since every level adds to the
     *       name of every column below it.</li>
     * </ul>
     */
    static HeaderGrid headerLevels(Elements candidates) {
        HeaderGrid grid = new HeaderGrid();

        for (Element candidate : candidates) {
            boolean hasHeaderCells = !directChildren(candidate, "th").isEmpty();

            if (grid.isEmpty()) {
                if (hasHeaderCells) {
                    grid.add(candidate, false);
                }
                continue;
            }

            if (grid.levels() >= MAX_HEADER_LEVELS || !grid.callsForLevel() || !hasHeaderCells
                    || hasTextDataCell(candidate) || !grid.add(candidate, true)) {
                break;
            }
        }

        return grid;
    }

    private static boolean hasTextDataCell(Element row) {
        for (Element cell : directChildren(row, "td")) {
            if (!cell.text().isBlank()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The header levels of a table laid out on a grid, honouring {@code colspan} and
     * {@code rowspan}: each position holds the cell that covers it.
     *
     * <p>A header cell spanning several columns names each of them: a group header such as
     * {@code <th colspan="2">Sales</th>} is what the columns below it have in common, so filling
     * only its first column would lose the level the table was built to carry. A cell spanning
     * several rows covers the same column on the rows below, and names it once.</p>
     *
     * <p>Every cell of a header row takes its column, a {@code td} corner as much as a {@code th},
     * so the columns after it stay aligned with the data rows. Only a row's own cells are laid
     * out, so a {@code table} nested inside a cell does not contribute cells to its host's grid.
     * The grid is at most {@code MAX_MERGED_CELL_SPAN} columns wide, the same bound a single span
     * has: a few wide header cells must not turn a small page into thousands of keys per row.</p>
     */
    static final class HeaderGrid {

        private final List<List<Element>> rows = new ArrayList<>();
        private Map<Integer, Element> covering = new HashMap<>();
        private Map<Integer, Integer> coveredRowsLeft = new HashMap<>();
        private boolean groupsColumns;
        private final Map<Element, Boolean> blankCells = new IdentityHashMap<>();

        boolean isEmpty() {
            return rows.isEmpty();
        }

        int levels() {
            return rows.size();
        }

        /** Whether the levels read so far still leave a column to break down or a rowspan open. */
        boolean callsForLevel() {
            return groupsColumns || !coveredRowsLeft.isEmpty();
        }

        /**
         * Lay the row out below the levels read so far.
         *
         * @param mustNest whether each of the row's cells with text must sit under one group cell
         *     of the level above; when one does not, the row is left out and the grid is unchanged
         * @return whether the row was added
         */
        boolean add(Element row, boolean mustNest) {
            List<Element> above = rows.isEmpty() ? List.of() : rows.get(rows.size() - 1);
            Map<Integer, Element> nextCovering = new HashMap<>(covering);
            Map<Integer, Integer> nextRowsLeft = new HashMap<>(coveredRowsLeft);
            List<Element> columns = new ArrayList<>();
            boolean spansColumns = false;
            int column = 0;

            for (Element cell : rowCells(row)) {
                column = cover(columns, column, nextCovering, nextRowsLeft);
                if (column >= MAX_MERGED_CELL_SPAN) {
                    break;
                }

                int columnSpan = Math.min(spanOf(cell, "colspan"), MAX_MERGED_CELL_SPAN - column);
                int rowSpan = spanOf(cell, "rowspan");

                boolean blank = isBlank(cell);
                if (mustNest && !blank && !sitsUnderAGroup(above, column, columnSpan)) {
                    return false;
                }

                for (int i = 0; i < columnSpan; i++) {
                    columns.add(cell);
                    if (rowSpan > 1) {
                        nextCovering.put(column + i, cell);
                        nextRowsLeft.put(column + i, rowSpan - 1);
                    }
                }

                // a blank cell groups nothing: a spacer row does not call for another level
                spansColumns |= columnSpan > 1 && !blank;
                column += columnSpan;
            }

            // a short header row can end before a column that a rowspan still covers
            cover(columns, column, nextCovering, nextRowsLeft);

            rows.add(columns);
            covering = nextCovering;
            coveredRowsLeft = nextRowsLeft;
            groupsColumns = spansColumns;
            return true;
        }

        /**
         * Fill every column a {@code rowspan} from a level above still covers with that cell, so
         * the cells that follow stay in their own column.
         *
         * @return the first column not covered by a rowspan
         */
        private static int cover(List<Element> columns, int column,
                Map<Integer, Element> covering, Map<Integer, Integer> rowsLeft) {
            while (rowsLeft.getOrDefault(column, 0) > 0) {
                columns.add(covering.get(column));

                int left = rowsLeft.get(column) - 1;
                if (left == 0) {
                    rowsLeft.remove(column);
                    covering.remove(column);
                } else {
                    rowsLeft.put(column, left);
                }

                column++;
            }
            return column;
        }

        /**
         * Whether the columns from {@code column} on, {@code columnSpan} of them, sit under what a
         * cell with text can name on the next level: one cell of the level above that spans
         * several columns, the group this cell breaks down, or only blank cells, such as a corner,
         * that leave those columns without a name yet.
         */
        private boolean sitsUnderAGroup(List<Element> above, int column, int columnSpan) {
            if (column + columnSpan > above.size()) {
                return false;
            }

            boolean allBlank = true;
            Element group = above.get(column);
            boolean oneCell = true;
            for (int i = 0; i < columnSpan; i++) {
                Element cell = above.get(column + i);
                allBlank &= isBlank(cell);
                oneCell &= cell == group;
            }
            if (allBlank) {
                return true;
            }
            if (!oneCell) {
                return false;
            }

            int groupWidth = 0;
            for (Element cell : above) {
                if (cell == group) {
                    groupWidth++;
                }
            }
            return groupWidth > 1;
        }

        private boolean isBlank(Element cell) {
            return blankCells.computeIfAbsent(cell, c -> c.text().isBlank());
        }

        /**
         * One name per column: the text of the cells that cover it, from the topmost level down,
         * joined with a space. A cell spanning several levels is named once, a blank cell adds
         * nothing, and a name is cut at {@code MAX_HEADER_NAME_LENGTH} characters.
         *
         * <p>A flat table keeps its single level as it is, so {@code Name|Price|Stock} stays three
         * names. A grouped one carries both levels, so the quarter under a {@code Sales} group
         * reads {@code Sales Q1}, the way the table meant it.</p>
         */
        List<String> columnNames() {
            int columnCount = 0;
            for (List<Element> row : rows) {
                columnCount = Math.max(columnCount, row.size());
            }

            Map<Element, String> texts = new IdentityHashMap<>();
            List<String> names = new ArrayList<>();
            for (int column = 0; column < columnCount; column++) {
                List<String> levels = new ArrayList<>();
                Element previous = null;
                for (List<Element> row : rows) {
                    Element cell = column < row.size() ? row.get(column) : null;
                    if (cell != null && cell != previous) {
                        String text = texts.computeIfAbsent(cell,
                                c -> capHeaderName(c.text().trim()));
                        if (!text.isEmpty()) {
                            levels.add(text);
                        }
                    }
                    previous = cell;
                }
                names.add(capHeaderName(String.join(" ", levels)));
            }

            // one wide cell names up to MAX_MERGED_CELL_SPAN columns: share a total budget
            long total = 0;
            for (String name : names) {
                total += name.length();
            }
            if (total > MAX_HEADER_NAMES_TOTAL_LENGTH) {
                int share = Math.max(MIN_HEADER_NAME_SHARE,
                        MAX_HEADER_NAMES_TOTAL_LENGTH / Math.max(1, names.size()));
                names.replaceAll(name -> cut(name, share));
            }
            return names;
        }

        private static String capHeaderName(String name) {
            return cut(name, MAX_HEADER_NAME_LENGTH);
        }

        /** Cut the name at {@code length} characters, never inside a surrogate pair. */
        private static String cut(String name, int length) {
            if (name.length() <= length) {
                return name;
            }
            int end = Character.isHighSurrogate(name.charAt(length - 1)) ? length - 1 : length;
            return name.substring(0, end).trim();
        }
    }

    /** The row's own {@code th} and {@code td} cells, in document order. */
    private static List<Element> rowCells(Element row) {
        List<Element> cells = new ArrayList<>();
        for (Element child : row.children()) {
            String name = child.normalName();
            if (name.equals("th") || name.equals("td")) {
                cells.add(child);
            }
        }
        return cells;
    }

    /**
     * Make the header names distinct, since each one becomes the key of every row object and a
     * repeated key keeps only the value written last. A name that a column of its own already took
     * is numbered: {@code Sales}, {@code Sales 2}, {@code Sales 3}. The number skips a name that
     * another column already carries, so {@code Amount}, {@code Amount 2}, {@code Amount} reads
     * {@code Amount}, {@code Amount 2}, {@code Amount 3}.
     *
     * <p>Each name resumes its numbering where it stopped, so the work stays linear in the number
     * of columns however often one name repeats.</p>
     */
    static List<String> uniqueHeaders(List<String> headers) {
        Set<String> taken = new HashSet<>(headers);
        Set<String> used = new HashSet<>();
        Map<String, Integer> nextNumber = new HashMap<>();
        List<String> unique = new ArrayList<>();

        for (String header : headers) {
            if (header.isBlank() || used.add(header)) {
                unique.add(header);
                continue;
            }

            int number = nextNumber.getOrDefault(header, 2);
            while (taken.contains(header + " " + number) || used.contains(header + " " + number)) {
                number++;
            }
            String numbered = header + " " + number;
            nextNumber.put(header, number + 1);
            used.add(numbered);
            unique.add(numbered);
        }

        return unique;
    }

    private static List<List<String>> extractHtmlRows(Element table, List<String> headers) {
        Elements rowElements = new Elements();
        for (Element body : directChildren(table, "tbody")) {
            rowElements.addAll(directChildren(body, "tr"));
        }
        if (rowElements.isEmpty()) {
            rowElements = tableRows(table);
        }

        List<Element> dataRows = new ArrayList<>();
        for (Element rowElement : rowElements) {
            // Skip any row whose own cells are headers — it is a header row. A header row of a
            // nested table is not this row's: it lives in a cell, not among this row's children.
            if (!directChildren(rowElement, "th").isEmpty()) {
                continue;
            }

            if (directChildren(rowElement, "td").isEmpty()) {
                continue;
            }

            dataRows.add(rowElement);
        }

        return expandMergedCells(dataRows, headers.size());
    }

    /**
     * Lay the data rows out on a grid, honouring {@code rowspan} and {@code colspan}.
     *
     * <p>Without this, a merged cell makes its row one cell shorter than the header row, and every
     * value after it is written under its left neighbour's header. A cell spanning several rows
     * keeps its value on every row and column it covers, so each row stays self-describing. A cell
     * spanning several columns fills its first column and leaves the rest of its span empty: the
     * value covers the merged block as a whole, and copying it into each column would invent
     * per-column data that is not there.</p>
     *
     * <p>Nothing past the last header is kept, which is what {@code mapRowsToTable} would drop
     * anyway; clamping each span to the columns left keeps an oversized attribute from allocating a
     * grid proportional to the attribute value rather than to the table.</p>
     *
     * <p>Only a row's own {@code td} children are laid out, so a {@code table} nested inside a cell
     * does not contribute cells to its host's grid.</p>
     *
     * @param dataRows the data rows, in document order
     * @param columnCount the number of columns the header row defines
     * @return one list of cell texts per row, each already positioned on the grid
     */
    static List<List<String>> expandMergedCells(List<Element> dataRows, int columnCount) {
        List<List<String>> grid = new ArrayList<>();
        Map<Integer, String> coveredValue = new HashMap<>();
        Map<Integer, Integer> coveredRowsLeft = new HashMap<>();

        for (Element rowElement : dataRows) {
            List<String> values = new ArrayList<>();
            int column = 0;

            for (Element cell : directChildren(rowElement, "td")) {
                column = fillCoveredColumns(values, column, columnCount, coveredValue, coveredRowsLeft);
                if (column >= columnCount) {
                    // every header column is filled: the remaining cells would be dropped anyway
                    break;
                }

                String value = cell.text().trim();
                int columnSpan = Math.min(spanOf(cell, "colspan"), columnCount - column);
                int rowSpan = spanOf(cell, "rowspan");

                for (int i = 0; i < columnSpan; i++) {
                    values.add(i == 0 ? value : "");
                }

                if (rowSpan > 1) {
                    for (int i = 0; i < columnSpan; i++) {
                        coveredValue.put(column + i, i == 0 ? value : "");
                        coveredRowsLeft.put(column + i, rowSpan - 1);
                    }
                }

                column += columnSpan;
            }

            // A short row can end before a column that a previous row still covers.
            fillCoveredColumns(values, column, columnCount, coveredValue, coveredRowsLeft);
            grid.add(values);
        }

        return grid;
    }

    /**
     * Append the values carried down from a {@code rowspan} that occupy {@code column} onwards.
     *
     * @return the first column not covered by a rowspan
     */
    private static int fillCoveredColumns(List<String> values, int column, int columnCount,
            Map<Integer, String> coveredValue, Map<Integer, Integer> coveredRowsLeft) {
        while (column < columnCount && coveredRowsLeft.getOrDefault(column, 0) > 0) {
            values.add(coveredValue.get(column));

            int rowsLeft = coveredRowsLeft.get(column) - 1;
            if (rowsLeft == 0) {
                coveredRowsLeft.remove(column);
                coveredValue.remove(column);
            } else {
                coveredRowsLeft.put(column, rowsLeft);
            }

            column++;
        }
        return column;
    }

    /**
     * Read a span attribute, treating anything that is not a positive number as no span.
     *
     * @param cell the cell holding the attribute
     * @param attribute {@code colspan} or {@code rowspan}
     * @return the span, or 1 when the attribute is absent, not a number, or not positive
     */
    private static int spanOf(Element cell, String attribute) {
        String raw = cell.attr(attribute).trim();
        if (raw.isEmpty()) {
            return 1;
        }

        try {
            int span = Integer.parseInt(raw);
            if (span < 1) {
                return 1;
            }
            return Math.min(span, MAX_MERGED_CELL_SPAN);
        } catch (NumberFormatException nfe) {
            return 1;
        }
    }

    /**
     * The table's own rows, in document order: {@code tr} children of the table itself plus those
     * of its own {@code thead}/{@code tbody}/{@code tfoot}. Rows of a nested table are excluded.
     */
    private static Elements tableRows(Element table) {
        Elements rows = new Elements();
        for (Element section : table.children()) {
            String tag = section.normalName();
            if ("tr".equals(tag)) {
                rows.add(section);
            } else if ("thead".equals(tag) || "tbody".equals(tag) || "tfoot".equals(tag)) {
                rows.addAll(directChildren(section, "tr"));
            }
        }
        return rows;
    }

    /**
     * The children of {@code parent} whose tag is {@code tagName}. Selecting by child rather than
     * by descendant keeps a nested {@code table}'s rows and cells out of its host table's shape.
     */
    private static Elements directChildren(Element parent, String tagName) {
        Elements children = new Elements();
        if (parent == null) {
            return children;
        }

        for (Element child : parent.children()) {
            if (tagName.equals(child.normalName())) {
                children.add(child);
            }
        }

        return children;
    }

    private static ArrayNode extractTablesFromAst(Node document, ObjectMapper mapper) {
        ArrayNode tables = mapper.createArrayNode();

        for (Node node = document.getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof TableBlock table) {
                List<String> headers = new ArrayList<>();
                List<List<String>> rows = new ArrayList<>();

                for (Node child = table.getFirstChild(); child != null;
                        child = child.getNext()) {
                    if (child instanceof TableHead) {
                        Node headerRow = child.getFirstChild();
                        if (headerRow instanceof TableRow) {
                            for (Node cell = headerRow.getFirstChild(); cell != null;
                                    cell = cell.getNext()) {
                                if (cell instanceof TableCell) {
                                    headers.add(collectText(cell).trim());
                                }
                            }
                        }
                    } else if (child instanceof TableBody) {
                        for (Node row = child.getFirstChild(); row != null;
                                row = row.getNext()) {
                            if (row instanceof TableRow) {
                                List<String> values = new ArrayList<>();
                                for (Node cell = row.getFirstChild(); cell != null;
                                        cell = cell.getNext()) {
                                    if (cell instanceof TableCell) {
                                        values.add(collectText(cell).trim());
                                    }
                                }
                                rows.add(values);
                            }
                        }
                    }
                }

                List<String> sanitized = sanitizeHeaders(headers);
                if (!sanitized.isEmpty()) {
                    tables.add(mapRowsToTable(sanitized, rows, mapper));
                }
            }
        }

        return tables;
    }

    private static ArrayNode extractSectionsFromAst(Node document, ObjectMapper mapper,
            String sectionFilter) {
        ArrayNode sections = mapper.createArrayNode();

        String currentHeading = null;
        int currentLevel = 0;
        List<Node> currentContentNodes = new ArrayList<>();

        for (Node node = document.getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof Heading heading) {
                if (currentHeading != null && matchesSectionFilter(currentHeading, sectionFilter)) {
                    sections.add(createSectionNode(currentHeading, currentLevel,
                            collectContentText(currentContentNodes), mapper));
                }
                currentHeading = collectText(heading).trim();
                currentLevel = heading.getLevel();
                currentContentNodes = new ArrayList<>();
            } else if (currentHeading != null && !(node instanceof TableBlock)) {
                currentContentNodes.add(node);
            }
        }

        if (currentHeading != null && matchesSectionFilter(currentHeading, sectionFilter)) {
            sections.add(createSectionNode(currentHeading, currentLevel,
                    collectContentText(currentContentNodes), mapper));
        }

        return sections;
    }

    private static boolean matchesSectionFilter(String heading, String sectionFilter) {
        return sectionFilter == null || sectionFilter.isBlank()
                || heading.startsWith(sectionFilter);
    }

    private static String collectText(Node node) {
        StringBuilder sb = new StringBuilder();
        node.accept(new AbstractVisitor() {
            @Override
            public void visit(Text text) {
                sb.append(text.getLiteral());
            }

            @Override
            public void visit(Code code) {
                sb.append(code.getLiteral());
            }

            @Override
            public void visit(SoftLineBreak softLineBreak) {
                sb.append(' ');
            }

            @Override
            public void visit(HardLineBreak hardLineBreak) {
                sb.append('\n');
            }
        });
        return sb.toString();
    }

    private static String collectContentText(List<Node> nodes) {
        StringBuilder sb = new StringBuilder();

        for (Node node : nodes) {
            String text = collectText(node).trim();
            if (!text.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }

        return sb.toString().trim();
    }

    private static ObjectNode createSectionNode(String heading, int level, String content,
            ObjectMapper mapper) {
        ObjectNode section = mapper.createObjectNode();
        section.put("heading", heading);
        section.put("level", level);
        section.put("content", content);
        return section;
    }

    private static ArrayNode mapRowsToTable(List<String> headers, List<List<String>> rows,
            ObjectMapper mapper) {
        ArrayNode table = mapper.createArrayNode();

        for (List<String> row : rows) {
            ObjectNode rowObject = mapper.createObjectNode();
            for (int i = 0; i < headers.size(); i++) {
                String value = i < row.size() ? row.get(i) : "";
                rowObject.put(headers.get(i), value);
            }
            table.add(rowObject);
        }

        return table;
    }

    private static List<String> sanitizeHeaders(List<String> rawHeaders) {
        List<String> headers = new ArrayList<>();
        for (String rawHeader : rawHeaders) {
            String header = rawHeader == null ? "" : rawHeader.trim();
            headers.add(header);
        }

        if (headers.stream().allMatch(h -> h == null || h.isBlank())) {
            return List.of();
        }

        return headers;
    }

    private static MarkdownDocumentParts splitMarkdownFrontMatter(String markdown, ObjectMapper mapper)
            throws IOException {
        ObjectNode frontMatter = mapper.createObjectNode();
        String body = markdown;

        if (markdown.startsWith("---\n")) {
            int endIndex = markdown.indexOf("\n---\n", 4);
            if (endIndex > -1) {
                String yamlBlock = markdown.substring(4, endIndex).trim();
                body = markdown.substring(endIndex + 5);

                if (!yamlBlock.isBlank()) {
                    JsonNode parsed = IkanosMappers.yaml().readTree(yamlBlock);
                    if (parsed != null && parsed.isObject()) {
                        frontMatter = (ObjectNode) parsed;
                    }
                }
            }
        }

        return new MarkdownDocumentParts(frontMatter, body);
    }

    private record MarkdownDocumentParts(ObjectNode frontMatter, String body) {
    }
}
