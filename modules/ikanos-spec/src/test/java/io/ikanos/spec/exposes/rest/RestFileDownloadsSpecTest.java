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
package io.ikanos.spec.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The {@code files} block of a REST adapter and the {@code download} block of an operation
 * (#1206): schema validation and the spec model.
 */
class RestFileDownloadsSpecTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = RestFileDownloadsSpecTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String capability(String files, String download) {
        return """
                ikanos: "%s"
                info:
                  display: "Files"
                  description: "REST files test"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "exports"
                      baseUri: "https://api.exports.test"
                      resources:
                        exports:
                          path: "/exports"
                          operations:
                            export:
                              method: "POST"
                  exposes:
                    - type: "rest"
                      namespace: "exports-api"
                      port: 3001
                %s
                      resources:
                        exports:
                          path: "/exports"
                          operations:
                            export-orders:
                              method: "POST"
                              call: "exports.export"
                %s
                """.formatted(IKANOS, files.indent(6).stripTrailing(),
                download.indent(14).stripTrailing());
    }

    private static List<Error> validate(String files, String download) throws Exception {
        return schema.validate(YAML.readTree(capability(files, download)));
    }

    @Test
    void schemaShouldAcceptAllowedOriginsAndADownloadUrl() throws Exception {
        List<Error> errors = validate("""
                files:
                  allowedOrigins:
                    - "https://bucket.example.org"
                """, """
                download:
                  url: url
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldRequireTheDownloadUrl() throws Exception {
        assertFalse(validate("", "download: {}").isEmpty());
    }

    @Test
    void schemaShouldRejectTheMcpOnlyDownloadFields() throws Exception {
        assertFalse(validate("", """
                download:
                  url: url
                  size: size
                """).isEmpty());
    }

    @Test
    void schemaShouldRejectTheMcpOnlyFileSettings() throws Exception {
        assertFalse(validate("""
                files:
                  uploads:
                    maxInlineBytes: 1MiB
                """, "").isEmpty());
        assertFalse(validate("""
                files:
                  downloads:
                    inlineThreshold: 1MiB
                """, "").isEmpty());
    }

    @Test
    void schemaShouldRejectAnAllowedOriginWithAPath() throws Exception {
        assertFalse(validate("""
                files:
                  allowedOrigins:
                    - "https://bucket.example.org/objects"
                """, "").isEmpty());
    }

    @Test
    void specShouldReadTheFilesAndDownloadBlocks() throws Exception {
        IkanosSpec spec = YAML.readValue(capability("""
                files:
                  allowedOrigins:
                    - "https://bucket.example.org"
                """, """
                download:
                  url: signed-url
                """), IkanosSpec.class);

        RestServerSpec rest = (RestServerSpec) spec.getCapability().getExposes().get(0);
        assertEquals(List.of("https://bucket.example.org"), rest.getFiles().getAllowedOrigins());
        assertEquals("signed-url", rest.getResources().get("exports").getOperations()
                .get("export-orders").getDownload().getUrl());
    }
}
