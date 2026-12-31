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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.FakeRetryTiming;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;

/**
 * Retries of a prepared HTTP call (#384) against a raw socket upstream, which can drop a
 * connection, on a clock that never waits.
 */
class HttpInvocationRetryTest {

    private static final String UNAVAILABLE = "HTTP/1.1 503 Service Unavailable\r\n"
            + "Content-Length: 4\r\nX-Attempt: refused\r\n\r\nbusy";
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
            + "Content-Length: 11\r\n\r\n{\"ok\":true}";
    /** Closes the connection without an answer. */
    private static final String DROP = "";

    private final FakeRetryTiming timing = new FakeRetryTiming();
    private final List<String> heads = new CopyOnWriteArrayList<>();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final List<Socket> open = new CopyOnWriteArrayList<>();
    /** The connections the client closed. */
    private final Semaphore closed = new Semaphore(0);
    private ServerSocket upstream;
    private String scheme = "http";
    private HttpClientAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        upstream = new ServerSocket(0);
        adapter = new HttpClientAdapter(null, new HttpClientSpec("aria",
                "http://localhost:" + upstream.getLocalPort(), null));
        adapter.setRetryPolicy(timing.policy(3));
        adapter.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        adapter.stop();
        upstream.close();
        for (Socket socket : open) {
            socket.close();
        }
    }

    /** Answers the requests in turn, whatever the connection they come on. */
    private void answer(String... answers) {
        List<String> left = new ArrayList<>(List.of(answers));
        Thread.startVirtualThread(() -> {
            try {
                while (true) {
                    Socket socket = upstream.accept();
                    open.add(socket);
                    Thread.startVirtualThread(() -> serve(socket, left));
                }
            } catch (java.io.IOException e) {
                // closed: the test is over
            }
        });
    }

    private void serve(Socket socket, List<String> left) {
        try {
            var in = socket.getInputStream();
            while (true) {
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    int b = in.read();
                    if (b < 0) {
                        return;
                    }
                    head.append((char) b);
                }
                var length = java.util.regex.Pattern.compile("(?i)content-length: (\\d+)")
                        .matcher(head);
                String body = length.find() ? new String(
                        in.readNBytes(Integer.parseInt(length.group(1))), StandardCharsets.UTF_8)
                        : "";
                String answer;
                synchronized (left) {
                    received.add(body);
                    heads.add(head.toString());
                    answer = left.isEmpty() ? OK : left.remove(0);
                }
                if (answer.equals(DROP)) {
                    socket.close();
                    return;
                }
                socket.getOutputStream().write(answer.getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            }
        } catch (java.io.IOException e) {
            // closed by the client, or the test is over
        } finally {
            closed.release();
        }
    }

    private HttpInvocation call(String method, Representation body) {
        Request request = new Request(Method.valueOf(method),
                scheme + "://localhost:" + upstream.getLocalPort() + "/Patient");
        request.setEntity(body);
        return new HttpInvocation(adapter,
                new HttpClientOperationSpec(null, method, "op", null), request);
    }

    @Test
    void invokeShouldSendAgainAfterADroppedConnection() throws Exception {
        answer(DROP, DROP, OK);

        ConsumedResult result = call("GET", null).invoke();

        assertEquals(200, result.status());
        assertEquals("{\"ok\":true}", result.text());
        assertEquals(3, received.size());
    }

    @Test
    void invokeShouldNotSendAPostAgainAfterADroppedConnection() throws Exception {
        answer(DROP, OK);

        assertTrue(call("POST", new StringRepresentation("{}")).invoke().noResponseReceived());
        assertEquals(1, received.size());
    }

    @Test
    void invokeShouldSendTheSameBodyAgain() throws Exception {
        answer(UNAVAILABLE, DROP, OK);

        ConsumedResult result = call("PUT", new StringRepresentation("{\"name\":\"Zoé\"}",
                MediaType.APPLICATION_JSON, null, org.restlet.data.CharacterSet.UTF_8)).invoke();

        assertEquals(200, result.status());
        assertEquals(List.of("{\"name\":\"Zoé\"}", "{\"name\":\"Zoé\"}", "{\"name\":\"Zoé\"}"),
                received);
        assertNull(result.header("X-Attempt"), "Nothing of a discarded answer is left");
    }

    @Test
    void invokeShouldDescribeTheBodyTheSameWayOnEachAttempt() throws Exception {
        answer(UNAVAILABLE, OK);
        adapter.setRetryPolicy(timing.policy(2));

        call("PUT", new StringRepresentation("{}", MediaType.APPLICATION_JSON)).invoke();
        adapter.setRetryPolicy(null);
        call("PUT", new StringRepresentation("{}", MediaType.APPLICATION_JSON)).invoke();

        assertEquals(3, heads.size());
        String asWithoutRetry = header(2, "Content-Type");
        assertEquals(List.of(asWithoutRetry, asWithoutRetry),
                List.of(header(0, "Content-Type"), header(1, "Content-Type")));
        assertEquals(List.of("2", "2"),
                List.of(header(0, "Content-Length"), header(1, "Content-Length")));
    }

    @Test
    void invokeShouldStillFollowARedirectThatKeepsTheBody() throws Exception {
        answer(UNAVAILABLE, "HTTP/1.1 307 Temporary Redirect\r\nContent-Length: 0\r\n"
                + "Location: http://localhost:" + upstream.getLocalPort() + "/moved\r\n\r\n",
                OK);

        assertEquals(200, call("PUT", new StringRepresentation("{}")).invoke().status());
        assertEquals(List.of("{}", "{}", "{}"), received);
        assertTrue(heads.get(2).startsWith("PUT /moved "), heads.get(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3", "execute-api"})
    void invokeShouldSignThePayloadOfEachAttempt(String service) throws Exception {
        answer(UNAVAILABLE, OK);
        AwsSigV4AuthenticationSpec aws = new AwsSigV4AuthenticationSpec();
        aws.setAccessKeyId("AKIAIOSFODNN7EXAMPLE");
        aws.setSecretAccessKey("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY".toCharArray());
        aws.setRegion("eu-west-3");
        aws.setService(service);
        adapter.stop();
        adapter = new HttpClientAdapter(null, new HttpClientSpec("aria",
                "http://localhost:" + upstream.getLocalPort(), aws));
        adapter.setRetryPolicy(timing.policy(3));
        HttpInvocation call = call("PUT", new StringRepresentation("{}"));
        adapter.setChallengeResponse(null, call.getRequest(),
                call.getRequest().getResourceRef().toString(), java.util.Map.of());

        assertEquals(200, call.invoke().status());

        assertEquals(List.of("{}", "{}"), received);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(header(attempt, "Authorization").startsWith("AWS4-HMAC-SHA256 "));
            if (service.equals("s3")) {
                assertEquals("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
                        header(attempt, "X-Amz-Content-Sha256"), "The SHA-256 of {}");
            }
        }
    }

    private String header(int request, String name) {
        return heads.get(request).lines()
                .filter(line -> line.regionMatches(true, 0, name + ":", 0, name.length() + 1))
                .map(line -> line.substring(name.length() + 1).trim())
                .findFirst().orElse("");
    }

    @Test
    void invokeShouldSendABinaryBodyAgain() throws Exception {
        answer(UNAVAILABLE, OK);

        assertEquals(200, call("PUT", new ByteArrayRepresentation(
                "%PDF".getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_PDF)).invoke()
                .status());
        assertEquals(List.of("%PDF", "%PDF"), received);
        assertEquals("application/pdf", header(1, "Content-Type"));
    }

    /** A connection lost once the handshake is done is no TLS failure. */
    @Test
    void invokeShouldSendAgainAfterADroppedTlsConnection() throws Exception {
        TestPki authority = TestPki.authority("Test CA");
        TestPki.Issued client = authority.client("ikanos-client");
        ConsumedMtlsAuthenticationSpec mtls = new ConsumedMtlsAuthenticationSpec();
        mtls.setClientCertificate(client.certificatePem());
        mtls.setClientPrivateKey(client.keyPem().toCharArray());
        mtls.setServerCertificateAuthorities(authority.authority().certificatePem());
        serveOverTls(authority.server(), mtls);
        answer(DROP, DROP, OK);

        ConsumedResult result = call("GET", null).invoke();

        assertEquals(200, result.status(), String.valueOf(result.failureCause()));
        assertEquals(3, received.size());
    }

    @Test
    void invokeShouldNotTryAgainAServerWhoseCertificateIsNotTrusted() throws Exception {
        serveOverTls(TestPki.authority("Unknown CA").server(), null);
        answer(OK);

        assertTrue(call("GET", null).invoke().noResponseReceived());
        assertEquals(0, timing.slept());
        assertEquals(1, open.size());
    }

    private void serveOverTls(TestPki.Issued server, ConsumedMtlsAuthenticationSpec mtls)
            throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("server", server.keys().getPrivate(), new char[0],
                new Certificate[] {server.certificate()});
        KeyManagerFactory keys =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        upstream.close();
        upstream = context.getServerSocketFactory().createServerSocket(0);
        scheme = "https";
        adapter.stop();
        adapter = new HttpClientAdapter(null, new HttpClientSpec("aria",
                "https://localhost:" + upstream.getLocalPort(), mtls));
        adapter.setRetryPolicy(timing.policy(3));
        adapter.start();
    }

    @Test
    void invokeShouldSendAnEmptyBodyAgain() throws Exception {
        answer(UNAVAILABLE, OK);

        assertEquals(200, call("PUT", new StringRepresentation("")).invoke().status());
        assertEquals(List.of("", ""), received);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3", "Wed, 30 Dec 2026 10:00:03 GMT"})
    void invokeShouldWaitTheRetryAfterHeader(String value) throws Exception {
        answer("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nRetry-After: " + value
                + "\r\n\r\n", OK);

        assertEquals(200, call("GET", null).invoke().status());
        assertEquals(3000, timing.slept());
    }

    @Test
    void invokeShouldNotSendAStreamBodyAgain() throws Exception {
        answer(UNAVAILABLE, OK);

        ConsumedResult result = call("PUT", new InputRepresentation(new ByteArrayInputStream(
                "stream".getBytes(StandardCharsets.UTF_8)), MediaType.TEXT_PLAIN, 6)).invoke();

        assertEquals(503, result.status());
        assertEquals("busy", result.text());
        assertEquals(List.of("stream"), received);
    }

    @Test
    void invokeShouldReleaseTheConnectionOfADiscardedAnswer() throws Exception {
        // Its body never ends, so that nothing but its release frees its connection
        String endless = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 100\r\n\r\nbusy";
        answer(endless, endless, OK);

        assertEquals(200, call("GET", null).invoke().status());
        assertEquals(3, received.size());
        assertTrue(closed.tryAcquire(2, 10, TimeUnit.SECONDS),
                "Both connections are closed: " + closed.availablePermits());
    }

    @Test
    void invokeShouldKeepTheStatusWithoutABodyWhenTheAdapterStopsDuringTheWait()
            throws Exception {
        answer(UNAVAILABLE, OK);
        timing.onSleep(() -> {
            try {
                adapter.stop();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        ConsumedResult result = call("GET", null).invoke();

        assertEquals(503, result.status());
        assertNull(result.text());
        assertEquals(1, received.size());
        assertTrue(adapter.getHttpClient().isStopped(), "No attempt started the client again");
    }

    @Test
    void invokeShouldTryARefusedConnectionAsManyTimesAsDeclared() throws Exception {
        upstream.close();

        ConsumedResult result = call("GET", null).invoke();

        assertEquals(1000, result.status());
        assertEquals(List.of(200L, 400L), timing.sleeps);
    }
}
