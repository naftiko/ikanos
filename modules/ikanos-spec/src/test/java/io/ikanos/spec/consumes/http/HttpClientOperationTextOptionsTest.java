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
package io.ikanos.spec.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.DelimitedSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The {@code delimited} and {@code charset} options of a consumed HTTP operation (#74): the schema
 * accepts them, and they deserialize onto {@link HttpClientOperationSpec}.
 */
class HttpClientOperationTextOptionsTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = HttpClientOperationTextOptionsTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String capability(String options) {
        return """
                ikanos: "%s"
                info:
                  title: "Delimited options"
                  description: "Delimited options schema test"
                capability:
                  consumes:
                    - type: http
                      namespace: exports
                      baseUri: "https://exports.example.com"
                      resources:
                        products:
                          path: "/products.csv"
                          operations:
                            read-products:
                              method: GET
                              outputRawFormat: csv
                %s
                  exposes:
                    - type: mcp
                      namespace: exports-tools
                      port: 3001
                      tools:
                        read-products:
                          description: "Products"
                          call: "exports.read-products"
                """.formatted(IKANOS, options.indent(14).stripTrailing());
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(JSON.valueToTree(YAML.readTree(yaml)));
    }

    private static final String OPTIONS = """
            charset: windows-1252
            delimited:
              separator: ";"
              quote: none
              escape: "\\\\"
              columns: [sku, name]
              skipLines: 2
              comment: "#"
              trim: true
              nullValue: ""
              skipEmptyLines: false
            """;

    @Test
    void schemaShouldAcceptTheDelimitedAndCharsetOptions() throws Exception {
        List<Error> errors = validate(capability(OPTIONS));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseASeparatorOfMoreThanOneCharacter() throws Exception {
        List<Error> errors = validate(capability("""
                delimited:
                  separator: "||"
                """));

        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownDelimitedOption() throws Exception {
        List<Error> errors = validate(capability("""
                delimited:
                  delimiter: ";"
                """));

        assertFalse(errors.isEmpty());
    }

    @Test
    void deserializationShouldCarryTheOptionsOntoTheOperation() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(OPTIONS), IkanosSpec.class);
        HttpClientSpec client = (HttpClientSpec) spec.getCapability().getConsumes().get(0);
        HttpClientOperationSpec op = client.getResources().get("products").getOperations()
                .get("read-products");
        DelimitedSpec dialect = op.getDelimited();

        assertEquals("windows-1252", op.getCharset());
        assertEquals(";", dialect.getSeparator());
        assertEquals(List.of("sku", "name"), dialect.getColumns());
        assertEquals(2, dialect.getSkipLines());
        assertEquals("", dialect.getNullValue());
        assertEquals(Boolean.FALSE, dialect.getSkipEmptyLines());
    }
}
