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
package io.ikanos.engine.events;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.restlet.Request;
import org.restlet.data.Header;
import org.restlet.data.ServerSentEvent;
import org.restlet.engine.header.HeaderUtils;
import org.restlet.ext.websocket.WebSocketClient;
import org.restlet.ext.websocket.WebSocketMessage;
import org.restlet.ext.websocket.WebSocketSession;
import org.restlet.representation.EventStreamReader;
import org.restlet.representation.EventStreamReader.EventStreamSource;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;
import org.restlet.util.Series;

import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.HttpInvocation;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventExpressions;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * How a {@code stream} source connects (plan item 19): each connection is a request the HTTP
 * adapter prepares for the declared operation, with the {@code with} inputs and the checkpoint as
 * {@code {{cursor}}}, so it carries the operation's URL, headers and authentication.
 *
 * <ul>
 * <li>{@code sse}: the request is sent through the adapter's client and read with Restlet's
 * {@link EventStreamReader}, which checks the answer (a 2xx {@code text/event-stream}; a 204 ends
 * the stream), honours the server's {@code retry:}, and opens the stream again after a drop as
 * {@link #RECONNECT} says, sending the last event ID it read as {@code Last-Event-ID}. The first
 * connection sends the checkpoint as {@code Last-Event-ID} when the source's cursor is the event
 * ID (no {@code cursor} declared).</li>
 * <li>{@code websocket}: the request's URL, with {@code ws} for {@code http} and {@code wss} for
 * {@code https}, is opened with Restlet's {@link WebSocketClient}, with the request's headers
 * (its authentication included) on the handshake. The {@code subscribe} text, rendered with the
 * checkpoint ({@code cursor}), the {@code with} inputs and the capability bindings, is sent
 * first. A session that ends is not opened again here: the source opens a
 * new one, with the latest checkpoint in its URL.</li>
 * </ul>
 */
final class StreamConnections {

    /**
     * The reconnection of an SSE stream: from 1 s, doubling up to 30 s, three attempts in a row
     * before the source's own backoff takes over (and renews its lease claim).
     */
    static final ReconnectPolicy RECONNECT = ReconnectPolicy.DEFAULT.withMaxAttempts(3);

    /** The longest text message a WebSocket stream takes, in bytes. */
    static final int MAX_MESSAGE_BYTES = 1024 * 1024;

    /** The handshake headers a WebSocket client sets itself, or that describe no handshake. */
    private static final Set<String> NOT_ON_HANDSHAKE = Set.of("host", "connection", "upgrade",
            "content-length", "content-type", "transfer-encoding", "accept-encoding", "accept",
            "te", "trailer", "keep-alive", "expect");

    private static final Logger LOGGER = Logger.getLogger(StreamConnections.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private StreamConnections() {
    }

    /**
     * The opener of a stream source.
     *
     * @param name the source's event name, for the logs
     * @param adapter the HTTP adapter of the source, looked up on use: the client adapters are
     *        built after the events runtime
     * @param webSockets the WebSocket client of the source, started on first use
     */
    static StreamSource.Opener of(String name, EventDeliverySpec delivery,
            Supplier<HttpClientAdapter> adapter, Supplier<WebSocketClient> webSockets) {
        String call = delivery.getCall();
        String operation = call.substring(call.indexOf('.') + 1);
        String namespace = call.substring(0, call.indexOf('.'));
        if (EventDeliverySpec.WEBSOCKET.equals(delivery.getProtocol())) {
            return cursor -> {
                String from = cursor.get();
                HttpClientAdapter http = adapter.get();
                Map<String, Object> parameters = parameters(namespace, delivery, from);
                return websocket(name, delivery, request(http, operation, parameters),
                        webSockets.get(), ConsumedAuthentication.withBindings(parameters,
                                http.getCapability() != null
                                        ? http.getCapability().getBindings() : null));
            };
        }
        // The checkpoint is the last event ID when no other cursor is declared
        boolean eventIdCursor = delivery.getCursor() == null;
        return cursor -> sse(name, adapter.get(),
                () -> request(adapter.get(), operation,
                        parameters(namespace, delivery, cursor.get())),
                eventIdCursor ? cursor.get() : null);
    }

    /** The parameters of one connection: the checkpoint as {@code cursor}, and {@code with}. */
    static Map<String, Object> parameters(String namespace, EventDeliverySpec delivery,
            String cursor) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(PollSource.CURSOR, cursor == null ? "" : cursor);
        OperationStepExecutor.mergeWithParameters(delivery.getWith(), parameters, namespace);
        return parameters;
    }

    /** The request of one connection. */
    static Request request(HttpClientAdapter adapter, String operation,
            Map<String, Object> parameters) {
        HttpInvocation invocation = adapter.prepare(operation, parameters);
        if (invocation == null) {
            throw new IllegalArgumentException("Consumed adapter '" + adapter.getNamespace()
                    + "' has no operation '" + operation + "'");
        }
        return invocation.getRequest();
    }

    // ---------------------------------------------------------------------------------------
    // Server-Sent Events
    // ---------------------------------------------------------------------------------------

    private static StreamSource.Messages sse(String name, HttpClientAdapter adapter,
            Supplier<Request> requests, String resumeFrom) throws IOException {
        EventStreamSource opened = EventStreamSource.of(adapter.getHttpClient(), requests);
        EventStreamSource source = id -> opened.open(id.isEmpty() && resumeFrom != null
                ? resumeFrom : id);
        EventStreamReader reader = new EventStreamReader(source, RECONNECT,
                new ReconnectListener() {
                    @Override
                    public void onDisconnect(Throwable cause) {
                        LOGGER.log(Level.INFO, () -> "The stream of event source '" + name
                                + "' dropped" + (cause == null ? "" : ": " + cause)
                                + "; opening it again");
                    }
                });
        return new StreamSource.Messages() {
            @Override
            public ObjectNode next() throws IOException {
                while (true) {
                    ServerSentEvent event = reader.readEvent();
                    if (event == null) {
                        return null;
                    }
                    if (event.getData() == null) {
                        // A comment or a retry field alone, such as a heartbeat
                        continue;
                    }
                    ObjectNode document = MAPPER.createObjectNode();
                    if (event.getId() != null && !event.getId().isEmpty()) {
                        document.put(EventExpressions.ID, event.getId());
                    }
                    document.put(EventExpressions.STREAM_EVENT,
                            event.getEvent() == null ? "message" : event.getEvent());
                    document.set(EventExpressions.DATA, parse(event.getData()));
                    return document;
                }
            }

            @Override
            public void close() {
                try {
                    reader.close();
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, e, () -> "Closing the stream of event source '"
                            + name + "' failed");
                }
            }
        };
    }

    // ---------------------------------------------------------------------------------------
    // WebSocket
    // ---------------------------------------------------------------------------------------

    private static StreamSource.Messages websocket(String name, EventDeliverySpec delivery,
            Request request, WebSocketClient client, Map<String, Object> values)
            throws IOException {
        URI uri = webSocketUri(request.getResourceRef().toString());
        WebSocketSession session = client.connect(uri, List.of(), handshakeHeaders(request));
        try {
            if (delivery.getSubscribe() != null) {
                session.sendText(Resolver.resolveMustacheTemplate(delivery.getSubscribe(),
                        values));
            }
        } catch (IOException | RuntimeException e) {
            closeQuietly(session, name);
            throw e;
        }
        return new StreamSource.Messages() {
            @Override
            public ObjectNode next() throws IOException {
                while (true) {
                    WebSocketMessage message = session.receive();
                    if (message == null) {
                        return null;
                    }
                    if (!message.isText()) {
                        LOGGER.log(Level.FINE, () -> "A binary message of event source '" + name
                                + "' is skipped");
                        continue;
                    }
                    ObjectNode document = MAPPER.createObjectNode();
                    document.set(EventExpressions.DATA, parse(message.getText()));
                    return document;
                }
            }

            @Override
            public void close() {
                closeQuietly(session, name);
            }
        };
    }

    private static void closeQuietly(WebSocketSession session, String name) {
        try {
            session.close();
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.FINE, e, () -> "Closing the stream of event source '" + name
                    + "' failed");
        }
    }

    /**
     * The WebSocket URI of an HTTP URL: {@code ws} for {@code http}, {@code wss} for
     * {@code https}.
     */
    static URI webSocketUri(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String ws = switch (scheme) {
            case "http", "ws" -> "ws";
            case "https", "wss" -> "wss";
            default -> throw new IllegalArgumentException("A websocket stream needs an http or"
                    + " https URL, not '" + scheme + "'");
        };
        return URI.create(ws + url.substring(scheme.length()));
    }

    /**
     * The headers of the prepared request that belong on the handshake: those the adapter
     * declares and its authentication, as Restlet would send them, without the ones the
     * WebSocket client sets itself.
     */
    static Map<String, String> handshakeHeaders(Request request) {
        Series<Header> headers = new Series<>(Header.class);
        HeaderUtils.addGeneralHeaders(request, headers);
        HeaderUtils.addRequestHeaders(request, headers);
        Map<String, String> handshake = new LinkedHashMap<>();
        for (Header header : headers) {
            String lower = header.getName().toLowerCase(Locale.ROOT);
            if (!NOT_ON_HANDSHAKE.contains(lower) && !lower.startsWith("sec-websocket-")
                    // No proxy is on the way: its credentials would reach the upstream
                    && !lower.startsWith("proxy-")) {
                handshake.merge(header.getName(), header.getValue(), (a, b) -> a + ", " + b);
            }
        }
        return handshake;
    }

    /** A message as JSON when it is JSON, else as text. */
    static JsonNode parse(String text) {
        try {
            JsonNode parsed = MAPPER.readTree(text);
            return parsed == null || parsed.isMissingNode() ? MAPPER.getNodeFactory()
                    .stringNode(text) : parsed;
        } catch (JacksonException e) {
            return MAPPER.getNodeFactory().stringNode(text);
        }
    }

    /** The WebSocket client of a source: its own I/O threads, a message limit, no compression. */
    static WebSocketClient newWebSocketClient() {
        WebSocketClient client = new WebSocketClient();
        client.setMaxMessageSize(MAX_MESSAGE_BYTES);
        client.setConnectTimeout(Duration.ofSeconds(15));
        client.setIdleTimeout(Duration.ofSeconds(30));
        return client;
    }
}
