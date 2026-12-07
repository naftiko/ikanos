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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What tells a stdio client that the server ended a {@code subscriptions/listen} stream: the
 * notification follows the answer to the listen request, and only when the server ended it.
 */
class StdioListenEndsTest {

    private final StdioListenEnds ends = new StdioListenEnds();
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();

    private List<String> lines() {
        return List.of(written.toString(StandardCharsets.UTF_8).split("\n"));
    }

    private static void write(OutputStream output, String line) throws IOException {
        output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void wrapShouldWriteTheNotificationRightAfterTheAnswerWhenTheServerEndedTheStream()
            throws Exception {
        OutputStream output = ends.wrap(written);
        ends.expect(7);
        write(output, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tasks\",\"params\":{}}");
        ends.finished(7, "Every task has ended");

        write(output, "{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"resultType\":\"complete\"}}");

        assertEquals(3, lines().size());
        assertEquals("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":7,\"reason\":\"Every task has ended\"}}",
                lines().get(2));
    }

    @Test
    void wrapShouldNameAStringRequestIdAsItWasSent() throws Exception {
        OutputStream output = ends.wrap(written);
        ends.expect("listen-1");
        ends.finished("listen-1", "The server is stopping");

        write(output, "{\"jsonrpc\":\"2.0\",\"id\":\"listen-1\",\"result\":{}}");

        assertEquals("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":\"listen-1\",\"reason\":\"The server is stopping\"}}",
                lines().get(1));
    }

    @Test
    void wrapShouldWriteNothingMoreWhenTheClientCancelledTheStream() throws Exception {
        OutputStream output = ends.wrap(written);
        ends.expect(7);
        ends.finished(7, null);

        write(output, "{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");

        assertEquals(1, lines().size());
    }

    @Test
    void wrapShouldIgnoreTheAnswersToOtherRequests() throws Exception {
        OutputStream output = ends.wrap(written);
        ends.expect(7);
        ends.finished(7, "Every task has ended");

        write(output, "{\"jsonrpc\":\"2.0\",\"id\":8,\"result\":{}}");
        write(output, "not json");

        assertEquals(2, lines().size());
    }

    @Test
    void wrapShouldTellTheStreamEndedOnlyOnce() throws Exception {
        OutputStream output = ends.wrap(written);
        ends.expect(7);
        ends.finished(7, "Every task has ended");

        write(output, "{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");
        write(output, "{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");

        assertEquals(3, lines().size());
    }
}
