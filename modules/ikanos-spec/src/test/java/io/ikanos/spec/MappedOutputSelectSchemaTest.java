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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/**
 * Schema tests for {@code select} on mapped outputs, and for an output object without
 * properties read by its mapping (#1104).
 */
class MappedOutputSelectSchemaTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = MappedOutputSelectSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(IkanosMappers.json().readTree(in));
        }
    }

    @Test
    void validateShouldAcceptAnObjectWithoutPropertiesSelectedByItsMapping() throws Exception {
        assertEquals(List.of(), errors("""
                - type: object
                  mapping: "$.invoices[?(@.number == {{number}})]"
                  select: single
                """));
    }

    @Test
    void validateShouldAcceptSelectOnAScalarAndInsideProperties() throws Exception {
        assertEquals(List.of(), errors("""
                - type: object
                  properties:
                    total:
                      type: number
                      mapping: "$.invoices[?(@.number == {{number}})].total"
                      select: first
                """));
    }

    @Test
    void validateShouldAcceptSelectBesideASchema() throws Exception {
        assertEquals(List.of(), errors("""
                - schema: invoice
                  mapping: "$.invoices[?(@.number == {{number}})]"
                  select: single
                """));
    }

    @Test
    void validateShouldRejectAnUnknownSelect() throws Exception {
        assertFalse(errors("""
                - type: object
                  mapping: "$.invoices"
                  select: any
                """).isEmpty());
    }

    @Test
    void validateShouldRejectAnObjectWithoutPropertiesOrMapping() throws Exception {
        assertFalse(errors("""
                - type: object
                  select: first
                """).isEmpty());
    }

    private static List<Error> errors(String outputs) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "https://api.example.com"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: billing
                      definitions:
                        schemas:
                          invoice: { type: object }
                      tools:
                        find-invoice:
                          description: "Find the invoice whose number is the one given."
                          inputParameters:
                            number: { type: string, description: "Invoice number." }
                          call: lago.list-invoices
                          outputParameters:
                %s""".formatted(IKANOS, outputs.indent(12));
        return schema.validate(IkanosMappers.yaml().readTree(yaml));
    }
}
