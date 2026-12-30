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
package io.ikanos.spec.consumes.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
import io.ikanos.spec.consumes.ClientSpecTypes;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Keeps the schema and the runtime model of {@code consumes: type: file} (#74) in step: a valid
 * entry passes the schema and deserializes to {@link FileClientSpec} with every field, and the
 * schema refuses what a file has no use for (HTTP-only inputs, authentication, form bodies).
 */
class FileClientSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = FileClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose file adapter has the given entry-level YAML and one resource. */
    private static String capability(String adapter, String operation) {
        return """
                ikanos: "%s"
                info:
                  title: "File client"
                  description: "File client schema test"
                capability:
                  consumes:
                    - type: file
                      namespace: catalog-files
                      location: "file:///./data/catalog"
                %s
                      resources:
                        products:
                          path: "products-{{region}}.csv"
                          operations:
                            read-products:
                %s
                  exposes:
                    - type: mcp
                      namespace: catalog-tools
                      port: 3001
                      tools:
                        read-products:
                          description: "Products of one region"
                          inputParameters:
                            region: { type: string, required: true, description: "Region" }
                          call: "catalog-files.read-products"
                """.formatted(IKANOS, adapter.indent(6).stripTrailing(),
                operation.indent(14).stripTrailing());
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(JSON.valueToTree(YAML.readTree(yaml)));
    }

    private static final String ADAPTER = """
            description: "Nightly catalog export."
            maxSize: "20MiB"
            cache:
              refresh: ttl
              ttl: PT5M
            """;

    private static final String READ = """
            description: "Read the products of one region."
            outputRawFormat: csv
            charset: windows-1252
            maxSize: "5MiB"
            delimited:
              separator: ";"
            inputParameters:
              region: { in: path }
            outputParameters:
              first-sku:
                type: string
                value: "$[0].sku"
            """;

    @Test
    void schemaShouldAcceptAReadOperation() throws Exception {
        List<Error> errors = validate(capability(ADAPTER, READ));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void deserializationShouldCarryEveryField() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(ADAPTER, READ), IkanosSpec.class);

        FileClientSpec file = assertInstanceOf(FileClientSpec.class,
                spec.getCapability().getConsumes().get(0));
        FileOperationSpec op = file.getResources().get("products").getOperations()
                .get("read-products");
        assertEquals("file:///./data/catalog", file.getLocation());
        assertEquals("20MiB", file.getMaxSize());
        assertEquals("ttl", file.getCache().getRefresh());
        assertEquals("PT5M", file.getCache().getTtl());
        assertEquals("read-products", op.getName());
        assertEquals("read", op.effectiveAction());
        assertEquals("csv", op.getOutputRawFormat());
        assertEquals("windows-1252", op.getCharset());
        assertEquals(";", op.getDelimited().getSeparator());
        assertEquals("5MiB", op.getMaxSize());
        assertEquals("region", op.getInputParameters().get(0).getName());
        assertEquals("products", op.getParentResource().getName());
    }

    @Test
    void schemaShouldAcceptAWriteWithAJsonBody() throws Exception {
        String write = """
                action: write
                body:
                  type: json
                  data: { sku: "{{sku}}" }
                """;

        List<Error> errors = validate(capability("", write));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseAWriteWithoutABody() throws Exception {
        assertFalse(validate(capability("", "action: append\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseABodyOnARead() throws Exception {
        String read = """
                body: "{{content}}"
                """;

        assertFalse(validate(capability("", read)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAFormBody() throws Exception {
        String write = """
                action: write
                body:
                  type: formUrlEncoded
                  data: { sku: "{{sku}}" }
                """;

        assertFalse(validate(capability("", write)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAQueryInput() throws Exception {
        String read = """
                inputParameters:
                  region: { in: query }
                """;

        assertFalse(validate(capability("", read)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAuthentication() throws Exception {
        String adapter = """
                authentication:
                  type: bearer
                  token: "{{TOKEN}}"
                """;

        assertFalse(validate(capability(adapter, "action: read\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAGlobOutsideAList() throws Exception {
        assertFalse(validate(capability("", "glob: \"*.csv\"\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseATtlWithoutTheTtlPolicy() throws Exception {
        String adapter = """
                cache:
                  ttl: PT5M
                """;

        assertFalse(validate(capability(adapter, "action: read\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseALocationThatIsNotAFileUri() throws Exception {
        String yaml = capability("", "action: read\n")
                .replace("file:///./data/catalog", "https://files.example.com");

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void clientSpecTypesShouldResolveTheFileType() {
        assertEquals(FileClientSpec.class, ClientSpecTypes.resolve("file"));
    }

    @Test
    void referenceExampleShouldValidateAgainstSchema() throws Exception {
        String resource = "schemas/examples/capability-file-client.yml";
        try (InputStream in = FileClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertNotNull(in, resource + " must be on the classpath");
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            List<Error> errors = validate(yaml);
            assertTrue(errors.isEmpty(), "reference example must validate: " + errors);
            assertInstanceOf(FileClientSpec.class, YAML.readValue(yaml, IkanosSpec.class)
                    .getCapability().getConsumes().get(0));
        }
    }
}
