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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import software.amazon.awssdk.core.exception.SdkClientException;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.s3.S3ClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Unit tests of the S3 adapter against an in-process stub of the S3 REST API: the requests the
 * SDK sends with the adapter's settings (addressing, signature, no checksum trailers, no
 * {@code aws-chunked} body), the results built from canned answers, the status mapping, the
 * presigned URLs, and the load-time and call-time refusals.
 */
class S3ClientAdapterTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** One request the stub received. */
    record Seen(String method, String path, String query, Map<String, List<String>> headers,
            byte[] body) {

        String header(String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }
    }

    /** A canned answer. */
    record Answer(int status, Map<String, String> headers, byte[] body) {

        static Answer of(int status, String contentType, String body) {
            return new Answer(status, contentType != null ? Map.of("Content-Type", contentType)
                    : Map.of(), body != null ? body.getBytes(StandardCharsets.UTF_8) : null);
        }
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile Function<Seen, Answer> answers = s -> Answer.of(200, null, null);
    private HttpServer server;
    private S3ClientAdapter adapter;

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopStub() {
        if (adapter != null) {
            adapter.stop();
        }
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        Seen request = new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), new HashMap<>(exchange.getRequestHeaders()),
                exchange.getRequestBody().readAllBytes());
        seen.add(request);
        Answer answer = answers.apply(request);
        answer.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        byte[] body = answer.body();
        boolean empty = body == null || "HEAD".equals(request.method());
        exchange.sendResponseHeaders(answer.status(), empty ? -1 : body.length);
        if (!empty) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
        exchange.close();
    }

    private String stub() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static final String KEYS = """
            authentication:
              type: awsSigV4
              accessKeyId: AKIDEXAMPLE
              secretAccessKey: wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY
            """;

    /** The spec of an entry with the given entry fields, resource key and operations. */
    private static S3ClientSpec spec(String entryFields, String key, String operations)
            throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: s3
                      namespace: docs
                      bucket: documents
                      region: eu-west-3
                %s
                      resources:
                        document:
                          key: "%s"
                          operations:
                %s
                """.formatted(IKANOS, entryFields.indent(6).stripTrailing(), key,
                operations.indent(12).stripTrailing());
        return (S3ClientSpec) IkanosMappers.yaml().readValue(yaml, IkanosSpec.class)
                .getCapability().getConsumes().get(0);
    }

    /** An adapter on the stub, path style, with static keys. */
    private S3ClientAdapter onStub(String key, String operations) throws Exception {
        adapter = new S3ClientAdapter(null, spec("endpoint: \"" + stub()
                + "\"\npathStyle: true\n" + KEYS, key, operations));
        return adapter;
    }

    private ConsumedResult call(String operation, Map<String, Object> parameters)
            throws Exception {
        return adapter.prepare(operation, parameters).invoke();
    }

    // ---------------------------------------------------------------------------------------
    // Requests on the wire
    // ---------------------------------------------------------------------------------------

    @Test
    void putShouldSendAPathStyleSignedRequestWithoutChecksumTrailersOrChunkedBody()
            throws Exception {
        answers = s -> new Answer(200, Map.of("ETag", "\"abc\""), null);
        onStub("notes/{{id}}.txt", """
                save-note:
                  action: put
                  body:
                    type: text
                    data: "{{text}}"
                """);

        ConsumedResult result = call("save-note", Map.of("id", "n1", "text", "hello"));

        assertEquals(200, result.status());
        Seen put = seen.get(0);
        assertEquals("PUT", put.method());
        assertEquals("/documents/notes/n1.txt", put.path());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), put.body());
        assertTrue(put.header("Authorization").startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/"),
                put.header("Authorization"));
        assertTrue(put.header("Authorization").contains("/eu-west-3/s3/aws4_request"));
        assertNull(put.header("x-amz-trailer"), "no checksum trailer");
        assertNull(put.header("x-amz-sdk-checksum-algorithm"), "no checksum");
        assertFalse(String.valueOf(put.header("Content-Encoding")).contains("aws-chunked"));
        assertFalse(String.valueOf(put.header("x-amz-content-sha256")).startsWith("STREAMING"),
                "the payload is signed whole");
        assertEquals("text/plain; charset=UTF-8", put.header("Content-Type"));
        JsonNode answer = result.document();
        assertEquals("notes/n1.txt", answer.path("key").asString());
        assertEquals("\"abc\"", answer.path("eTag").asString());
    }

    @Test
    void putShouldSendTheDeclaredContentTypeAndAJsonBody() throws Exception {
        onStub("{{id}}.json", """
                save:
                  action: put
                  contentType: "application/vnd.acme+json"
                  body:
                    type: json
                    data:
                      total: "{{total}}"
                """);

        call("save", Map.of("id", "o1", "total", 42));

        assertEquals("application/vnd.acme+json", seen.get(0).header("Content-Type"));
        assertEquals("{\"total\":42}", new String(seen.get(0).body(), StandardCharsets.UTF_8));
    }

    @Test
    void putShouldSendTheDecodedBytesOfABinaryBody() throws Exception {
        onStub("{{name}}", """
                upload:
                  action: put
                  body:
                    type: binary
                    data: "{{content}}"
                    contentType: "{{type}}"
                """);

        call("upload", Map.of("name", "a.pdf", "content", "JVBERi0=", "type", "application/pdf"));

        assertArrayEquals("%PDF-".getBytes(StandardCharsets.US_ASCII), seen.get(0).body());
        assertEquals("application/pdf", seen.get(0).header("Content-Type"));
    }

    @Test
    void anonymousEntryShouldSendUnsignedRequests() throws Exception {
        answers = s -> Answer.of(200, "text/plain", "public");
        adapter = new S3ClientAdapter(null, spec("endpoint: \"" + stub() + "\"\npathStyle: true",
                "{{file}}", "read:\n  action: get\n"));

        ConsumedResult result = call("read", Map.of("file", "a.txt"));

        assertEquals(200, result.status());
        assertNull(seen.get(0).header("Authorization"));
    }

    @Test
    void credentialChainShouldLoadWithoutCredentialsAtHand() throws Exception {
        adapter = new S3ClientAdapter(null, spec("authentication:\n  type: awsCredentialChain",
                "{{file}}", "read:\n  action: get\n"));

        assertTrue(adapter.declaresOperation("read"), "the chain is only read on a call");
    }

    // ---------------------------------------------------------------------------------------
    // Results
    // ---------------------------------------------------------------------------------------

    @Test
    void getShouldReturnTheObjectBytesWithTheirMediaTypeByDefault() throws Exception {
        answers = s -> new Answer(200, Map.of("Content-Type", "application/pdf", "ETag", "\"e\""),
                "%PDF-1.7".getBytes(StandardCharsets.US_ASCII));
        onStub("{{file}}", "read:\n  action: get\n");

        ConsumedResult result = call("read", Map.of("file", "sheet.pdf"));

        assertEquals("GET", seen.get(0).method());
        assertEquals("/documents/sheet.pdf", seen.get(0).path());
        assertTrue(result.operation().isBinary());
        assertEquals("application/pdf", result.mediaType());
        assertArrayEquals("%PDF-1.7".getBytes(StandardCharsets.US_ASCII), result.bytes(1024));
        assertNull(result.document(), "a binary object is not converted");
        assertEquals("\"e\"", result.header("etag"));
        assertEquals("8", result.header("Content-Length"));
    }

    @Test
    void getShouldPreferTheDeclaredMediaType() throws Exception {
        answers = s -> Answer.of(200, "binary/octet-stream", "x");
        onStub("{{file}}", "read:\n  action: get\n  outputMediaType: image/png\n");

        assertEquals("image/png", call("read", Map.of("file", "a")).mediaType());
    }

    @Test
    void getShouldParseTheObjectByItsDeclaredFormat() throws Exception {
        answers = s -> Answer.of(200, "text/csv; charset=UTF-8", "id,name\n1,Ada\n");
        onStub("{{file}}", "read:\n  action: get\n  outputRawFormat: csv\n");

        JsonNode rows = call("read", Map.of("file", "users.csv")).document();

        assertEquals("Ada", rows.get(0).path("name").asString());
    }

    @Test
    void getShouldRefuseAnObjectLargerThanMaxSize() throws Exception {
        answers = s -> Answer.of(200, "text/plain", "0123456789");
        onStub("{{file}}", "read:\n  action: get\n  maxSize: 4B\n");

        ConsumedResult result = call("read", Map.of("file", "big.txt"));

        assertEquals(502, result.status());
        assertFalse(result.hasBody());
    }

    @Test
    void bytesShouldEnforceTheExposingCap() throws Exception {
        answers = s -> Answer.of(200, "text/plain", "0123456789");
        onStub("{{file}}", "read:\n  action: get\n");

        ConsumedResult result = call("read", Map.of("file", "a.txt"));

        assertThrows(IOException.class, () -> result.bytes(4));
    }

    @Test
    void headShouldAnswerTheObjectMetadata() throws Exception {
        answers = s -> new Answer(200, Map.of("Content-Type", "application/pdf",
                "Content-Length", "1234", "ETag", "\"e\"", "Last-Modified",
                "Wed, 23 Dec 2026 10:00:00 GMT", "x-amz-meta-owner", "ada"), null);
        onStub("{{file}}", "describe:\n  action: head\n");

        ConsumedResult result = call("describe", Map.of("file", "a.pdf"));

        assertEquals("HEAD", seen.get(0).method());
        JsonNode document = result.document();
        assertEquals("a.pdf", document.path("key").asString());
        assertEquals(1234, document.path("contentLength").asLong());
        assertEquals("application/pdf", document.path("contentType").asString());
        assertEquals("2026-12-23T10:00:00Z", document.path("lastModified").asString());
        assertEquals("ada", document.path("metadata").path("owner").asString());
        assertTrue(result.nativeDocument());
        assertEquals("application/json", result.mediaType());
    }

    @Test
    void deleteShouldAnswerTheKey() throws Exception {
        answers = s -> new Answer(204, Map.of(), null);
        onStub("{{file}}", "remove:\n  action: delete\n");

        ConsumedResult result = call("remove", Map.of("file", "a.txt"));

        assertEquals("DELETE", seen.get(0).method());
        assertEquals("a.txt", result.document().path("key").asString());
        assertEquals("{\"key\":\"a.txt\"}", result.text());
    }

    @Test
    void listShouldSendThePrefixAndPagingAndAnswerObjectsAndPrefixes() throws Exception {
        answers = s -> Answer.of(200, "application/xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <Name>documents</Name><Prefix>users/ada/</Prefix><KeyCount>2</KeyCount>
                  <MaxKeys>2</MaxKeys><Delimiter>/</Delimiter><IsTruncated>true</IsTruncated>
                  <NextContinuationToken>next-page</NextContinuationToken>
                  <Contents><Key>users/ada/a.pdf</Key><LastModified>2026-12-23T10:00:00.000Z</LastModified>
                    <ETag>"e1"</ETag><Size>10</Size><StorageClass>STANDARD</StorageClass></Contents>
                  <CommonPrefixes><Prefix>users/ada/old/</Prefix></CommonPrefixes>
                </ListBucketResult>
                """);
        onStub("users/{{user}}/", """
                list:
                  action: list
                  delimiter: "/"
                  maxKeys: 2
                  continuationToken: "{{cursor}}"
                """);

        JsonNode document = call("list", Map.of("user", "ada", "cursor", "this-page"))
                .document();

        String query = java.net.URLDecoder.decode(seen.get(0).query(), StandardCharsets.UTF_8);
        assertEquals("/documents", seen.get(0).path().replaceAll("/$", ""));
        assertTrue(query.contains("list-type=2"), query);
        assertTrue(query.contains("prefix=users/ada/"), query);
        assertTrue(query.contains("delimiter=/"), query);
        assertTrue(query.contains("max-keys=2"), query);
        assertTrue(query.contains("continuation-token=this-page"), query);
        assertEquals("users/ada/a.pdf", document.path("objects").get(0).path("key").asString());
        assertEquals(10, document.path("objects").get(0).path("size").asLong());
        assertEquals("users/ada/old/", document.path("prefixes").get(0).asString());
        assertTrue(document.path("truncated").asBoolean());
        assertEquals("next-page", document.path("nextContinuationToken").asString());
    }

    @Test
    void listShouldSendNoTokenWhenCalledWithoutParameters() throws Exception {
        answers = s -> Answer.of(200, "application/xml",
                "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>");
        onStub("", "list:\n  action: list\n  continuationToken: \"{{cursor}}\"\n");

        call("list", Map.of());

        String query = String.valueOf(seen.get(0).query());
        assertFalse(query.contains("continuation-token"), query);
    }

    @Test
    void listShouldStartOverWhenTheTokenRendersEmpty() throws Exception {
        answers = s -> Answer.of(200, "application/xml",
                "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>");
        onStub("", "list:\n  action: list\n  continuationToken: \"{{cursor}}\"\n");

        JsonNode document = call("list", Map.of("other", "x")).document();

        String query = String.valueOf(seen.get(0).query());
        assertFalse(query.contains("continuation-token"), query);
        assertFalse(query.contains("prefix="), query);
        assertEquals(0, document.path("objects").size());
        assertFalse(document.path("truncated").asBoolean());
    }

    // ---------------------------------------------------------------------------------------
    // Failures
    // ---------------------------------------------------------------------------------------

    private static final String NO_SUCH_KEY = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Error><Code>NoSuchKey</Code><Message>The key users/secret.pdf does not exist</Message>
            <RequestId>R1</RequestId></Error>
            """;

    @Test
    void missingObjectShouldAnswer404WithoutTheServiceMessage() throws Exception {
        answers = s -> Answer.of(404, "application/xml", NO_SUCH_KEY);
        onStub("{{file}}", "read:\n  action: get\n");

        ConsumedResult result = call("read", Map.of("file", "secret.pdf"));

        assertEquals(404, result.status());
        assertFalse(result.hasBody());
        assertFalse(result.reason().contains("secret"), result.reason());
        assertFalse(result.failureCause().getMessage().contains("secret"),
                result.failureCause().getMessage());
        assertTrue(result.failureCause().getMessage().contains("NoSuchKey"));
    }

    @Test
    void missingObjectOnHeadShouldAnswer404() throws Exception {
        answers = s -> Answer.of(404, null, null);
        onStub("{{file}}", "describe:\n  action: head\n");

        assertEquals(404, call("describe", Map.of("file", "a")).status());
    }

    @Test
    void accessDeniedShouldAnswer502() throws Exception {
        answers = s -> Answer.of(403, "application/xml",
                "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>");
        onStub("{{file}}", "read:\n  action: get\n");

        ConsumedResult result = call("read", Map.of("file", "a"));

        assertEquals(502, result.status());
        assertNull(result.stepOutcome());
    }

    @Test
    void failedPreconditionShouldAnswer412() throws Exception {
        answers = s -> Answer.of(412, "application/xml",
                "<Error><Code>PreconditionFailed</Code><Message>x</Message></Error>");
        onStub("{{file}}", "read:\n  action: get\n");

        assertEquals(412, call("read", Map.of("file", "a")).status());
    }

    @Test
    void throttlingShouldAnswer503() throws Exception {
        answers = s -> Answer.of(503, "application/xml",
                "<Error><Code>SlowDown</Code><Message>Reduce your request rate</Message></Error>");
        onStub("{{file}}", "remove:\n  action: delete\n");

        assertEquals(503, call("remove", Map.of("file", "a")).status());
    }

    @Test
    void unreachableServiceShouldAnswer502Unreachable() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        adapter = new S3ClientAdapter(null, spec("endpoint: \"http://127.0.0.1:" + closed
                + "\"\npathStyle: true\n" + KEYS, "{{file}}", "read:\n  action: get\n"));

        ConsumedResult result = call("read", Map.of("file", "a"));

        assertEquals(502, result.status());
        assertEquals("unreachable", result.stepOutcome());
    }

    @Test
    void ofShouldNotCallAFailureBeforeAnyRequestUnreachable() {
        S3ConsumedResult result = S3Failures.of(null, SdkClientException.create(
                "Unable to load credentials from any of the providers in the chain"));

        assertEquals(502, result.status());
        assertNull(result.stepOutcome(), "a missing credential is no transient failure");
        assertEquals("no credentials: the AWS credential chain found none",
                result.failureCause().getMessage());
    }

    @Test
    void ofShouldCallAnIoFailureUnreachable() {
        S3ConsumedResult result = S3Failures.of(null, SdkClientException.create(
                "Unable to execute HTTP request", new java.net.ConnectException("refused")));

        assertEquals("unreachable", result.stepOutcome());
        assertTrue(result.failureCause().getMessage().contains("ConnectException"),
                result.failureCause().getMessage());
    }

    @Test
    void callShouldFailWith503WhenTheAdapterIsStopped() throws Exception {
        answers = s -> Answer.of(200, "text/plain", "x");
        onStub("{{file}}", "read:\n  action: get\n");
        S3Invocation prepared = (S3Invocation) adapter.prepare("read", Map.of("file", "a"));
        adapter.start();
        adapter.stop();

        ConsumedResult result = prepared.invoke();

        assertEquals(503, result.status());
        assertTrue(seen.isEmpty(), "nothing is sent, and no client is built again");
    }

    @Test
    void stopShouldLeaveTheAdapterReadyToStartAgain() throws Exception {
        answers = s -> Answer.of(200, "text/plain", "x");
        onStub("{{file}}", "read:\n  action: get\n");
        adapter.start();
        adapter.stop();
        adapter.stop();
        adapter.start();

        assertEquals(200, call("read", Map.of("file", "a")).status());
    }

    @Test
    void putShouldRefuseABodyLargerThanMaxSizeWithoutSendingIt() throws Exception {
        onStub("{{file}}", "save:\n  action: put\n  maxSize: 4B\n  body: \"{{text}}\"\n");

        ConsumedResult result = call("save", Map.of("file", "a.txt", "text", "0123456789"));

        assertEquals(413, result.status());
        assertTrue(seen.isEmpty());
    }

    // ---------------------------------------------------------------------------------------
    // Presigned URLs
    // ---------------------------------------------------------------------------------------

    @Test
    void presignGetShouldSignAVirtualHostedAwsUrlByDefault() throws Exception {
        adapter = new S3ClientAdapter(null, spec(KEYS, "users/{{user}}/{{file}}",
                "link:\n  action: presignGet\n"));

        JsonNode document = call("link", Map.of("user", "ada", "file", "a b.pdf")).document();

        URI url = URI.create(document.path("url").asString());
        assertEquals("https", url.getScheme());
        assertEquals("documents.s3.eu-west-3.amazonaws.com", url.getHost());
        assertEquals("/users/ada/a%20b.pdf", url.getRawPath());
        assertTrue(url.getRawQuery().contains("X-Amz-Algorithm=AWS4-HMAC-SHA256"));
        assertTrue(url.getRawQuery().contains("X-Amz-Expires=900"), url.getRawQuery());
        assertTrue(url.getRawQuery().contains("X-Amz-Signature="));
        assertEquals("GET", document.path("method").asString());
        assertNotNull(document.path("expiresAt").asString());
        assertEquals(0, document.path("headers").size(), "nothing to send but the host");
        assertTrue(seen.isEmpty(), "signing is local");
    }

    @Test
    void presignPutShouldSignTheContentTypeTheUploadMustSend() throws Exception {
        onStub("{{file}}", """
                upload-link:
                  action: presignPut
                  expiresIn: PT10M
                  contentType: application/pdf
                """);

        JsonNode document = call("upload-link", Map.of("file", "a.pdf")).document();

        URI url = URI.create(document.path("url").asString());
        assertEquals("/documents/a.pdf", url.getRawPath());
        assertTrue(url.getRawQuery().contains("X-Amz-Expires=600"), url.getRawQuery());
        assertTrue(url.getRawQuery().contains("content-type"), url.getRawQuery());
        assertEquals("PUT", document.path("method").asString());
        assertEquals("application/pdf", document.path("headers").path("content-type").asString());
    }

    // ---------------------------------------------------------------------------------------
    // Call-time refusals
    // ---------------------------------------------------------------------------------------

    @Test
    void prepareShouldRefuseAKeyValueThatNamesAnotherPrefix() throws Exception {
        onStub("users/{{user}}/{{file}}", "read:\n  action: get\n");

        for (String value : new String[] {"../x", "a/b", "a\\b", "..", ".", "", "a\nb"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> adapter.prepare("read", Map.of("user", "ada", "file", value)), value);
            assertFalse(e.getMessage().contains("ada"), e.getMessage());
        }
        assertTrue(seen.isEmpty());
    }

    @Test
    void prepareShouldRefuseAMissingKeyValue() throws Exception {
        onStub("users/{{user}}/{{file}}", "read:\n  action: get\n");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("read", Map.of("user", "ada")));

        assertTrue(e.getMessage().contains("file"), e.getMessage());
    }

    @Test
    void prepareShouldRefuseAKeyLongerThan1024Bytes() throws Exception {
        onStub("{{file}}", "read:\n  action: get\n");

        assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("read", Map.of("file", "é".repeat(513))));
    }

    @Test
    void prepareShouldRefuseALineBreakInTheContentType() throws Exception {
        onStub("{{file}}", "link:\n  action: presignPut\n  contentType: \"{{type}}\"\n");

        assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("link", Map.of("file", "a", "type", "a/b\r\nx: y")));
    }

    @Test
    void prepareShouldReturnNullForAnUndeclaredOperation() throws Exception {
        onStub("{{file}}", "read:\n  action: get\n");

        assertNull(adapter.prepare("write", Map.of()));
        assertFalse(adapter.declaresOperation("write"));
    }

    @Test
    void writeActionsShouldCountAsWrites() throws Exception {
        onStub("{{file}}", """
                read: { action: get }
                save: { action: put, body: "{{text}}" }
                remove: { action: delete }
                link: { action: presignGet }
                upload: { action: presignPut }
                """);

        assertFalse(adapter.isWriteOperation("read"));
        assertTrue(adapter.isWriteOperation("save"));
        assertTrue(adapter.isWriteOperation("remove"));
        assertFalse(adapter.isWriteOperation("link"));
        assertTrue(adapter.isWriteOperation("upload"));
        assertFalse(adapter.isWriteOperation("unknown"));
    }

    // ---------------------------------------------------------------------------------------
    // Load-time refusals
    // ---------------------------------------------------------------------------------------

    private IllegalArgumentException refused(String entryFields, String key, String operations) {
        return assertThrows(IllegalArgumentException.class,
                () -> new S3ClientAdapter(null, spec(entryFields, key, operations)));
    }

    @Test
    void loadShouldRefuseAPresignWithoutCredentials() {
        IllegalArgumentException e = refused("", "{{file}}", "link:\n  action: presignGet\n");

        assertTrue(e.getMessage().contains("authentication"), e.getMessage());
    }

    @Test
    void loadShouldRefuseAnUnknownAction() {
        assertTrue(refused(KEYS, "{{file}}", "copy:\n  action: copy\n").getMessage()
                .contains("copy"));
    }

    @Test
    void loadShouldRefuseAFieldOfAnotherAction() {
        assertTrue(refused(KEYS, "{{file}}", "read:\n  action: get\n  delimiter: \"/\"\n")
                .getMessage().contains("delimiter"));
        assertTrue(refused(KEYS, "{{file}}", "read:\n  action: head\n  body: x\n")
                .getMessage().contains("body"));
        assertTrue(refused(KEYS, "{{file}}", "read:\n  action: get\n  expiresIn: PT1M\n")
                .getMessage().contains("expiresIn"));
    }

    @Test
    void loadShouldRefuseAPutWithoutBodyOrWithAFormBody() {
        assertTrue(refused(KEYS, "{{file}}", "save:\n  action: put\n").getMessage()
                .contains("body"));
        assertTrue(refused(KEYS, "{{file}}",
                "save:\n  action: put\n  body: { type: formUrlEncoded, data: { a: b } }\n")
                .getMessage().contains("formUrlEncoded"));
    }

    @Test
    void loadShouldRefuseAMisusedBodyMarker() {
        IllegalArgumentException e = refused(KEYS, "{{file}}",
                "save:\n  action: put\n  body: { type: json, data: { $onlyIf: urgent, a: b } }\n");

        assertTrue(e.getMessage().contains("$onlyIf"), e.getMessage());
    }

    @Test
    void loadShouldRefuseAnEmptyKeyOutsideList() {
        assertTrue(refused(KEYS, "", "read:\n  action: get\n").getMessage()
                .contains("empty key"));
    }

    @Test
    void loadShouldRefuseAnExpiryAboveSevenDays() {
        assertTrue(refused(KEYS, "{{file}}", "link:\n  action: presignGet\n  expiresIn: P8D\n")
                .getMessage().contains("P7D"));
    }

    @Test
    void loadShouldRefuseMaxKeysOutOfRange() {
        assertTrue(refused(KEYS, "", "list:\n  action: list\n  maxKeys: 0\n").getMessage()
                .contains("maxKeys"));
    }

    @Test
    void loadShouldRefuseAnEndpointWithUserInformationOrAnotherScheme() {
        assertTrue(refused("endpoint: \"https://user:pass@minio.local\"\n" + KEYS, "{{file}}",
                "read:\n  action: get\n").getMessage().contains("user information"));
        assertTrue(refused("endpoint: \"ftp://minio.local\"\n" + KEYS, "{{file}}",
                "read:\n  action: get\n").getMessage().contains("http(s)"));
        assertTrue(refused("endpoint: \"https://minio.local/?x=1\"\n" + KEYS, "{{file}}",
                "read:\n  action: get\n").getMessage().contains("query"));
    }

    @Test
    void loadShouldRefuseAnUnboundEndpointWithoutEchoingIt() {
        IllegalArgumentException e = refused("endpoint: \"{{MINIO_URL}}\"\n" + KEYS, "{{file}}",
                "read:\n  action: get\n");

        assertTrue(e.getMessage().contains("MINIO_URL"), e.getMessage());
    }

    @Test
    void loadShouldRefuseABucketOrARegionThatIsNotAName() throws Exception {
        S3ClientSpec badBucket = spec(KEYS, "{{file}}", "read:\n  action: get\n");
        badBucket.setBucket("a/b");
        S3ClientSpec badRegion = spec(KEYS, "{{file}}", "read:\n  action: get\n");
        badRegion.setRegion("EU West");

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new S3ClientAdapter(null, badBucket)).getMessage().contains("bucket"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new S3ClientAdapter(null, badRegion)).getMessage().contains("region"));
    }

    @Test
    void loadShouldRefuseStaticKeysThatSetARegion() {
        assertTrue(refused("""
                authentication:
                  type: awsSigV4
                  accessKeyId: AKIDEXAMPLE
                  secretAccessKey: secret
                  region: us-east-1
                """, "{{file}}", "read:\n  action: get\n").getMessage().contains("region"));
    }

    @Test
    void loadShouldRefuseAnotherCredentialType() {
        assertTrue(refused("""
                authentication:
                  type: bearer
                  token: abc
                """, "{{file}}", "read:\n  action: get\n").getMessage().contains("bearer"));
    }

    @Test
    void loadShouldRefuseAnOperationNameDeclaredTwice() throws Exception {
        S3ClientSpec spec = spec(KEYS, "{{file}}", "read:\n  action: get\n");
        io.ikanos.spec.consumes.s3.S3ResourceSpec other =
                new io.ikanos.spec.consumes.s3.S3ResourceSpec("other", "x/{{file}}");
        other.setOperations(Map.of("read",
                new io.ikanos.spec.consumes.s3.S3OperationSpec("read", "head")));
        Map<String, io.ikanos.spec.consumes.s3.S3ResourceSpec> resources =
                new java.util.LinkedHashMap<>(spec.getResources());
        resources.put("other", other);
        spec.setResources(resources);

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new S3ClientAdapter(null, spec)).getMessage().contains("twice"));
    }

    @Test
    void spanShouldTargetTheEndpointAndTheBucket() throws Exception {
        adapter = new S3ClientAdapter(null, spec(KEYS, "{{file}}", "read:\n  action: get\n"));

        assertEquals("https://s3.eu-west-3.amazonaws.com/documents", adapter.spanTarget());
    }
}
