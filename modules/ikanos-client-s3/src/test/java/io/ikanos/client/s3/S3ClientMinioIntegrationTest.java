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
package io.ikanos.client.s3;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The S3 adapter end to end against an S3-compatible server: MinIO in a container. One capability
 * writes, reads, lists and deletes objects through MCP tools and REST operations, and hands out
 * presigned URLs that a plain HTTP client then uses without credentials.
 *
 * <p>The official MinIO images are no longer published, so the test runs the community build of
 * MinIO ({@code pgsty/minio}, pinned by digest); {@code -Ds3.it.image=...} picks another
 * S3-compatible image that takes MinIO's {@code MINIO_ROOT_USER} and {@code MINIO_ROOT_PASSWORD}.
 * Without Docker the test is skipped, except in CI ({@code CI=true}), where it fails instead, so
 * it never silently stops running there.</p>
 */
class S3ClientMinioIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    /**
     * The community MinIO build, pinned by the digest of its multi-arch index (linux/amd64 and
     * linux/arm64), so a re-pushed tag cannot change what CI runs. Tag
     * {@code RELEASE.2026-08-04T00-00-00Z}, digest read from Docker Hub on 2026-12-28. Dependabot
     * does not update images named in Java code: to move to a newer release, change the tag and
     * the digest together, from {@code docker buildx imagetools inspect pgsty/minio:<tag>} or the
     * registry's manifest endpoint.
     */
    private static final String PINNED_IMAGE = "pgsty/minio:RELEASE.2026-08-04T00-00-00Z"
            + "@sha256:b6bfe7239bfc83fb90d31612d9704d86039dd714f7904b3f1ad68f211e602372";
    private static final String IMAGE = System.getProperty("s3.it.image", PINNED_IMAGE);
    private static final String BUCKET = "ikanos-it";

    private static MinIOContainer minio;
    private static Capability capability;
    private static int restPort;
    private static int mcpPort;

    @BeforeAll
    static void startMinioAndCapability() throws Exception {
        boolean docker = DockerClientFactory.instance().isDockerAvailable();
        if (!docker && "true".equalsIgnoreCase(System.getenv("CI"))) {
            throw new IllegalStateException("Docker is required for the S3 integration test in CI");
        }
        Assumptions.assumeTrue(docker, "Docker is not available: S3 integration test skipped");
        minio = new MinIOContainer(DockerImageName.parse(IMAGE)
                .asCompatibleSubstituteFor("minio/minio"));
        minio.start();
        try (S3Client admin = S3Client.builder().region(Region.US_EAST_1)
                .endpointOverride(URI.create(minio.getS3URL()))
                .forcePathStyle(true)
                .httpClient(UrlConnectionHttpClient.create())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        minio.getUserName(), minio.getPassword())))
                .build()) {
            admin.createBucket(b -> b.bucket(BUCKET));
        }
        restPort = freePort();
        mcpPort = freePort();
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml(), IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    @AfterAll
    static void stopAll() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        if (minio != null) {
            minio.stop();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String yaml() {
        return """
                ikanos: "%s"
                info:
                  title: S3 client integration
                  description: Objects of an S3-compatible store, through MCP and REST.
                capability:
                  consumes:
                    - type: s3
                      namespace: store
                      description: The integration bucket.
                      bucket: "%s"
                      region: us-east-1
                      endpoint: "%s"
                      pathStyle: true
                      authentication:
                        type: awsSigV4
                        accessKeyId: "%s"
                        secretAccessKey: "%s"
                      resources:
                        object:
                          key: "it/{{folder}}/{{file}}"
                          operations:
                            save-text:
                              action: put
                              contentType: "text/markdown"
                              body: "{{text}}"
                            save-json:
                              action: put
                              body:
                                type: json
                                data:
                                  name: "{{name}}"
                                  count: 3
                            save-file:
                              action: put
                              body:
                                type: binary
                                data: "{{content}}"
                                contentType: "{{mimeType}}"
                            read-file:
                              action: get
                            read-json:
                              action: get
                              outputRawFormat: json
                            describe:
                              action: head
                            remove:
                              action: delete
                            download-link:
                              action: presignGet
                              expiresIn: PT5M
                            upload-link:
                              action: presignPut
                              expiresIn: PT5M
                              contentType: "text/plain"
                        folder:
                          key: "it/{{folder}}/"
                          operations:
                            list-folder:
                              action: list
                              delimiter: "/"
                              maxKeys: 1
                              continuationToken: "{{cursor}}"
                  exposes:
                    - type: mcp
                      port: %d
                      namespace: store-mcp
                      description: The integration store.
                      tools:
                        save-text:
                          description: Save a text.
                          hints: { readOnly: false, destructive: false, idempotent: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                            text: { type: string, required: true, description: text. }
                          call: store.save-text
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                            text: "{{text}}"
                        save-json:
                          description: Save a JSON document.
                          hints: { readOnly: false, destructive: false, idempotent: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                            name: { type: string, required: true, description: name. }
                          call: store.save-json
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                            name: "{{name}}"
                        save-file:
                          description: Save a file given as base64.
                          hints: { readOnly: false, destructive: false, idempotent: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                            content: { type: string, required: true, description: content. }
                            mimeType: { type: string, required: true, description: mimeType. }
                          call: store.save-file
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                            content: "{{content}}"
                            mimeType: "{{mimeType}}"
                        read-json:
                          description: Read a JSON document.
                          hints: { readOnly: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                          call: store.read-json
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                        describe:
                          description: Describe an object.
                          hints: { readOnly: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                          call: store.describe
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                        remove:
                          description: Delete an object.
                          hints: { readOnly: false, destructive: true, idempotent: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                          call: store.remove
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                        list-folder:
                          description: List a folder.
                          hints: { readOnly: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            cursor: { type: string, description: cursor. }
                          call: store.list-folder
                          with:
                            folder: "{{folder}}"
                            cursor: "{{cursor}}"
                        download-link:
                          description: A download link.
                          hints: { readOnly: true }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                          call: store.download-link
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                        upload-link:
                          description: An upload link.
                          hints: { readOnly: false, destructive: false, idempotent: false }
                          inputParameters:
                            folder: { type: string, required: true, description: folder. }
                            file: { type: string, required: true, description: file. }
                          call: store.upload-link
                          with:
                            folder: "{{folder}}"
                            file: "{{file}}"
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: store-rest
                      resources:
                        file:
                          path: "/files/{{folder}}/{{file}}"
                          description: One object.
                          operations:
                            get-file:
                              method: GET
                              inputParameters:
                                folder: { in: path, type: string, description: Folder. }
                                file: { in: path, type: string, description: File. }
                              call: store.read-file
                              with:
                                folder: "{{folder}}"
                                file: "{{file}}"
                """.formatted(IKANOS, BUCKET, minio.getS3URL(), minio.getUserName(),
                minio.getPassword(), mcpPort, restPort);
    }

    private static JsonNode callTool(String tool, Map<String, Object> arguments) {
        McpServerAdapter mcp = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.set("arguments", JSON.valueToTree(arguments));
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        return new ProtocolDispatcher(mcp).dispatch(request).responseBody().path("result");
    }

    /** The JSON a tool answered: its structured content, else its one text block parsed. */
    private static JsonNode answer(JsonNode result) {
        assertFalse(result.path("isError").asBoolean(), result.toString());
        if (result.has("structuredContent")) {
            return result.path("structuredContent");
        }
        return JSON.readTree(result.path("content").get(0).path("text").asString());
    }

    private static HttpResponse<byte[]> send(HttpRequest request) throws Exception {
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String folder() {
        return "f-" + UUID.randomUUID();
    }

    @Test
    void capabilityShouldLoadTheS3AdapterFromItsModule() {
        assertInstanceOf(S3ClientAdapter.class, capability.getClientAdapters().get(0));
    }

    @Test
    void textPutThroughMcpShouldBeReadBackThroughRest() throws Exception {
        String folder = folder();
        JsonNode saved = answer(callTool("save-text",
                Map.of("folder", folder, "file", "note.md", "text", "# Hello, S3")));

        HttpResponse<byte[]> read = send(HttpRequest.newBuilder(URI.create(
                "http://localhost:" + restPort + "/files/" + folder + "/note.md")).GET().build());

        assertEquals("it/" + folder + "/note.md", saved.path("key").asString());
        assertFalse(saved.path("eTag").asString().isEmpty());
        assertEquals(200, read.statusCode(), new String(read.body(), StandardCharsets.UTF_8));
        assertEquals("# Hello, S3", new String(read.body(), StandardCharsets.UTF_8));
        assertTrue(read.headers().firstValue("Content-Type").orElse("").startsWith("text/markdown"),
                read.headers().toString());
    }

    @Test
    void binaryPutShouldKeepEveryByte() throws Exception {
        String folder = folder();
        byte[] bytes = new byte[256];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        answer(callTool("save-file", Map.of("folder", folder, "file", "all.bin",
                "content", Base64.getEncoder().encodeToString(bytes),
                "mimeType", "application/octet-stream")));

        HttpResponse<byte[]> read = send(HttpRequest.newBuilder(URI.create(
                "http://localhost:" + restPort + "/files/" + folder + "/all.bin")).GET().build());

        assertEquals(200, read.statusCode());
        assertArrayEquals(bytes, read.body());
    }

    @Test
    void jsonPutShouldBeReadBackAsAParsedDocument() {
        String folder = folder();
        answer(callTool("save-json", Map.of("folder", folder, "file", "doc.json",
                "name", "Ada")));

        JsonNode document = answer(callTool("read-json",
                Map.of("folder", folder, "file", "doc.json")));

        assertEquals("Ada", document.path("name").asString());
        assertEquals(3, document.path("count").asInt());
    }

    @Test
    void headShouldDescribeTheObject() {
        String folder = folder();
        answer(callTool("save-text", Map.of("folder", folder, "file", "a.md", "text", "12345")));

        JsonNode described = answer(callTool("describe", Map.of("folder", folder, "file", "a.md")));

        assertEquals(5, described.path("contentLength").asLong());
        assertEquals("text/markdown", described.path("contentType").asString());
    }

    @Test
    void listShouldPageThroughTheFolder() {
        String folder = folder();
        answer(callTool("save-text", Map.of("folder", folder, "file", "a.md", "text", "a")));
        answer(callTool("save-text", Map.of("folder", folder, "file", "b.md", "text", "b")));

        JsonNode first = answer(callTool("list-folder", Map.of("folder", folder)));
        JsonNode second = answer(callTool("list-folder", Map.of("folder", folder,
                "cursor", first.path("nextContinuationToken").asString())));

        assertEquals("it/" + folder + "/a.md", first.path("objects").get(0).path("key").asString());
        assertTrue(first.path("truncated").asBoolean());
        assertEquals("it/" + folder + "/b.md", second.path("objects").get(0).path("key").asString());
        assertFalse(second.path("truncated").asBoolean());
    }

    @Test
    void deletedObjectShouldFailTheRestCallAsAnUpstreamFailure() throws Exception {
        String folder = folder();
        answer(callTool("save-text", Map.of("folder", folder, "file", "gone.md", "text", "x")));
        answer(callTool("remove", Map.of("folder", folder, "file", "gone.md")));

        HttpResponse<byte[]> read = send(HttpRequest.newBuilder(URI.create(
                "http://localhost:" + restPort + "/files/" + folder + "/gone.md")).GET().build());

        // An upstream error is never passed through (#879): the 404 of S3 is a 502 here
        assertEquals(502, read.statusCode(), new String(read.body(), StandardCharsets.UTF_8));
        assertTrue(new String(read.body(), StandardCharsets.UTF_8)
                .startsWith("An upstream call failed"));
    }

    @Test
    void presignedUrlsShouldUploadAndDownloadWithoutCredentials() throws Exception {
        String folder = folder();
        JsonNode upload = answer(callTool("upload-link",
                Map.of("folder", folder, "file", "direct.txt")));
        HttpResponse<byte[]> put = send(HttpRequest.newBuilder(URI.create(
                upload.path("url").asString()))
                .header("Content-Type", upload.path("headers").path("content-type").asString())
                .PUT(HttpRequest.BodyPublishers.ofString("from the browser")).build());
        JsonNode download = answer(callTool("download-link",
                Map.of("folder", folder, "file", "direct.txt")));

        HttpResponse<byte[]> get = send(HttpRequest.newBuilder(URI.create(
                download.path("url").asString())).GET().build());

        assertEquals("PUT", upload.path("method").asString());
        assertEquals(200, put.statusCode(), new String(put.body(), StandardCharsets.UTF_8));
        assertEquals(200, get.statusCode());
        assertEquals("from the browser", new String(get.body(), StandardCharsets.UTF_8));
    }

    @Test
    void keyValueWithASlashShouldBeRefusedBeforeAnyCall() {
        JsonNode result = callTool("save-text",
                Map.of("folder", "../other", "file", "x.md", "text", "x"));

        assertTrue(result.path("isError").asBoolean(), result.toString());
    }
}
