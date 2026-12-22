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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The log level a request asks for, and the notifications it gets (#73). */
class McpLoggingTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static JsonNode request(String metaLevelJson) {
        return JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"t\",\"_meta\":{"
                + (metaLevelJson != null ? "\"io.modelcontextprotocol/logLevel\":"
                        + metaLevelJson : "")
                + "}}}");
    }

    @Test
    void levelOfShouldReadTheLevelOfTheRequest() {
        assertEquals(ExecutionLog.Level.WARNING, McpLogging.levelOf(request("\"warning\"")));
    }

    @Test
    void levelOfShouldBeNullWhenTheRequestSetsNone() {
        assertNull(McpLogging.levelOf(request(null)));
        assertNull(McpLogging.levelOf(request("null")));
        assertFalse(McpNotifications.requested(request(null)));
    }

    @Test
    void levelOfShouldRefuseAValueThatIsNoLevel() {
        assertThrows(IllegalArgumentException.class,
                () -> McpLogging.levelOf(request("\"verbose\"")));
        assertThrows(IllegalArgumentException.class, () -> McpLogging.levelOf(request("3")));
        // Refused by the handler, so no stream is opened for it
        assertFalse(McpNotifications.requested(request("\"verbose\"")));
    }

    @Test
    void listenerShouldSendOnlyTheMessagesAtOrAboveTheThreshold() {
        List<ObjectNode> sent = new ArrayList<>();
        ExecutionLog.Listener listener =
                McpLogging.listener(JSON, ExecutionLog.Level.INFO, sent::add);

        listener.log(ExecutionLog.Level.DEBUG, ExecutionLog.STEPS_LOGGER, "step started");
        listener.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER, "tool started");
        listener.log(ExecutionLog.Level.ERROR, ExecutionLog.CALL_LOGGER, "tool failed");

        assertEquals(2, sent.size(), sent.toString());
        assertEquals("tool started", sent.get(0).path("params").path("data").asString());
        assertEquals("error", sent.get(1).path("params").path("level").asString());
    }

    @Test
    void notificationShouldBeAJsonRpcNotificationMessage() {
        ObjectNode notification = McpLogging.notification(JSON, ExecutionLog.Level.NOTICE,
                ExecutionLog.CALL_LOGGER, "hello");

        assertEquals("2.0", notification.path("jsonrpc").asString());
        assertEquals("notifications/message", notification.path("method").asString());
        assertFalse(notification.has("id"));
        assertEquals("notice", notification.path("params").path("level").asString());
        assertEquals("ikanos.call", notification.path("params").path("logger").asString());
        assertEquals("hello", notification.path("params").path("data").asString());
    }

    @Test
    void sendingToShouldRunTheWorkWithoutAListenerWhenNoLevelIsSet() {
        List<ObjectNode> sent = new ArrayList<>();

        boolean active = McpNotifications.sendingTo(JSON, request(null), sent::add,
                ExecutionLog::isActive);

        assertFalse(active);
    }

    @Test
    void sendingToShouldSendTheLogMessagesOfTheWork() {
        List<ObjectNode> sent = new ArrayList<>();

        McpNotifications.sendingTo(JSON, request("\"debug\""), sent::add, () -> {
            ExecutionLog.log(ExecutionLog.Level.DEBUG, ExecutionLog.STEPS_LOGGER, "step");
            return null;
        });

        assertEquals(1, sent.size());
        assertTrue(sent.get(0).path("params").path("data").asString().equals("step"));
        assertFalse(ExecutionLog.isActive());
    }
    @Test
    void relayedShouldPassTheUpstreamDataOnUnderTheNamespace() {
        List<ObjectNode> sent = new ArrayList<>();
        ExecutionLog.Listener listener =
                McpLogging.listener(JSON, ExecutionLog.Level.INFO, sent::add);

        listener.relayed(ExecutionLog.Level.DEBUG, "billing", JSON.readTree("\"ignored\""));
        listener.relayed(ExecutionLog.Level.WARNING, "billing",
                JSON.readTree("{\"invoice\":7,\"text\":\"late\"}"));

        assertEquals(1, sent.size(), sent.toString());
        JsonNode params = sent.get(0).path("params");
        assertEquals("warning", params.path("level").asString());
        assertEquals("billing", params.path("logger").asString());
        assertEquals(7, params.path("data").path("invoice").asInt());
    }

    @Test
    void relayedShouldStopAtTheLimitPerNamespaceThenSummarizeAtTheEnd() {
        List<ObjectNode> sent = new ArrayList<>();
        McpLogging.CallLog log = McpLogging.listener(JSON, ExecutionLog.Level.DEBUG, sent::add);

        for (int i = 0; i < McpLogging.RELAY_LIMIT + 5; i++) {
            log.relayed(i == 102 ? ExecutionLog.Level.ERROR : ExecutionLog.Level.INFO, "billing",
                    JSON.getNodeFactory().numberNode(i));
        }
        log.relayed(ExecutionLog.Level.INFO, "crm", JSON.getNodeFactory().numberNode(0));
        log.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER, "engine messages pass");
        assertEquals(McpLogging.RELAY_LIMIT + 2, sent.size());

        log.finish();

        assertEquals(McpLogging.RELAY_LIMIT + 3, sent.size());
        JsonNode summary = sent.get(sent.size() - 1).path("params");
        assertEquals("billing", summary.path("logger").asString());
        // The highest level left out, so a caller who asked for it sees the summary
        assertEquals("error", summary.path("level").asString());
        assertTrue(summary.path("data").asString().startsWith("5 more log messages"),
                summary.toString());
    }

    @Test
    void finishShouldSayNothingUnderTheLimit() {
        List<ObjectNode> sent = new ArrayList<>();
        McpLogging.CallLog log = McpLogging.listener(JSON, ExecutionLog.Level.DEBUG, sent::add);
        log.relayed(ExecutionLog.Level.INFO, "billing", JSON.getNodeFactory().stringNode("one"));

        log.finish();

        assertEquals(1, sent.size());
    }

    @Test
    void sendingToShouldSummarizeWhatTheLimitLeftOutBeforeReturning() {
        List<ObjectNode> sent = new ArrayList<>();

        McpNotifications.sendingTo(JSON, request("\"info\""), sent::add, () -> {
            for (int i = 0; i <= McpLogging.RELAY_LIMIT; i++) {
                ExecutionLog.relayTarget().relayed(ExecutionLog.Level.INFO, "billing",
                        JSON.getNodeFactory().numberNode(i));
            }
            return null;
        });

        assertEquals(McpLogging.RELAY_LIMIT + 1, sent.size());
        assertTrue(sent.get(McpLogging.RELAY_LIMIT).path("params").path("data").asString()
                .startsWith("1 more log messages of 'billing'"));
    }
}
