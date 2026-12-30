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
package io.ikanos.engine.aggregates;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.validation.FileInputs;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.FlowUploadSpec;
import io.ikanos.spec.aggregates.SemanticsSpec;
import io.ikanos.spec.aggregates.UploadPresignSpec;
import io.ikanos.spec.aggregates.UploadVerifySpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.util.JsonPathLimitException;
import io.ikanos.engine.util.JsonPathLimits;
import io.ikanos.engine.util.OperationStepExecutor;
import tools.jackson.databind.ObjectMapper;

class FlowUploadTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final Instant FAR = Instant.parse("2100-01-01T00:00:00Z");

    private static UploadPresignSpec presign() {
        UploadPresignSpec presign = new UploadPresignSpec();
        presign.setCall("storage.create-upload-url");
        presign.setUrl("$.uploadUrl");
        presign.setHeaders("$.headers");
        presign.setExpiresAt("$.expiresAt");
        return presign;
    }

    private static JsonNode answer(String json) throws Exception {
        return JSON.readTree(json);
    }

    private static InputParameterSpec fileInput(String... accept) {
        InputParameterSpec input = new InputParameterSpec();
        input.setName("scan");
        input.setType("file");
        input.getAccept().addAll(List.of(accept));
        return input;
    }

    @Test
    void targetOfShouldReadTheUrlHeadersAndExpiry() throws Exception {
        FlowUpload.Target target = FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1?sig=x",
                 "headers": {"Content-Type": "application/pdf"},
                 "expiresAt": "2026-11-27T11:00:00+01:00"}
                """), presign(), "scan", FAR);

        assertEquals("https://bucket.example.org/o/1?sig=x", target.url());
        assertEquals(Map.of("Content-Type", "application/pdf"), target.headers());
        assertEquals(Instant.parse("2026-11-27T10:00:00Z"), target.expiresAt());
    }

    @Test
    void targetOfShouldReadTheAnswerWithinTheBoundJsonPathLimits() throws Exception {
        JsonNode answer = answer("""
                {"uploadUrl": "https://bucket.example.org/o/1?sig=x", "extra": [1, 2, 3]}
                """);
        UploadPresignSpec presign = new UploadPresignSpec();
        presign.setCall("storage.create-upload-url");
        presign.setUrl("$..uploadUrl");
        try (JsonPathLimits.Scope limits = JsonPathLimits.bind(new JsonPathLimits(2, 10))) {
            assertThrows(JsonPathLimitException.class,
                    () -> FlowUpload.targetOf(answer, presign, "scan", FAR));
        }
        // Within the defaults the scan runs, and its list is no URL
        assertThrows(FileInputs.InvalidFileException.class,
                () -> FlowUpload.targetOf(answer, presign, "scan", FAR));
    }

    @Test
    void targetOfShouldDefaultToTheUrlMember() throws Exception {
        UploadPresignSpec presign = new UploadPresignSpec();
        presign.setCall("storage.create-upload-url");

        presign.setExpiresAt("$.expiresAt");

        FlowUpload.Target target = FlowUpload.targetOf(answer("""
                {"url": "https://bucket.example.org/o/1", "expiresAt": "2026-11-27T10:00:00Z"}
                """), presign, "scan", FAR);

        assertEquals("https://bucket.example.org/o/1", target.url());
        assertTrue(target.headers().isEmpty());
    }

    @Test
    void targetOfShouldRefuseAPlainHttpUrlOnAnotherHost() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(
                answer("{\"uploadUrl\": \"http://bucket.example.org/o/1\"}"), presign(), "scan", FAR));
    }

    @Test
    void targetOfShouldRefuseAMissingUrl() {
        assertThrows(FileInputs.InvalidFileException.class,
                () -> FlowUpload.targetOf(answer("{}"), presign(), "scan", FAR));
    }

    @Test
    void targetOfShouldRefuseAnAuthorizationHeader() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1",
                 "headers": {"Authorization": "Bearer secret"}}
                """), presign(), "scan", FAR));
    }

    @Test
    void targetOfShouldRefuseAnExpiryThatIsNotATimestamp() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1", "expiresAt": "soon"}
                """), presign(), "scan", FAR));
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1", "expiresAt": 1798000000}
                """), presign(), "scan", FAR));
    }

    @Test
    void targetOfShouldRefuseAnAnswerWithoutAnExpiry() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1"}
                """), presign(), "scan", FAR));
        UploadPresignSpec undeclared = new UploadPresignSpec();
        undeclared.setCall("storage.create-upload-url");
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"url": "https://bucket.example.org/o/1", "expiresAt": "2026-11-27T10:00:00Z"}
                """), undeclared, "scan", FAR));
    }

    private static FlowUpload flowUpload() {
        return new FlowUpload(new FlowUploadSpec(), null, "documents", "documents.import-scan",
                null);
    }

    @Test
    void isGloballyReachableShouldRefuseLoopbackPrivateAndSpecialPurposeAddresses()
            throws Exception {
        for (String address : new String[] {"127.0.0.1", "10.1.2.3", "172.16.0.1",
            "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "198.18.0.1",
            "203.0.113.5", "240.0.0.1", "::1", "fe80::1", "fc00::1", "fd12:3456::1",
            "2001:db8::1", "ff02::1"}) {
            assertFalse(FlowUpload.isGloballyReachable(java.net.InetAddress.getByName(address)),
                    address);
        }
        for (String address : new String[] {"93.184.216.34", "8.8.8.8", "2606:4700::1111",
            "2001:4860:4860::8888", "2002:5db8:d822::1"}) {
            assertTrue(FlowUpload.isGloballyReachable(java.net.InetAddress.getByName(address)),
                    address);
        }
    }

    @Test
    void isGloballyReachableShouldRefuseTheIpv6RangesThatEmbedOrReserveAddresses()
            throws Exception {
        // IPv4-compatible and IPv4-translated (Java keeps both as IPv6, unlike ::ffff:a.b.c.d),
        // discard-only, and the IETF protocol assignments (Teredo, benchmarking, ORCHID)
        for (String address : new String[] {"::7f00:1", "::a9fe:a9fe", "::ffff:0:7f00:1",
            "100::1", "2001::1", "2001:0:4136:e378::1", "2001:2::1", "2001:10::1",
            "2001:1ff::1"}) {
            java.net.InetAddress parsed = java.net.InetAddress.getByName(address);

            assertTrue(parsed instanceof java.net.Inet6Address, address);
            assertFalse(FlowUpload.isGloballyReachable(parsed), address);
        }
    }

    @Test
    void isGloballyReachableShouldAcceptPublicIpv6AddressesNextToTheRefusedRanges()
            throws Exception {
        // 2001:200::/23 starts right after 2001::/23, 2001:4860::/32 sits further in 2001::/16,
        // 2001:db9:: follows 2001:db8::/32, and a public prefix whose low bits look like
        // ::ffff:0:a.b.c.d or ::a.b.c.d embeds nothing
        for (String address : new String[] {"2001:200::1", "2001:4860:4860::8888",
            "2001:db9::1", "2001:4860::ffff:0:808:808", "2001:4860::808:808",
            "2620:fe::fe"}) {
            assertTrue(FlowUpload.isGloballyReachable(java.net.InetAddress.getByName(address)),
                    address);
        }
    }

    @Test
    void openShouldCheckTheConnectedPeerOfAnHttpsTargetThatNoAllowlistNames()
            throws Exception {
        java.net.HttpURLConnection connection =
                flowUpload().open(java.net.URI.create("https://bucket.example.org/o/1"));

        assertTrue(((javax.net.ssl.HttpsURLConnection) connection)
                .getSSLSocketFactory() instanceof FlowUpload.ReachableOnly);
        assertFalse(connection.getInstanceFollowRedirects());
    }

    @Test
    void openShouldLeaveAnHttpsTargetThatAnAllowlistNamesToTheDefaultSocketFactory()
            throws Exception {
        FlowUpload upload = flowUpload();
        upload.allowTransferTo(uri -> "storage.internal".equals(uri.getHost()));

        java.net.HttpURLConnection connection =
                upload.open(java.net.URI.create("https://storage.internal/o/1"));

        assertFalse(((javax.net.ssl.HttpsURLConnection) connection)
                .getSSLSocketFactory() instanceof FlowUpload.ReachableOnly);
    }

    @Test
    void transferShouldGiveUpAtItsDeadlineWhenTheTargetStopsReading() throws Exception {
        // The read timeout bounds each read, never a body write: a target that accepts the
        // connection and reads nothing must not hold the call past the transfer's deadline
        try (java.net.ServerSocket server = new java.net.ServerSocket()) {
            server.setReceiveBufferSize(4096);
            server.bind(new java.net.InetSocketAddress(
                    java.net.InetAddress.getLoopbackAddress(), 0));
            java.util.List<java.net.Socket> held =
                    new java.util.concurrent.CopyOnWriteArrayList<>();
            Thread.ofVirtual().start(() -> {
                try {
                    held.add(server.accept());
                } catch (java.io.IOException e) {
                    // The server closed
                }
            });
            int port = server.getLocalPort();
            FlowUpload upload = flowUpload();
            upload.allowTransferTo(uri -> uri.getPort() == port);
            upload.transferTimeout(java.time.Duration.ofMillis(500));
            FlowUpload.Target target = new FlowUpload.Target(
                    "http://127.0.0.1:" + port + "/o/1", Map.of(), FAR);
            byte[] bytes = new byte[64 * 1024 * 1024];

            try {
                org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                        java.time.Duration.ofSeconds(30),
                        () -> assertThrows(Exception.class,
                                () -> upload.transfer("scan", target, bytes)));
            } finally {
                for (java.net.Socket socket : held) {
                    socket.close();
                }
            }
        }
    }

    @Test
    void checkTransferAddressShouldRefuseAnAddressThatIsNotGloballyReachable() {
        FlowUpload upload = flowUpload();

        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("https://127.0.0.1/o/1")));
        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("https://169.254.169.254/latest")));
        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("http://127.0.0.1:9000/o/1")));
        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("http://93.184.216.34/o/1")));
    }

    @Test
    void checkTransferAddressShouldAcceptAnAddressThatAnOperatorAllowlistNames() {
        FlowUpload upload = flowUpload();
        upload.allowTransferTo(uri -> "127.0.0.1".equals(uri.getHost()) && uri.getPort() == 9000);

        assertDoesNotThrow(() -> upload.checkTransferAddress("scan",
                java.net.URI.create("http://127.0.0.1:9000/o/1")));
        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("http://127.0.0.1:9001/o/1")));
    }

    /** A socket that reports the peer it connected to and records that it was closed. */
    private static final class PeerSocket extends java.net.Socket {
        private final java.net.InetAddress peer;
        private boolean closed;

        PeerSocket(String address) throws java.net.UnknownHostException {
            this.peer = java.net.InetAddress.getByName(address);
        }

        @Override
        public java.net.InetAddress getInetAddress() {
            return peer;
        }

        @Override
        public synchronized void close() {
            closed = true;
        }
    }

    @Test
    void checkConnectedShouldRefuseAndCloseAConnectionToAnAddressThatIsNotGloballyReachable()
            throws Exception {
        // The lookup of the check may have answered a public address: what counts is the peer
        // the connection reached, whatever name it was opened for
        for (String address : new String[] {"127.0.0.1", "169.254.169.254", "10.0.0.5", "::1",
                "fd00::1"}) {
            PeerSocket socket = new PeerSocket(address);

            assertThrows(java.io.IOException.class, () -> FlowUpload.checkConnected(socket),
                    address);
            assertTrue(socket.closed, address);
        }
    }

    @Test
    void checkConnectedShouldAcceptAConnectionToAGloballyReachableAddress() throws Exception {
        PeerSocket socket = new PeerSocket("93.184.216.34");

        assertDoesNotThrow(() -> FlowUpload.checkConnected(socket));
        assertFalse(socket.closed);
    }

    @Test
    void theTlsSocketFactoryShouldCheckTheConnectedPeerBeforeWrappingTheSocket() throws Exception {
        FlowUpload.ReachableOnly factory = new FlowUpload.ReachableOnly(
                (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault());
        PeerSocket rebound = new PeerSocket("127.0.0.1");

        assertThrows(java.io.IOException.class,
                () -> factory.createSocket(rebound, "bucket.example.org", 443, true));
        assertTrue(rebound.closed);
        assertThrows(java.io.IOException.class,
                () -> factory.createSocket("bucket.example.org", 443));
    }

    @Test
    void allowTransferToShouldCombineTheAllowlistsOfSeveralAdaptersWithOr() {
        // Several adapters may share a flow: a target is allowed when any of them allows it
        FlowUpload upload = flowUpload();
        upload.allowTransferTo(uri -> uri.getPort() == 9000);
        upload.allowTransferTo(uri -> uri.getPort() == 9001);

        assertDoesNotThrow(() -> upload.checkTransferAddress("scan",
                java.net.URI.create("http://127.0.0.1:9000/o/1")));
        assertDoesNotThrow(() -> upload.checkTransferAddress("scan",
                java.net.URI.create("http://127.0.0.1:9001/o/1")));
        assertThrows(FileInputs.InvalidFileException.class, () -> upload.checkTransferAddress(
                "scan", java.net.URI.create("http://127.0.0.1:9002/o/1")));
        // A later call adds to the earlier ones, it never replaces them, and null adds nothing
        upload.allowTransferTo(null);
        assertDoesNotThrow(() -> upload.checkTransferAddress("scan",
                java.net.URI.create("http://127.0.0.1:9000/o/1")));
    }

    @Test
    void theTlsSocketFactoryShouldStopAConnectionToAnUnreachableAddressBeforeTheHandshake()
            throws Exception {
        // End to end through the JDK's HTTPS connection: it opens a plain socket, connects it
        // (here to loopback, which a lookup of a public name could be made to return), and only
        // then asks the factory to wrap it. Nothing may be sent to the server.
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            java.util.concurrent.atomic.AtomicInteger received =
                    new java.util.concurrent.atomic.AtomicInteger(-2);
            Thread accept = Thread.ofVirtual().start(() -> {
                try (java.net.Socket client = server.accept()) {
                    client.setSoTimeout(2000);
                    received.set(client.getInputStream().read());
                } catch (java.io.IOException e) {
                    received.set(-3);
                }
            });
            javax.net.ssl.HttpsURLConnection connection = (javax.net.ssl.HttpsURLConnection)
                    java.net.URI.create("https://127.0.0.1:" + server.getLocalPort() + "/o/1")
                            .toURL().openConnection(java.net.Proxy.NO_PROXY);
            connection.setSSLSocketFactory(new FlowUpload.ReachableOnly(
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault()));
            connection.setRequestMethod("PUT");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(1);

            java.io.IOException refused = assertThrows(java.io.IOException.class, () -> {
                try (java.io.OutputStream body = connection.getOutputStream()) {
                    body.write(1);
                }
                connection.getResponseCode();
            });

            assertTrue(refused.getMessage().contains("not globally reachable"),
                    String.valueOf(refused));
            accept.join(5000);
            assertEquals(-1, received.get(), "The server saw a connection but no byte");
        }
    }

    @Test
    void targetOfShouldRefuseAUrlThatExpiresAfterTheRequestState() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1",
                 "expiresAt": "2026-11-27T10:10:01Z"}
                """), presign(), "scan", Instant.parse("2026-11-27T10:10:00Z")));
    }

    @Test
    void targetOfShouldAcceptAUrlThatExpiresWithTheRequestState() throws Exception {
        FlowUpload.Target target = FlowUpload.targetOf(answer("""
                {"uploadUrl": "https://bucket.example.org/o/1",
                 "expiresAt": "2026-11-27T10:10:00Z"}
                """), presign(), "scan", Instant.parse("2026-11-27T10:10:00Z"));

        assertEquals(Instant.parse("2026-11-27T10:10:00Z"), target.expiresAt());
    }

    @Test
    void checkAnswerShouldReadSizeAndTypeFromTheJsonAnswer() {
        assertDoesNotThrow(() -> FlowUpload.checkAnswer(
                answer(200, "{\"size\": 42, \"contentType\": \"application/pdf\"}", Map.of()),
                jsonVerify("$.size", "$.contentType"), fileInput("application/pdf"), 42));
    }

    @Test
    void checkAnswerShouldRefuseAnotherSizeInTheJsonAnswer() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.checkAnswer(
                answer(200, "{\"size\": 41, \"contentType\": \"application/pdf\"}", Map.of()),
                jsonVerify("$.size", "$.contentType"), fileInput("application/pdf"), 42));
    }

    @Test
    void checkAnswerShouldRefuseAJsonAnswerWithoutTheSize() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.checkAnswer(
                answer(200, "{\"contentType\": \"application/pdf\"}", Map.of()),
                jsonVerify("$.size", "$.contentType"), fileInput("application/pdf"), 42));
    }

    @Test
    void checkAnswerShouldReadTheTypeFromItsHeaderWhenOnlySizeIsMapped() {
        assertDoesNotThrow(() -> FlowUpload.checkAnswer(
                answer(200, "{\"size\": 42}", Map.of("Content-Type", "application/pdf")),
                jsonVerify("$.size", null), fileInput("application/pdf"), 42));
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.checkAnswer(
                answer(200, "{\"size\": 42}", Map.of("Content-Type", "text/html")),
                jsonVerify("$.size", null), fileInput("application/pdf"), 42));
    }

    @Test
    void checkAnswerShouldReadTheSizeFromItsHeaderWhenOnlyTypeIsMapped() {
        assertDoesNotThrow(() -> FlowUpload.checkAnswer(
                answer(200, "{\"contentType\": \"application/pdf\"}",
                        Map.of("Content-Length", "42")),
                jsonVerify(null, "$.contentType"), fileInput("application/pdf"), 42));
    }

    @Test
    void checkAnswerShouldRefuseAnUnsuccessfulAnswer() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.checkAnswer(
                answer(404, "", Map.of()), jsonVerify(null, null), fileInput(), 42));
    }

    private static UploadVerifySpec jsonVerify(String size, String mimeType) {
        UploadVerifySpec verify = new UploadVerifySpec();
        verify.setCall("storage.stat-object");
        verify.setSize(size);
        verify.setMimeType(mimeType);
        return verify;
    }

    /** A verify answer: its status, JSON body and headers. */
    private static ConsumedResult answer(int status, String body, Map<String, String> headers) {
        return new ConsumedResult() {
            @Override
            public Outcome outcome() {
                return Outcome.fromHttpStatus(status);
            }

            @Override
            public int status() {
                return status;
            }

            @Override
            public String reason() {
                return null;
            }

            @Override
            public boolean hasBody() {
                return !body.isEmpty();
            }

            @Override
            public String mediaType() {
                return "application/json";
            }

            @Override
            public String text() {
                return body;
            }

            @Override
            public JsonNode document() {
                return body.isEmpty() ? null : JSON.readTree(body);
            }

            @Override
            public byte[] bytes(long maxBytes) {
                return body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }

            @Override
            public ConsumedOperationView operation() {
                return ConsumedOperationView.NONE;
            }

            @Override
            public String header(String name) {
                return headers.entrySet().stream()
                        .filter(header -> header.getKey().equalsIgnoreCase(name))
                        .map(Map.Entry::getValue).findFirst().orElse(null);
            }
        };
    }

    @Test
    void isUploadUrlShouldAcceptHttpsAndLoopbackHttpOnly() {
        assertTrue(FlowUpload.isUploadUrl("https://bucket.example.org/o/1"));
        assertTrue(FlowUpload.isUploadUrl("http://127.0.0.1:9000/o/1"));
        assertTrue(FlowUpload.isUploadUrl("http://localhost:9000/o/1"));
        assertTrue(FlowUpload.isUploadUrl("http://[::1]:9000/o/1"));
        assertFalse(FlowUpload.isUploadUrl("http://10.0.0.1/o/1"));
        assertFalse(FlowUpload.isUploadUrl("https://user:pw@bucket.example.org/o/1"));
        assertFalse(FlowUpload.isUploadUrl("/relative/path"));
        assertFalse(FlowUpload.isUploadUrl("ftp://bucket.example.org/o/1"));
    }

    @Test
    void isSendableHeaderShouldRefuseCredentialsAndOverrides() {
        assertTrue(FlowUpload.isSendableHeader("Content-Type", "application/pdf"));
        assertTrue(FlowUpload.isSendableHeader("x-amz-checksum-sha256", "abc="));
        assertFalse(FlowUpload.isSendableHeader("Cookie", "a=b"));
        assertFalse(FlowUpload.isSendableHeader("Host", "evil.example"));
        assertFalse(FlowUpload.isSendableHeader("X-Forwarded-For", "1.2.3.4"));
        assertFalse(FlowUpload.isSendableHeader("X-HTTP-Method-Override", "DELETE"));
        assertFalse(FlowUpload.isSendableHeader("Bad Name", "x"));
        assertFalse(FlowUpload.isSendableHeader("X-Note", "line\r\nInjected: 1"));
    }

    @Test
    void checkVerifiedShouldAcceptTheDeclaredSizeAndAnAcceptedType() {
        assertDoesNotThrow(() -> FlowUpload.checkVerified(fileInput("application/pdf"), 42, "42",
                "application/pdf; charset=binary"));
    }

    @Test
    void checkVerifiedShouldRefuseAnotherSize() {
        assertThrows(FileInputs.InvalidFileException.class,
                () -> FlowUpload.checkVerified(fileInput(), 42, "41", null));
    }

    @Test
    void checkVerifiedShouldRefuseAnUnknownSize() {
        assertThrows(FileInputs.InvalidFileException.class,
                () -> FlowUpload.checkVerified(fileInput(), 42, null, null));
    }

    @Test
    void checkVerifiedShouldRefuseATypeTheInputDoesNotAccept() {
        assertThrows(FileInputs.InvalidFileException.class, () -> FlowUpload.checkVerified(
                fileInput("application/pdf"), 42, "42", "text/html"));
    }

    @Test
    void checkVerifiedShouldRefuseAMissingTypeWhenTheInputRestrictsIt() {
        assertThrows(FileInputs.InvalidFileException.class,
                () -> FlowUpload.checkVerified(fileInput("application/pdf"), 42, "42", null));
    }

    @Test
    void checkVerifiedShouldIgnoreTheTypeWhenTheInputTakesAny() {
        assertDoesNotThrow(() -> FlowUpload.checkVerified(fileInput(), 42, "42", null));
    }

    @Test
    void singleUseShouldHoldUnlessTheFlowIsIdempotentOrSafe() {
        assertTrue(upload(null).singleUse());
        assertTrue(upload(new SemanticsSpec(null, false, null)).singleUse());
        assertFalse(upload(new SemanticsSpec(null, true, null)).singleUse());
        assertFalse(upload(new SemanticsSpec(true, null, null)).singleUse());
    }

    @Test
    void checkUploadShouldRefuseAFlowThatTakesNoFile() {
        AggregateFlowSpec spec = new AggregateFlowSpec();
        spec.setName("import");
        spec.setUpload(fullUpload());

        assertThrows(IllegalArgumentException.class,
                () -> AggregateFlow.checkUpload(spec, "documents"));
    }

    @Test
    void checkUploadShouldRefuseAnUploadWithoutVerify() {
        AggregateFlowSpec spec = new AggregateFlowSpec();
        spec.setName("import");
        spec.setInputParameters(Map.of("scan", fileInput()));
        spec.setUpload(new FlowUploadSpec(presign(), null));

        assertThrows(IllegalArgumentException.class,
                () -> AggregateFlow.checkUpload(spec, "documents"));
    }

    @Test
    void presignAndVerifyShouldReadTheirAnswersWithinTheJsonPathLimitsOfTheExecutor()
            throws Exception {
        String body = "{\"uploadUrl\": \"https://bucket.example.org/o/1\", \"size\": 42,"
                + " \"extra\": [1, 2, 3]}";
        OperationStepExecutor executor = new OperationStepExecutor(null) {
            @Override
            public ConsumedResult execute(io.ikanos.spec.exposes.ServerCallSpec call,
                    Map<String, io.ikanos.spec.util.OperationStepSpec> steps,
                    Map<String, Object> parameters, String entityLabel, String namespace) {
                return answer(200, body, Map.of());
            }

            @Override
            public JsonPathLimits jsonPathLimits() {
                return new JsonPathLimits(2, 10);
            }
        };
        UploadPresignSpec presign = new UploadPresignSpec();
        presign.setCall("storage.create-upload-url");
        presign.setUrl("$..uploadUrl");
        FlowUpload upload = new FlowUpload(new FlowUploadSpec(presign, jsonVerify("$..size",
                null)), executor, "documents", "documents.import", null);

        assertThrows(JsonPathLimitException.class,
                () -> upload.presign(Map.of(), "scan", Map.of(), FAR));
        assertThrows(JsonPathLimitException.class,
                () -> upload.verify(Map.of(), fileInput(), Map.of(), 42));
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.current(), "the scope is closed");
    }

    private static FlowUploadSpec fullUpload() {
        UploadVerifySpec verify = new UploadVerifySpec();
        verify.setCall("storage.head-object");
        return new FlowUploadSpec(presign(), verify);
    }

    private static FlowUpload upload(SemanticsSpec semantics) {
        return new FlowUpload(fullUpload(), null, "documents", "documents.import", semantics);
    }
}
