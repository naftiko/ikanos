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
package io.ikanos.engine.exposes.mcp;

import io.ikanos.spec.util.IkanosMappers;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.util.StreamTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tells a stdio client that the server ended a {@code subscriptions/listen} stream: MCP
 * 2026-07-28 requires a server to send {@code notifications/cancelled} naming the listen request
 * "when it tears down that subscription stream" (basic/patterns/cancellation), and on stdio there
 * is no connection whose close would say it. Restlet's stdio connector (3.0.0-m4) answers the
 * request, with {@code resultType: complete}, but sends no such notification, so it is sent from
 * here, once the answer is written: the stdio output goes through {@link #wrap}, which sees each
 * message written, and the notification follows the answer to the listen request.
 *
 * <p>A stream is told only when the server ended it: one the client cancelled, or that failed,
 * is forgotten. The notification is written through the connector's own {@link StreamTransport},
 * which writes one message at a time, so it never interleaves with another message.</p>
 *
 * <p>TODO(restlet-framework-java#1811): drop this class once Restlet's stdio connector sends
 * the notification itself.</p>
 */
final class StdioListenEnds {

    private static final Logger LOGGER = Logger.getLogger(StdioListenEnds.class.getName());

    /** Method of the notification that says a request ended. */
    static final String CANCELLED = "notifications/cancelled";

    /** The answer to a listen request is small: a larger message is not looked at. */
    private static final int MAX_LOOKED_AT = 16 * 1024;

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The listen requests whose stream is open, by the JSON text of their request ID. */
    private final Map<String, Listen> listens = new ConcurrentHashMap<>();
    private volatile StreamTransport transport;

    /** What is known of one listen request: its answer written, why the server ended it. */
    private static final class Listen {
        final JsonNode requestId;
        boolean answered;
        String reason;
        boolean told;

        Listen(JsonNode requestId) {
            this.requestId = requestId;
        }
    }

    /** The connector's stream, which writes a message that is not an answer to a request. */
    void bind(StreamTransport stream) {
        this.transport = stream;
    }

    /** A listen request is being served: its end may have to be told. */
    void expect(Object requestId) {
        JsonNode id = JSON.valueToTree(requestId);
        listens.put(id.toString(), new Listen(id));
    }

    /**
     * A listen request ended.
     *
     * @param reason why the server ended the stream, to tell the client; {@code null} when the
     *        client cancelled it or it failed, which tells nothing
     */
    void finished(Object requestId, String reason) {
        String key = JSON.valueToTree(requestId).toString();
        Listen listen = listens.get(key);
        if (listen == null) {
            return;
        }
        if (reason == null) {
            listens.remove(key, listen);
            return;
        }
        boolean tell;
        synchronized (listen) {
            listen.reason = reason;
            // The answer may not be written yet: the notification then follows it
            tell = listen.answered && !listen.told;
            listen.told |= tell;
        }
        if (tell) {
            listens.remove(key, listen);
            StreamTransport stream = transport;
            if (stream != null) {
                try {
                    stream.write(cancelled(listen));
                } catch (IOException | RuntimeException e) {
                    LOGGER.log(Level.FINE, "Could not tell a stdio client a stream ended", e);
                }
            }
        }
    }

    /** The output of the stdio connector, which notices the answers to the listen requests. */
    OutputStream wrap(OutputStream output) {
        return new FilterOutputStream(output) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                out.write(bytes, offset, length);
                if (!listens.isEmpty() && length <= MAX_LOOKED_AT) {
                    answered(bytes, offset, length, out);
                }
            }
        };
    }

    /**
     * Notes the answers among the messages just written, and tells the end of a stream whose
     * answer this is and that the server ended. Runs while the connector writes, so the
     * notification goes right after the answer.
     */
    private void answered(byte[] bytes, int offset, int length, OutputStream out) {
        for (String line : new String(bytes, offset, length, StandardCharsets.UTF_8).split("\n")) {
            JsonNode message;
            try {
                message = line.isBlank() ? null : JSON.readTree(line);
            } catch (RuntimeException e) {
                continue;
            }
            if (message == null || !message.isObject() || message.has("method")
                    || !message.has("id") || !(message.has("result") || message.has("error"))) {
                continue;
            }
            Listen listen = listens.get(message.get("id").toString());
            if (listen == null) {
                continue;
            }
            boolean tell;
            synchronized (listen) {
                listen.answered = true;
                tell = listen.reason != null && !listen.told;
                listen.told |= tell;
            }
            if (tell) {
                listens.remove(message.get("id").toString(), listen);
                try {
                    out.write(cancelled(listen));
                } catch (IOException e) {
                    // The answer was written: the connector's write did not fail
                    LOGGER.log(Level.FINE, "Could not tell a stdio client a stream ended", e);
                }
            }
        }
    }

    private static byte[] cancelled(Listen listen) {
        ObjectNode message = JSON.createObjectNode();
        message.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        message.put("method", CANCELLED);
        ObjectNode params = message.putObject("params");
        params.set("requestId", listen.requestId);
        params.put("reason", listen.reason);
        return (JSON.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
