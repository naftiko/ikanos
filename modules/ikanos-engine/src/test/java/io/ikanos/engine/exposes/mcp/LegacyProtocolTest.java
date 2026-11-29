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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Unit tests for {@link LegacyProtocol} (#747). */
class LegacyProtocolTest {

    private final ObjectMapper mapper = IkanosMappers.json();

    @Test
    void isLegacyShouldRecognizeTheHandshakeWithoutAnyHeader() throws Exception {
        assertThat(LegacyProtocol.isLegacy(json("""
                {"jsonrpc":"2.0","id":0,"method":"initialize"}"""), null)).isTrue();
        assertThat(LegacyProtocol.isLegacy(json("""
                {"jsonrpc":"2.0","method":"notifications/initialized"}"""), null)).isTrue();
    }

    @Test
    void isLegacyShouldRecognizeARequestByItsProtocolVersionHeader() throws Exception {
        JsonNode toolsList = json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}""");

        assertThat(LegacyProtocol.isLegacy(toolsList, "2025-06-18")).isTrue();
        assertThat(LegacyProtocol.isLegacy(toolsList, "2025-11-25")).isTrue();
    }

    @Test
    void isLegacyShouldBeFalseForTheModernProtocolVersionHeader() throws Exception {
        assertThat(LegacyProtocol.isLegacy(toolsList(), ProtocolDispatcher.MCP_PROTOCOL_VERSION))
                .isFalse();
    }

    @Test
    void isLegacyShouldBeFalseForAnUnservedProtocolVersionHeader() throws Exception {
        assertThat(LegacyProtocol.isLegacy(toolsList(), "2025-03-26")).isFalse();
    }

    @Test
    void isLegacyShouldBeFalseWithoutAProtocolVersionHeader() throws Exception {
        assertThat(LegacyProtocol.isLegacy(toolsList(), null)).isFalse();
    }

    @Test
    void negotiateShouldKeepAServedVersionAndOfferTheNewestOtherwise() {
        assertThat(LegacyProtocol.negotiate("2025-06-18")).isEqualTo("2025-06-18");
        assertThat(LegacyProtocol.negotiate("2024-11-05")).isEqualTo("2025-11-25");
        assertThat(LegacyProtocol.negotiate(null)).isEqualTo("2025-11-25");
    }

    @Test
    void toModernShouldWriteTheProtocolVersionIntoANewMeta() throws Exception {
        JsonNode modern = LegacyProtocol.toModern(json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"query-database","arguments":{}}}"""));

        assertThat(modern.path("params").path("_meta")
                .path("io.modelcontextprotocol/protocolVersion").asString())
                .isEqualTo(ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        assertThat(modern.path("params").path("name").asString()).isEqualTo("query-database");
    }

    @Test
    void toModernShouldAddParamsWhenTheRequestHasNone() throws Exception {
        JsonNode modern = LegacyProtocol.toModern(toolsList());

        assertThat(LegacyProtocol.carriesModernVersion(modern)).isTrue();
    }

    @Test
    void toModernShouldReplaceParamsThatAreNotAnObject() throws Exception {
        JsonNode modern = LegacyProtocol.toModern(json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":"query-database"}"""));

        assertThat(modern.path("params").isObject()).isTrue();
        assertThat(LegacyProtocol.carriesModernVersion(modern)).isTrue();
        assertThat(modern.path("params").has("name")).as("nothing is taken from it").isFalse();
    }

    @Test
    void toModernShouldReplaceAMetaThatIsNotAnObject() throws Exception {
        JsonNode modern = LegacyProtocol.toModern(json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":"x"}}"""));

        assertThat(LegacyProtocol.carriesModernVersion(modern)).isTrue();
    }

    @Test
    void toModernShouldLeaveABatchArrayUnchanged() throws Exception {
        JsonNode batch = json("""
                [{"jsonrpc":"2.0","id":1,"method":"tools/list"}]""");

        assertThat(LegacyProtocol.toModern(batch)).isSameAs(batch);
    }

    @Test
    void toModernShouldLeaveAMessageWithoutAMethodUnchanged() throws Exception {
        JsonNode response = json("""
                {"jsonrpc":"2.0","id":1,"result":{}}""");

        assertThat(LegacyProtocol.toModern(response)).isSameAs(response);
    }

    @Test
    void toModernShouldKeepExistingMetaAndDropClientCapabilities() throws Exception {
        JsonNode modern = LegacyProtocol.toModern(json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x","_meta":{
                  "progressToken":"p1",
                  "io.modelcontextprotocol/clientCapabilities":{"elicitation":{}}}}}"""));

        JsonNode meta = modern.path("params").path("_meta");
        assertThat(meta.path("progressToken").asString()).isEqualTo("p1");
        assertThat(meta.has("io.modelcontextprotocol/clientCapabilities"))
                .as("a legacy client's capabilities are not kept between requests").isFalse();
    }

    @Test
    void toModernShouldNotChangeTheRequestItWasGiven() throws Exception {
        JsonNode legacy = json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}""");

        LegacyProtocol.toModern(legacy);

        assertThat(legacy.has("params")).isFalse();
    }

    @Test
    void toModernShouldLeaveTheHandshakeUnchanged() throws Exception {
        JsonNode initialize = json("""
                {"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""");

        assertThat(LegacyProtocol.toModern(initialize)).isSameAs(initialize);
    }

    private JsonNode toolsList() throws Exception {
        return json("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}""");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }
}
