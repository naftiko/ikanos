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

import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.ikanos.spec.util.IkanosMappers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stdio MCP adapter served over pipes in place of stdin and stdout, for tests: one JSON message
 * per line on the input, one per line on the output, read by a thread into a queue. The adapter
 * must be built from a capability whose MCP spec has the {@code stdio} transport. It is started
 * here and stopped on {@link #close()}.
 *
 * <p>The server may answer out of order, so a request carries an id and the caller reads what
 * arrives; a blank line is answered with a parse error.</p>
 */
final class McpStdioSession implements AutoCloseable {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;

    private final McpServerAdapter adapter;
    private final Pipe toServer = new Pipe();
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final Thread reader;
    private int ids;

    McpStdioSession(McpServerAdapter adapter) throws Exception {
        this(adapter, UnaryOperator.identity());
    }

    /** As above, with the stream the server writes to wrapped, for instance in a console stream. */
    McpStdioSession(McpServerAdapter adapter, UnaryOperator<OutputStream> serverStream)
            throws Exception {
        this.adapter = adapter;
        Pipe serverOutput = new Pipe();
        adapter.useStdioStreams(toServer.input(), serverStream.apply(serverOutput.output()));
        adapter.start();
        reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(serverOutput.input(), StandardCharsets.UTF_8))) {
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    lines.add(line);
                }
            } catch (IOException e) {
                // the pipe closed with the server
            }
        });
    }

    /** Writes a line to the server. */
    void send(String line) throws IOException {
        toServer.output().write((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** The next message the server wrote, waiting up to 15 seconds. */
    JsonNode next() throws Exception {
        String line = lines.poll(15, TimeUnit.SECONDS);
        assertNotNull(line, "The server wrote nothing");
        return JSON.readTree(line);
    }

    /** The next line the server wrote within the given time, or {@code null} when none came. */
    String poll(long millis) throws InterruptedException {
        return lines.poll(millis, TimeUnit.MILLISECONDS);
    }

    /** A request and the response to it, whole. */
    JsonNode request(String method, ObjectNode params) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.set("io.modelcontextprotocol/clientCapabilities", JSON.createObjectNode());
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", ++ids)
                .put("method", method);
        request.set("params", params);
        send(JSON.writeValueAsString(request));
        return next();
    }

    /** The result of a request, or its error, without {@code _meta}. */
    JsonNode result(String method, ObjectNode params) throws Exception {
        JsonNode response = request(method, params);
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }

    @Override
    public void close() throws Exception {
        adapter.stop();
        reader.interrupt();
    }

    /**
     * A one-way byte pipe between threads. {@code PipedInputStream} gives up once the thread that
     * wrote last has ended, and the server answers from a worker thread per request.
     */
    private static final class Pipe {
        private static final byte[] END = new byte[0];
        private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();

        OutputStream output() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    chunks.add(new byte[] {(byte) b});
                }

                @Override
                public void write(byte[] bytes, int off, int len) {
                    chunks.add(java.util.Arrays.copyOfRange(bytes, off, off + len));
                }

                @Override
                public void close() {
                    chunks.add(END);
                }
            };
        }

        InputStream input() {
            return new InputStream() {
                private byte[] current = new byte[0];
                private int at;
                private boolean ended;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] bytes, int off, int len) throws IOException {
                    if (len == 0) {
                        return 0;
                    }
                    try {
                        while (at >= current.length && !ended) {
                            byte[] next = chunks.take();
                            if (next == END) {
                                ended = true;
                            } else {
                                current = next;
                                at = 0;
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    if (at >= current.length) {
                        return -1;
                    }
                    int n = Math.min(len, current.length - at);
                    System.arraycopy(current, at, bytes, off, n);
                    at += n;
                    return n;
                }

                @Override
                public void close() {
                    chunks.add(END);
                }
            };
        }
    }
}
