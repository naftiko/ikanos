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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A client of a handshake-based revision over stdio (#747): the process is initialized once, then
 * its requests carry no {@code _meta}, and a 2026-07-28 request still works alongside.
 */
class StdioLegacyClientIntegrationTest {

    private final ObjectMapper mapper = IkanosMappers.json();

    @Test
    void stdioShouldServeALegacyClientAfterInitialize() throws Exception {
        List<JsonNode> responses = exchange("""
                {"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"legacy","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"query-database","arguments":{}}}
                """);

        assertThat(responses).hasSize(3);
        assertThat(responses.get(0).path("result").path("protocolVersion").asString())
                .isEqualTo("2025-06-18");
        assertThat(responses.get(1).path("result").path("tools").get(0).path("name").asString())
                .isEqualTo("query-database");
        assertThat(responses.get(2).path("result").path("content").isArray())
                .as("got %s", responses.get(2)).isTrue();
    }

    @Test
    void stdioShouldStillServeAModernRequestAfterALegacyInitialize() throws Exception {
        List<JsonNode> responses = exchange("""
                {"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s"}}}
                """.formatted(ProtocolDispatcher.MCP_PROTOCOL_VERSION));

        assertThat(responses.get(1).path("result").path("supportedVersions").get(0).asString())
                .isEqualTo(ProtocolDispatcher.MCP_PROTOCOL_VERSION);
    }

    @Test
    void stdioShouldNotTreatRequestsAsLegacyWithoutAnInitialize() throws Exception {
        List<JsonNode> responses = exchange("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """);

        assertThat(responses.get(0).path("error").path("code").asInt())
                .as("a 2026-07-28 process requires the per-request version")
                .isEqualTo(-32022);
    }

    private List<JsonNode> exchange(String lines) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File("src/test/resources/mcp/mcp-capability.yaml"), IkanosSpec.class);
        McpServerAdapter adapter = (McpServerAdapter) new Capability(spec).getServerAdapters()
                .getFirst();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new StdioJsonRpcHandler(new ProtocolDispatcher(adapter),
                new ByteArrayInputStream(lines.getBytes(StandardCharsets.UTF_8)), output).run();

        List<JsonNode> responses = new ArrayList<>();
        for (String line : output.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) {
                responses.add(mapper.readTree(line));
            }
        }
        return responses;
    }
}
