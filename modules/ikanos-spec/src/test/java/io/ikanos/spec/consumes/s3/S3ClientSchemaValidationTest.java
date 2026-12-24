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
package io.ikanos.spec.consumes.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpecTypes;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Keeps the schema and the runtime model of {@code consumes: type: s3} in step: a valid entry
 * passes the schema and deserializes to {@link S3ClientSpec} with every field, and the fields of
 * one action are refused on another.
 */
class S3ClientSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = S3ClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose only consumes entry has the given extra entry fields and operations. */
    private static String capability(String entryFields, String key, String operations) {
        return """
                ikanos: "%s"
                info:
                  title: "S3 client"
                  description: "S3 client schema test"
                capability:
                  consumes:
                    - type: s3
                      namespace: docs
                      description: Customer documents.
                      bucket: "{{DOCS_BUCKET}}"
                      region: eu-west-3
                %s
                      resources:
                        document:
                          key: "%s"
                          operations:
                %s
                  exposes:
                    - type: mcp
                      namespace: docs-tools
                      port: 3001
                      tools:
                        read:
                          description: "One document"
                          call: "docs.read-document"
                """.formatted(IKANOS, entryFields.indent(6).stripTrailing(), key,
                operations.indent(12).stripTrailing());
    }

    private static String operation(String fields) {
        return capability("", "customers/{{customer}}/{{file}}", fields);
    }

    private static final String STATIC_KEYS = """
            authentication:
              type: awsSigV4
              accessKeyId: "{{S3_KEY_ID}}"
              secretAccessKey: "{{S3_SECRET}}"
              sessionToken: "{{S3_TOKEN}}"
            """;

    private static final String EVERY_ACTION = """
            read-document:
              action: get
              outputRawFormat: json
              outputMediaType: application/json
              maxSize: 2MiB
              outputParameters:
                total: { type: number, value: "$.total" }
            describe-document:
              action: head
            save-document:
              action: put
              contentType: application/json
              maxSize: 1MiB
              body:
                type: json
                data:
                  total: "{{total}}"
            delete-document:
              action: delete
            download-link:
              action: presignGet
              expiresIn: PT15M
            upload-link:
              action: presignPut
              expiresIn: PT10M
              contentType: application/pdf
            """;

    private static List<Error> validate(String yaml) throws Exception {
        JsonNode data = YAML.readTree(yaml);
        return schema.validate(data);
    }

    @Test
    void schemaShouldAcceptEveryAction() throws Exception {
        String yaml = capability("endpoint: \"{{MINIO_URL}}\"\npathStyle: true\nmaxSize: 20MiB\n"
                + STATIC_KEYS, "customers/{{customer}}/{{file}}", EVERY_ACTION);

        List<Error> errors = validate(yaml);

        assertTrue(errors.isEmpty(), "valid s3 entry must validate: " + errors);
    }

    @Test
    void readValueShouldReadEveryFieldOfAnS3Entry() throws Exception {
        String yaml = capability("endpoint: \"{{MINIO_URL}}\"\npathStyle: true\nmaxSize: 20MiB\n"
                + STATIC_KEYS, "customers/{{customer}}/{{file}}", EVERY_ACTION);

        S3ClientSpec s3 = assertInstanceOf(S3ClientSpec.class, YAML.readValue(yaml,
                IkanosSpec.class).getCapability().getConsumes().get(0));

        assertEquals("{{DOCS_BUCKET}}", s3.getBucket());
        assertEquals("eu-west-3", s3.getRegion());
        assertEquals("{{MINIO_URL}}", s3.getEndpoint());
        assertTrue(s3.usesPathStyle());
        assertEquals("20MiB", s3.getMaxSize());
        AwsSigV4AuthenticationSpec keys =
                assertInstanceOf(AwsSigV4AuthenticationSpec.class, s3.getAuthentication());
        assertEquals("{{S3_KEY_ID}}", keys.getAccessKeyId());
        assertEquals("{{S3_TOKEN}}", keys.getSessionToken());
        S3ResourceSpec resource = s3.getResources().get("document");
        assertEquals("document", resource.getName());
        assertEquals("customers/{{customer}}/{{file}}", resource.getKey());
        Map<String, S3OperationSpec> operations = s3.operations();
        assertEquals(List.of("read-document", "describe-document", "save-document",
                "delete-document", "download-link", "upload-link"),
                List.copyOf(operations.keySet()));
        S3OperationSpec get = operations.get("read-document");
        assertEquals(S3OperationSpec.GET, get.getAction());
        assertEquals("json", get.getOutputRawFormat());
        assertEquals("2MiB", get.getMaxSize());
        assertEquals("$.total", get.getOutputParameters().get(0).getMapping());
        assertEquals(resource, get.getResource());
        S3OperationSpec put = operations.get("save-document");
        assertEquals("application/json", put.getContentType());
        assertInstanceOf(Map.class, put.getBody());
        assertEquals("PT10M", operations.get("upload-link").getExpiresIn());
    }

    @Test
    void isWriteShouldBeTrueOnlyForPutDeleteAndPresignPut() {
        assertTrue(new S3OperationSpec("a", S3OperationSpec.PUT).isWrite());
        assertTrue(new S3OperationSpec("a", S3OperationSpec.DELETE).isWrite());
        assertTrue(new S3OperationSpec("a", S3OperationSpec.PRESIGN_PUT).isWrite());
        assertFalse(new S3OperationSpec("a", S3OperationSpec.GET).isWrite());
        assertFalse(new S3OperationSpec("a", S3OperationSpec.HEAD).isWrite());
        assertFalse(new S3OperationSpec("a", S3OperationSpec.LIST).isWrite());
        assertFalse(new S3OperationSpec("a", S3OperationSpec.PRESIGN_GET).isWrite());
    }

    @Test
    void schemaShouldAcceptAListWithAnEmptyPrefix() throws Exception {
        String yaml = capability("", "", """
                list-documents:
                  action: list
                  delimiter: "/"
                  maxKeys: 100
                  continuationToken: "{{cursor}}"
                """);

        List<Error> errors = validate(yaml);

        assertTrue(errors.isEmpty(), "a list over the whole bucket must validate: " + errors);
    }

    @Test
    void readValueShouldReadTheCredentialChain() throws Exception {
        String yaml = capability("authentication:\n  type: awsCredentialChain\n",
                "{{file}}", "read-document:\n  action: get\n");

        assertTrue(validate(yaml).isEmpty(), "awsCredentialChain must validate");
        S3ClientSpec s3 = (S3ClientSpec) YAML.readValue(yaml, IkanosSpec.class).getCapability()
                .getConsumes().get(0);
        assertInstanceOf(AwsCredentialChainAuthenticationSpec.class, s3.getAuthentication());
    }

    @Test
    void readValueShouldReadAnEntryWithoutAuthenticationAsAnonymous() throws Exception {
        S3ClientSpec s3 = (S3ClientSpec) YAML.readValue(operation("read-document:\n  action: get\n"),
                IkanosSpec.class).getCapability().getConsumes().get(0);

        assertNull(s3.getAuthentication());
        assertFalse(s3.usesPathStyle());
    }

    @Test
    void schemaShouldRefuseAnS3EntryWithoutBucket() throws Exception {
        String yaml = operation("read-document:\n  action: get\n")
                .replace("      bucket: \"{{DOCS_BUCKET}}\"\n", "");

        assertFalse(validate(yaml).isEmpty(), "bucket is required");
    }

    @Test
    void schemaShouldRefuseAnS3EntryWithoutRegion() throws Exception {
        String yaml = operation("read-document:\n  action: get\n")
                .replace("      region: eu-west-3\n", "");

        assertFalse(validate(yaml).isEmpty(), "region is required");
    }

    @Test
    void schemaShouldRefuseAnOperationWithoutAction() throws Exception {
        assertFalse(validate(operation("read-document:\n  description: no action\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownAction() throws Exception {
        assertFalse(validate(operation("copy-document:\n  action: copy\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAPutWithoutBody() throws Exception {
        assertFalse(validate(operation("save:\n  action: put\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseABodyOnAnotherAction() throws Exception {
        assertFalse(validate(operation("""
                read:
                  action: get
                  body: "{{text}}"
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAFormBodyOnAPut() throws Exception {
        assertFalse(validate(operation("""
                save:
                  action: put
                  body:
                    type: formUrlEncoded
                    data: { a: b }
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseOutputFormatOutsideGet() throws Exception {
        assertFalse(validate(operation("""
                describe:
                  action: head
                  outputRawFormat: json
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseListFieldsOutsideList() throws Exception {
        assertFalse(validate(operation("""
                read:
                  action: get
                  delimiter: "/"
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseExpiresInOutsidePresign() throws Exception {
        assertFalse(validate(operation("""
                read:
                  action: get
                  expiresIn: PT5M
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAZeroExpiresIn() throws Exception {
        assertFalse(validate(operation("""
                link:
                  action: presignGet
                  expiresIn: PT0S
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseContentTypeOnAGet() throws Exception {
        assertFalse(validate(operation("""
                read:
                  action: get
                  contentType: text/plain
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseMaxKeysAbove1000() throws Exception {
        assertFalse(validate(operation("""
                list:
                  action: list
                  maxKeys: 1001
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseARegionOnStaticKeys() throws Exception {
        String yaml = capability("""
                authentication:
                  type: awsSigV4
                  accessKeyId: "{{S3_KEY_ID}}"
                  secretAccessKey: "{{S3_SECRET}}"
                  region: us-east-1
                """, "{{file}}", "read:\n  action: get\n");

        assertFalse(validate(yaml).isEmpty(), "the region is the entry's");
    }

    @Test
    void schemaShouldRefuseABasicCredential() throws Exception {
        String yaml = capability("""
                authentication:
                  type: basic
                  username: "{{USER}}"
                  password: "{{PASSWORD}}"
                """, "{{file}}", "read:\n  action: get\n");

        assertFalse(validate(yaml).isEmpty(), "only S3 credentials are accepted");
    }

    @Test
    void registryShouldResolveS3ToItsSpec() {
        assertEquals(S3ClientSpec.class, ClientSpecTypes.resolve("s3"));
    }

    @Test
    void referenceExampleShouldValidateAgainstSchema() throws Exception {
        String resource = "schemas/examples/capability-s3-client.yml";
        try (InputStream in = S3ClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertNotNull(in, resource + " must be on the classpath");
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            List<Error> errors = validate(yaml);
            assertTrue(errors.isEmpty(), "reference example must validate: " + errors);
            assertInstanceOf(S3ClientSpec.class, YAML.readValue(yaml, IkanosSpec.class)
                    .getCapability().getConsumes().get(0));
        }
    }
}
