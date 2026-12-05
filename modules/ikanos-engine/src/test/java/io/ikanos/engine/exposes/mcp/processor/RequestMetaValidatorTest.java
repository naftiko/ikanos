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
package io.ikanos.engine.exposes.mcp.processor;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.ikanos.exception.ProcessorException;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The {@code _meta} every MCP 2026-07-28 request must carry (SEP-2575, #1304). */
class RequestMetaValidatorTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String CAPS_KEY = "\"io.modelcontextprotocol/clientCapabilities\"";
    private static final String CAPS = CAPS_KEY + ":{}";
    private static final String PV = "\"io.modelcontextprotocol/protocolVersion\"";
    private static final String VERSION = PV + ":\"2026-07-28\"";

    private static JsonNode request(String params) {
        return JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\",\"params\":"
                + params + "}");
    }

    @Test
    void aCompleteMetaShouldBeValid() {
        JsonNode request = request("{\"_meta\":{" + CAPS + "," + VERSION
                + ",\"io.modelcontextprotocol/logLevel\":\"warning\"}}");

        assertEquals(Optional.empty(), RequestMetaValidator.invalidMeta(request));
        assertDoesNotThrow(() -> new RequestMetaValidator().apply(request));
    }

    @Test
    void anUnsupportedVersionShouldBeLeftToTheVersionCheck() {
        assertEquals(Optional.empty(), RequestMetaValidator.invalidMeta(
                request("{\"_meta\":{" + CAPS + "," + PV + ":\"1900-01-01\"}}")));
    }

    private static final String NO_VERSION =
            "_meta is missing io.modelcontextprotocol/protocolVersion";
    private static final String NO_CAPABILITIES =
            "_meta is missing io.modelcontextprotocol/clientCapabilities";

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{}                                 | missing _meta",
        "{\"_meta\":\"2026-07-28\"}         | missing _meta",
        "{\"_meta\":{CAPS}}                 | " + NO_VERSION,
        "{\"_meta\":{CAPS,PV:20260728}}     | " + NO_VERSION,
        "{\"_meta\":{CAPS,PV:\"\"}}         | " + NO_VERSION,
        "{\"_meta\":{VERSION}}              | " + NO_CAPABILITIES,
        "{\"_meta\":{VERSION,CAPS_KEY:[]}}  | " + NO_CAPABILITIES
    })
    void anIncompleteMetaShouldBeInvalidParams(String params, String reason) {
        JsonNode request = request(params.replace("CAPS_KEY", CAPS_KEY).replace("CAPS", CAPS)
                .replace("VERSION", VERSION).replace("PV", PV));

        assertEquals(Optional.of(reason), RequestMetaValidator.invalidMeta(request));
        ProcessorException e = assertThrows(ProcessorException.class,
                () -> new RequestMetaValidator().apply(request));
        assertEquals(INVALID_PARAMS, e.getRpcError());
        assertEquals(-32602, e.getResult().path("error").path("code").asInt());
        assertEquals("Invalid params: " + reason,
                e.getResult().path("error").path("message").asString());
        assertEquals(7, e.getResult().path("id").asInt());
    }

    @Test
    void theMetaShouldBeCheckedBeforeTheLogLevel() {
        JsonNode request = request(
                "{\"_meta\":{" + VERSION + ",\"io.modelcontextprotocol/logLevel\":\"verbose\"}}");

        assertEquals(Optional.of("_meta is missing io.modelcontextprotocol/clientCapabilities"),
                RequestMetaValidator.invalidMeta(request));
    }

    @Test
    void anInvalidLogLevelShouldBeInvalidParams() {
        Optional<String> reason = RequestMetaValidator.invalidMeta(request("{\"_meta\":{" + CAPS
                + "," + VERSION + ",\"io.modelcontextprotocol/logLevel\":\"verbose\"}}"));

        assertTrue(reason.isPresent()
                && reason.get().startsWith("io.modelcontextprotocol/logLevel must be one of"),
                reason.toString());
    }
}
