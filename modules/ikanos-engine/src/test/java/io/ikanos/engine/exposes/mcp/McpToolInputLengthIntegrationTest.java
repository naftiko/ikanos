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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * Over HTTP, a call whose argument breaks the {@code minLength}, {@code maxLength} or
 * {@code pattern} of a tool input is refused before the tool runs (#1394).
 */
class McpToolInputLengthIntegrationTest {

    @TempDir
    Path tempDir;

    private McpHttpTestClient client;

    @BeforeEach
    void start() throws Exception {
        Path file = tempDir.resolve("capability.yml");
        Files.writeString(file, """
                ikanos: "%s"
                info:
                  title: Lengths
                capability:
                  exposes:
                    - type: mcp
                      port: 3001
                      namespace: lengths
                      tools:
                        set-key:
                          description: Sets a key
                          inputParameters:
                            key:
                              description: Key
                              required: true
                              minLength: 2
                              maxLength: 4
                              pattern: "^[A-Z]+$"
                          outputParameters:
                            status: { type: string, value: done }
                """.formatted(VersionHelper.getSchemaVersion()));
        client = McpHttpTestClient.start(file.toString());
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
    }

    private JsonNode call(String key) throws Exception {
        String body = client.callTool(null, "set-key",
                IkanosMappers.json().createObjectNode().put("key", key)).body();
        String json = body.startsWith("{") ? body : body.substring(body.indexOf("data:") + 5);
        return IkanosMappers.json().readTree(json).path("result");
    }

    @Test
    void aKeyWithinTheLimitsShouldReachTheTool() throws Exception {
        JsonNode result = call("ABCD");

        assertEquals("{\"status\":\"done\"}",
                result.path("content").path(0).path("text").asString(), result.toString());
    }

    @ParameterizedTest
    @CsvSource({"A, 2", "ABCDE, 4", "abc, pattern"})
    void aKeyOutsideTheLimitsShouldBeRefused(String key, String named) throws Exception {
        JsonNode result = call(key);

        assertTrue(result.path("isError").asBoolean(), result.toString());
        String text = result.path("content").path(0).path("text").asString();
        assertTrue(text.startsWith("Invalid arguments") && text.contains("/key")
                && text.contains(named), text);
    }
}
