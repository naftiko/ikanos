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
package io.ikanos.spec.consumes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.consumes.oas.OasClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

/** Keeps the schema and the runtime model of {@code resiliency.retry} in step (#384). */
class ResiliencySchemaValidationTest {

    private static final ObjectMapper YAML = IkanosMappers.yaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String RETRY = "{ retry: { maxAttempts: 3 } }";

    private static final String HTTP = """
                - type: http
                  namespace: aria
                  baseUri: https://aria.example.com/fhir
                  resiliency: %s
                  resources:
                    patients:
                      path: /Patient
                      operations:
                        find: { method: GET }
            """;
    private static final String OAS = """
                - type: oas
                  namespace: aria
                  spec: ./aria.yaml
                  resiliency: %s
                  operations:
                    find: { idempotent: true }
            """;
    private static final String MCP = """
                - type: mcp
                  namespace: aria
                  endpoint: https://aria.example.com/mcp
                  resiliency: %s
                  tools:
                    find: { description: Find., hints: { readOnly: true } }
            """;
    private static final String GRPC = """
                - type: grpc
                  namespace: aria
                  endpoint: https://aria.example.com
                  descriptorSet: ./aria.binpb
                  service: aria.Patients
                  resiliency: %s
                  procedures:
                    find: { description: Find., rpc: Find, idempotent: true }
            """;
    private static final String GRAPHQL = """
                - type: graphql
                  namespace: aria
                  endpoint: https://aria.example.com/graphql
                  resiliency: %s
                  operations:
                    find: { description: Find., document: "{ me }", idempotent: true }
            """;
    private static final String SMITHY = """
                - type: smithy
                  namespace: aria
                  baseUri: https://aria.example.com
                  model: ./aria.smithy
                  service: "aria#Patients"
                  resiliency: %s
                  operations:
                    find: { description: Find., operation: Find, idempotent: true }
            """;
    private static final String SQL = """
                - type: sql
                  namespace: aria
                  connection: { url: "jdbc:h2:mem:aria" }
                  resiliency: %s
                  procedures:
                    find: { description: Find., statement: "SELECT 1" }
            """;

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = ResiliencySchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(IkanosMappers.json().readTree(in));
        }
    }

    private static String capability(String consumes, String resiliency) {
        return """
            ikanos: "%s"
            capability:
              consumes:
            """.formatted(IKANOS) + consumes.formatted(resiliency) + """
              exposes:
                - type: mcp
                  namespace: tools
                  port: 3001
                  tools:
                    find:
                      description: Find.
                      call: aria.patients.find
            """;
    }

    private static List<Error> validate(String consumes, String resiliency) {
        return schema.validate(YAML.readTree(capability(consumes, resiliency)));
    }

    @ParameterizedTest
    @ValueSource(strings = {HTTP, OAS, MCP, GRPC, GRAPHQL, SMITHY})
    void schemaShouldAcceptRetry(String consumes) {
        assertEquals(List.of(), validate(consumes, RETRY));
    }

    @Test
    void schemaShouldRefuseRetryOnAnAdapterWithoutIt() {
        List<Error> errors = validate(SQL, RETRY);

        assertTrue(errors.toString().contains("resiliency"), errors.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{ retry: {} }", "{ retry: { maxAttempts: 1 } }",
        "{ retry: { maxAttempts: 6 } }", "{ retry: { maxAttempts: 2.5 } }",
        "{ retry: { maxAttempts: 3, delay: 1 } }",
        "{ retry: { maxAttempts: 3 }, circuitBreaker: {} }"})
    void schemaShouldRefuseAnotherShape(String resiliency) {
        assertFalse(validate(HTTP, resiliency).isEmpty());
    }

    @Test
    void runtimeShouldReadRetryAndWriteItBack() {
        IkanosSpec spec = YAML.readValue(capability(HTTP, RETRY), IkanosSpec.class);
        HttpClientSpec http = assertInstanceOf(HttpClientSpec.class,
                spec.getCapability().getConsumes().get(0));

        assertEquals(3, http.getResiliency().getRetry().getMaxAttempts());
        // An import deep-copies its entry through YAML
        assertEquals(3, YAML.readValue(YAML.writeValueAsString(http), HttpClientSpec.class)
                .getResiliency().getRetry().getMaxAttempts());
    }

    @Test
    void runtimeShouldReadRetryAndIdempotentOnOas() {
        IkanosSpec spec = YAML.readValue(capability(OAS, RETRY), IkanosSpec.class);
        OasClientSpec oas = assertInstanceOf(OasClientSpec.class,
                spec.getCapability().getConsumes().get(0));

        assertEquals(3, oas.getResiliency().getRetry().getMaxAttempts());
        assertEquals(Boolean.TRUE, oas.getOperations().get("find").getIdempotent());
    }

    @Test
    void runtimeShouldReadRetryOnMcpAndWriteItBack() {
        IkanosSpec spec = YAML.readValue(capability(MCP, RETRY), IkanosSpec.class);
        McpClientSpec mcp = assertInstanceOf(McpClientSpec.class,
                spec.getCapability().getConsumes().get(0));

        assertEquals(3, mcp.getResiliency().getRetry().getMaxAttempts());
        assertEquals(3, YAML.readValue(YAML.writeValueAsString(mcp), McpClientSpec.class)
                .getResiliency().getRetry().getMaxAttempts());
    }

    @ParameterizedTest
    @ValueSource(strings = {GRPC, GRAPHQL, SMITHY})
    void runtimeShouldReadRetryAndIdempotentOnAContract(String consumes) {
        ContractClientSpec read = assertInstanceOf(ContractClientSpec.class,
                YAML.readValue(capability(consumes, RETRY), IkanosSpec.class).getCapability()
                        .getConsumes().get(0));
        ContractClientSpec copy = (ContractClientSpec) YAML.readValue(
                YAML.writeValueAsString(read), ClientSpec.class);

        assertEquals(3, copy.getResiliency().getRetry().getMaxAttempts());
        assertEquals(Boolean.TRUE, copy.operations().get("find").getIdempotent());
    }

    @Test
    void sqlShouldTakeIdempotentWithoutRetry() {
        String sql = SQL.replaceFirst(" *resiliency: %s\n", "")
                .replace("statement:", "idempotent: true, statement:");

        assertEquals(List.of(), validate(sql, RETRY));
        SqlClientSpec read = assertInstanceOf(SqlClientSpec.class,
                YAML.readValue(capability(sql, RETRY), IkanosSpec.class).getCapability()
                        .getConsumes().get(0));
        assertEquals(Boolean.TRUE, read.getProcedures().get("find").getIdempotent());
    }

    @Test
    void runtimeShouldWriteNothingWithoutRetry() {
        assertFalse(YAML.writeValueAsString(new HttpClientSpec("aria",
                "https://aria.example.com", null)).contains("resiliency"));
    }
}
