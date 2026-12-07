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
package io.ikanos.client.smithy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.OutputRepresentation;
import org.restlet.representation.StringRepresentation;
import software.amazon.eventstream.HeaderValue;
import software.amazon.eventstream.Message;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.contract.ContractResult;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Event streams of the Smithy consumed adapter, against an in-process Restlet upstream that frames
 * AWS event stream messages for {@code streamer.smithy}, as Restlet's {@code EventStreamTestCase}
 * does, and checks the chained SigV4 signature of each event it receives.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SmithyEventStreamTest {

    private static final MediaType EVENT_STREAM =
            MediaType.valueOf("application/vnd.amazon.eventstream");

    private static final String SECRET = "secret";

    private static final String OPERATIONS = """
            subscribe:
              description: Notes of a topic.
              operation: Subscribe
              timeoutMs: %d
              inputParameters:
                topic: { type: string, required: true }
                count: { type: integer }
                end: { type: string }
            publish:
              description: Publish notes.
              operation: Publish
              timeoutMs: 3000
              inputParameters:
                topic: { type: string, required: true }
                notes: { type: array, required: true, wireName: events, items: { type: object } }
            chat:
              description: Answers to notes.
              operation: Chat
              inputParameters:
                notes: { type: array, wireName: events, items: { type: object } }
            """;

    private static final String SIGV4 = """
            authentication:
              type: awsSigV4
              accessKeyId: AKIDEXAMPLE
              secretAccessKey: %s
              region: eu-west-1
            """.formatted(SECRET);

    /** The failure that ended the upstream's writing of a stream, if any. */
    private final CompletableFuture<Throwable> peerFailure = new CompletableFuture<>();

    private Component upstream;
    private int port;
    private SmithyConsumedAdapter adapter;

    @BeforeEach
    void startUpstream() throws Exception {
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, 0);
        upstream.getDefaultHost().attachDefault(new Peer());
        upstream.start();
        port = upstream.getServers().get(0).getActualPort();
    }

    @AfterEach
    void stop() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop();
    }

    private static Path model() throws URISyntaxException {
        // Relative to the working directory, the capability directory of an adapter built without
        // a capability
        return Path.of("").toAbsolutePath().relativize(Path.of(SmithyEventStreamTest.class
                .getClassLoader().getResource("streamer.smithy").toURI()));
    }

    private SmithyClientSpec spec(String operations, String extra) throws Exception {
        String yaml = """
                type: smithy
                namespace: streamer
                baseUri: "%s"
                model: "%s"
                service: "example.streamer#Streamer"
                %s
                operations:
                %s
                """.formatted("http://localhost:" + port, model().toString().replace('\\', '/'),
                extra.stripTrailing(),
                operations.indent(2).stripTrailing());
        return (SmithyClientSpec) IkanosMappers.yaml().readValue(yaml, ClientSpec.class);
    }

    private SmithyConsumedAdapter started(String extra, int timeoutMs) throws Exception {
        adapter = new SmithyConsumedAdapter(null, spec(OPERATIONS.formatted(timeoutMs), extra),
                Map.of());
        adapter.start();
        return adapter;
    }

    private SmithyConsumedAdapter started() throws Exception {
        return started("", 5000);
    }

    private static ConsumedResult call(SmithyConsumedAdapter adapter, String operation,
            Map<String, Object> values) throws Exception {
        return adapter.prepare(operation, new HashMap<>(values)).invoke();
    }

    private static List<Object> notes(String... texts) {
        List<Object> notes = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            notes.add(Map.of("note", Map.of("seq", i, "text", texts[i])));
        }
        return notes;
    }

    @Test
    void outputEventsShouldBeCollectedIntoAnArray() throws Exception {
        ConsumedResult result = call(started(), "subscribe", Map.of("topic", "news", "count", 3));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        JsonNode document = result.document();
        assertEquals("news", document.get("topic").asString());
        assertEquals(3, document.get("events").size(), document.toString());
        assertEquals(0, document.at("/events/0/note/seq").asInt());
        assertEquals("e2", document.at("/events/2/note/text").asString());
    }

    @Test
    void anEmptyOutputStreamShouldGiveAnEmptyArray() throws Exception {
        ConsumedResult result = call(started(), "subscribe", Map.of("topic", "news", "count", 0));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertTrue(result.document().get("events").isArray());
        assertEquals(0, result.document().get("events").size());
    }

    @Test
    void aModeledErrorEventShouldFailTheCallAsAModeledError() throws Exception {
        ConsumedResult result = call(started(), "subscribe",
                Map.of("topic", "news", "count", 1, "end", "fail"));

        assertEquals(502, result.status(), String.valueOf(result.reason()));
        assertEquals("out of news", result.reason());
        assertEquals("Failure", ((ContractResult) result).nativeCode());
    }

    @Test
    void anErrorMessageShouldFailWith502() throws Exception {
        ConsumedResult result = call(started(), "subscribe",
                Map.of("topic", "news", "count", 1, "end", "error"));

        assertEquals(502, result.status(), String.valueOf(result.reason()));
        assertTrue(result.reason().startsWith("The Smithy event stream failed"),
                result.reason());
    }

    @Test
    void aBrokenStreamShouldFailWith502() throws Exception {
        ConsumedResult result = call(started(), "subscribe",
                Map.of("topic", "news", "count", 2, "end", "abort"));

        assertEquals(502, result.status(), String.valueOf(result.reason()));
    }

    @Test
    void aStreamPastTheEventBoundShouldBeCancelledAndFailWith502() throws Exception {
        ConsumedResult result = call(started("", 30_000), "subscribe", Map.of("topic", "news"));

        assertEquals(502, result.status(), String.valueOf(result.reason()));
        assertTrue(result.reason().contains(SmithyConsumedAdapter.MAX_EVENTS + " events"),
                result.reason());
        assertNotNull(peerFailure.get(10, TimeUnit.SECONDS), "the upstream's writes fail");
    }

    @Test
    void aStreamPastTheByteBoundShouldBeCancelledAndFailWith502() throws Exception {
        SmithyConsumedAdapter started = started();
        started.maxEventBytes(50);
        ConsumedResult result = call(started, "subscribe", Map.of("topic", "news", "count", 5));

        assertEquals(502, result.status(), String.valueOf(result.reason()));
        assertTrue(result.reason().contains("50 bytes of event JSON"), result.reason());
    }

    @Test
    void aStreamThatDoesNotEndShouldTimeOutWith504AndBeCancelled() throws Exception {
        long start = System.nanoTime();
        ConsumedResult result = call(started("", 500), "subscribe",
                Map.of("topic", "news", "count", 1, "end", "stall"));

        assertEquals(504, result.status(), String.valueOf(result.reason()));
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertNotNull(peerFailure.get(10, TimeUnit.SECONDS), "the upstream's writes fail");
    }

    @Test
    void inputEventsShouldBeSentAndTheStreamEnded() throws Exception {
        ConsumedResult result = call(started(), "publish",
                Map.of("topic", "news", "notes", notes("a", "b", "c")));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("news:0=a,1=b,2=c", result.document().get("received").asString());
    }

    @Test
    void inputEventsShouldBeSignedOneByOneWithAwsSigV4() throws Exception {
        ConsumedResult result = call(started(SIGV4, 5000), "publish",
                Map.of("topic", "news", "notes", notes("a", "b")));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("news:0=a,1=b;end-signed", result.document().get("received").asString());
    }

    @Test
    void duplexEventsShouldBeSentAndTheAnswersCollected() throws Exception {
        ConsumedResult result = call(started(), "chat", Map.of("notes", notes("x", "y")));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("re:x", result.document().at("/events/0/note/text").asString());
        assertEquals("re:y", result.document().at("/events/1/note/text").asString());
        assertEquals(2, result.document().get("events").size());
    }

    @Test
    void anOptionalInputStreamLeftOutShouldSendAnEmptyStream() throws Exception {
        ConsumedResult result = call(started(), "chat", Map.of());

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(0, result.document().get("events").size());
    }

    @Test
    void anEmptyInputStreamShouldBeSent() throws Exception {
        ConsumedResult result = call(started(), "publish",
                Map.of("topic", "news", "notes", List.of()));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("news:", result.document().get("received").asString());
    }

    @Test
    void anEmptyInputStreamShouldBeEndedWithASignedFrameWithAwsSigV4() throws Exception {
        ConsumedResult result = call(started(SIGV4, 5000), "publish",
                Map.of("topic", "news", "notes", List.of()));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("news:;end-signed", result.document().get("received").asString());
    }

    @Test
    void anUpstreamThatStopsReadingShouldNotHoldTheCallPastItsTimeout() throws Exception {
        List<Object> notes = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            notes.add(Map.of("note", Map.of("seq", i, "text", "x".repeat(64 * 1024))));
        }
        SmithyConsumedAdapter started = started();
        long start = System.nanoTime();
        ConsumedResult result = call(started, "publish", Map.of("topic", "deaf", "notes", notes));

        assertTrue(System.nanoTime() - start < 8_000_000_000L,
                "the call ends at timeoutMs (3 s), status " + result.status());
        assertTrue(!result.isSuccessful(), String.valueOf(result.status()));
        // The client still calls the upstream
        ConsumedResult next = call(started, "subscribe", Map.of("topic", "news", "count", 1));
        assertEquals(200, next.status(), String.valueOf(next.reason()));
    }

    @Test
    void anEventWithSeveralMembersShouldBeRefusedBeforeTheCall() throws Exception {
        SmithyConsumedAdapter started = started();
        List<Object> events = List.of(Map.of("note", Map.of("text", "a"),
                "failure", Map.of("message", "b")));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> started.prepare("publish", new HashMap<>(Map.of("topic", "t",
                        "notes", events))));
        assertTrue(e.getMessage().contains("exactly one member of 'Notes'"), e.getMessage());
    }

    @Test
    void anUnknownEventShouldBeRefusedBeforeTheCall() throws Exception {
        SmithyConsumedAdapter started = started();
        List<Object> events = List.of(Map.of("comment", Map.of("text", "a")));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> started.prepare("publish", new HashMap<>(Map.of("topic", "t",
                        "notes", events))));
        assertTrue(e.getMessage().contains("'comment' is no event of 'Notes'"), e.getMessage());
    }

    @Test
    void constructorShouldRefuseAPathIntoAnEventStream() throws Exception {
        SmithyClientSpec spec = spec("""
                publish:
                  description: Publish one note.
                  operation: Publish
                  inputParameters:
                    topic: { type: string, required: true }
                    text: { type: string, required: true, wireName: events.note.text }
                """, "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new SmithyConsumedAdapter(null, spec, Map.of()));
        assertTrue(e.getMessage().contains("input 'text' targets 'events.note.text' in the event"
                + " stream 'events'"), e.getMessage());
    }

    @Test
    void constructorShouldRefuseAnEventStreamInputThatIsNoArray() throws Exception {
        SmithyClientSpec spec = spec("""
                publish:
                  description: Publish one note.
                  operation: Publish
                  inputParameters:
                    topic: { type: string, required: true }
                    note: { type: object, required: true, wireName: events }
                """, "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new SmithyConsumedAdapter(null, spec, Map.of()));
        assertTrue(e.getMessage().contains("with type array"), e.getMessage());
    }

    @Test
    void constructorShouldRefuseARequiredEventStreamThatNoInputFills() throws Exception {
        SmithyClientSpec spec = spec("""
                publish:
                  description: Publish.
                  operation: Publish
                  inputParameters:
                    topic: { type: string, required: true }
                """, "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new SmithyConsumedAdapter(null, spec, Map.of()));
        assertTrue(e.getMessage().contains("[events]"), e.getMessage());
    }

    /** The upstream, framing events as AWS event stream messages. */
    private final class Peer extends Restlet {

        @Override
        public void handle(Request request, Response response) {
            String path = request.getResourceRef().getPath();
            try {
                if (path.startsWith("/publish/")) {
                    publish(request, response, path.substring("/publish/".length()));
                } else if (path.startsWith("/subscribe/")) {
                    subscribe(request, response, path.substring("/subscribe/".length()));
                } else if (path.equals("/chat")) {
                    chat(request, response);
                } else {
                    response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            } catch (IOException | GeneralSecurityException e) {
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST, e.getMessage());
            }
        }

        /** Answers with the notes received, once the stream ends. */
        private void publish(Request request, Response response, String topic)
                throws IOException, GeneralSecurityException {
            if ("deaf".equals(topic)) {
                // Never reads the events: holds the request until the client gives up
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                return;
            }
            Signatures signatures = Signatures.of(request);
            List<String> texts = new ArrayList<>();
            boolean endSigned = false;
            try (InputStream in = request.getEntity().getStream()) {
                Message frame;
                while ((frame = readFrame(in)) != null) {
                    Message message = frame;
                    if (signatures != null) {
                        byte[] payload = signatures.verify(frame);
                        if (payload.length == 0) {
                            endSigned = true;
                            continue;
                        }
                        message = Message.decode(ByteBuffer.wrap(payload));
                    }
                    texts.add(noteText(message));
                }
            }
            response.getHeaders().add("x-received", topic + ":" + String.join(",", texts)
                    + (endSigned ? ";end-signed" : ""));
            response.setEntity(new StringRepresentation("{}", MediaType.APPLICATION_JSON));
        }

        /** Streams notes, then ends the stream as asked. */
        private void subscribe(Request request, Response response, String topic) {
            String countValue = request.getResourceRef().getQueryAsForm().getFirstValue("count");
            int count = countValue == null ? -1 : Integer.parseInt(countValue);
            String end = request.getResourceRef().getQueryAsForm().getFirstValue("end");
            response.getHeaders().add("x-topic", topic);
            response.setEntity(new OutputRepresentation(EVENT_STREAM) {
                @Override
                public void write(OutputStream out) throws IOException {
                    try {
                        for (int i = 0; count < 0 || i < count; i++) {
                            noteMessage(i, "e" + i).encode(out);
                            out.flush();
                        }
                        if ("stall".equals(end)) {
                            // Writes until the client goes away
                            for (int i = 0; ; i++) {
                                Thread.sleep(100);
                                noteMessage(i, "late").encode(out);
                                out.flush();
                                if (i > 600) {
                                    return;
                                }
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        peerFailure.complete(e);
                        throw e;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        peerFailure.complete(e);
                        return;
                    }
                    if ("fail".equals(end)) {
                        Map<String, HeaderValue> headers = new LinkedHashMap<>();
                        headers.put(":message-type", HeaderValue.fromString("exception"));
                        headers.put(":exception-type", HeaderValue.fromString("failure"));
                        headers.put(":content-type", HeaderValue.fromString("application/json"));
                        new Message(headers, json("{\"message\":\"out of news\"}")).encode(out);
                    } else if ("error".equals(end)) {
                        Map<String, HeaderValue> headers = new LinkedHashMap<>();
                        headers.put(":message-type", HeaderValue.fromString("error"));
                        headers.put(":error-code", HeaderValue.fromString("Gone"));
                        headers.put(":error-message", HeaderValue.fromString("gone"));
                        new Message(headers, new byte[0]).encode(out);
                    } else if ("abort".equals(end)) {
                        out.flush();
                        throw new IOException("Aborted by the peer");
                    }
                }
            });
        }

        /** Answers each note as it arrives. */
        private void chat(Request request, Response response)
                throws IOException, GeneralSecurityException {
            Signatures signatures = Signatures.of(request);
            InputStream in = request.getEntity() != null ? request.getEntity().getStream()
                    : InputStream.nullInputStream();
            response.setEntity(new OutputRepresentation(EVENT_STREAM) {
                @Override
                public void write(OutputStream out) throws IOException {
                    out.flush();
                    try (in) {
                        Message frame;
                        while ((frame = readFrame(in)) != null) {
                            Message message = frame;
                            if (signatures != null) {
                                byte[] payload = signatures.verify(frame);
                                if (payload.length == 0) {
                                    break;
                                }
                                message = Message.decode(ByteBuffer.wrap(payload));
                            }
                            int seq = message.getHeaders().get("seq").getInteger();
                            String text = noteText(message);
                            noteMessage(seq, "re:" + text.substring(text.indexOf('=') + 1))
                                    .encode(out);
                            out.flush();
                        }
                    } catch (GeneralSecurityException e) {
                        throw new IOException(e);
                    }
                }
            });
        }
    }

    private static Message noteMessage(int seq, String text) {
        Map<String, HeaderValue> headers = new LinkedHashMap<>();
        headers.put(":message-type", HeaderValue.fromString("event"));
        headers.put(":event-type", HeaderValue.fromString("note"));
        headers.put(":content-type", HeaderValue.fromString("application/json"));
        headers.put("seq", HeaderValue.fromInteger(seq));
        return new Message(headers, json("{\"text\":\"" + text + "\"}"));
    }

    /** The "seq=text" of a note message sent by the client. */
    private static String noteText(Message message) {
        String body = new String(message.getPayload(), StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("\"text\":\"([^\"]*)\"").matcher(body);
        return message.getHeaders().get("seq").getInteger() + "="
                + (matcher.find() ? matcher.group(1) : "?");
    }

    private static byte[] json(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** Reads a message, or returns null at the end of the stream. */
    private static Message readFrame(InputStream in) throws IOException {
        byte[] prelude = in.readNBytes(4);
        if (prelude.length == 0) {
            return null;
        }
        if (prelude.length < 4) {
            throw new EOFException("Truncated event stream message");
        }
        int length = ByteBuffer.wrap(prelude).getInt();
        byte[] rest = in.readNBytes(length - 4);
        if (rest.length < length - 4) {
            throw new EOFException("Truncated event stream message");
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream(length);
        frame.write(prelude);
        frame.write(rest);
        return Message.decode(ByteBuffer.wrap(frame.toByteArray()));
    }

    /**
     * Checks the SigV4 signature chain of the events of a request, seeded by the signature of the
     * request itself.
     */
    private static final class Signatures {

        private static final Pattern AUTHORIZATION = Pattern.compile(
                "Credential=[^/]+/([^,]+), SignedHeaders=([^,]+), Signature=(\\w+)");
        private static final DateTimeFormatter TIME = DateTimeFormatter
                .ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        private final String scope;
        private final byte[] key;
        private String previous;

        private Signatures(String scope, String signature) throws GeneralSecurityException {
            this.scope = scope;
            this.previous = signature;
            byte[] k = ("AWS4" + SECRET).getBytes(StandardCharsets.UTF_8);
            for (String segment : scope.split("/")) {
                k = hmac(k, segment);
            }
            this.key = k;
        }

        /** The signatures of a signed request, or {@code null} for an unsigned one. */
        static Signatures of(Request request) throws GeneralSecurityException {
            String authorization = request.getHeaders().getFirstValue("Authorization", true);
            if (authorization == null) {
                return null;
            }
            Matcher matcher = AUTHORIZATION.matcher(authorization);
            if (!matcher.find()) {
                throw new GeneralSecurityException("Unsigned request: " + authorization);
            }
            if (!"STREAMING-AWS4-HMAC-SHA256-EVENTS".equals(request.getHeaders()
                    .getFirstValue("x-amz-content-sha256", true))
                    || !matcher.group(2).contains("x-amz-content-sha256")) {
                throw new GeneralSecurityException("Not signed as an event stream");
            }
            return new Signatures(matcher.group(1), matcher.group(3));
        }

        /** Verifies the signature of an event, and returns the message it carries. */
        byte[] verify(Message envelope) throws GeneralSecurityException {
            HeaderValue date = envelope.getHeaders().get(":date");
            HeaderValue signature = envelope.getHeaders().get(":chunk-signature");
            if (date == null || signature == null) {
                throw new GeneralSecurityException("Unsigned event");
            }
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            HexFormat hex = HexFormat.of();
            String stringToSign = "AWS4-HMAC-SHA256-PAYLOAD\n" + TIME.format(date.getTimestamp())
                    + "\n" + scope + "\n" + previous + "\n"
                    + hex.formatHex(sha256.digest(Message.encodeHeaders(
                            Map.of(":date", date).entrySet())))
                    + "\n" + hex.formatHex(sha256.digest(envelope.getPayload()));
            byte[] expected = hmac(key, stringToSign);
            if (!MessageDigest.isEqual(expected, signature.getByteArray())) {
                throw new GeneralSecurityException("Bad event signature");
            }
            previous = hex.formatHex(expected);
            return envelope.getPayload();
        }

        private static byte[] hmac(byte[] key, String data) throws GeneralSecurityException {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        }
    }
}
