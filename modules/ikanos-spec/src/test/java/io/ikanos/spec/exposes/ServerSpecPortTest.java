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
package io.ikanos.spec.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/** How an exposed adapter reads and writes a port given as a placeholder (#1646). */
class ServerSpecPortTest {

    private static ServerSpec read(String port) throws Exception {
        return IkanosMappers.yaml().readValue(
                "type: mcp\nnamespace: tools\nport: " + port + "\n", ServerSpec.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3001", "3001.0", "\"3001\""})
    void aNumberShouldBeThePort(String port) throws Exception {
        ServerSpec server = read(port);

        assertEquals(3001, server.getPort());
        assertNull(server.getPortTemplate());
        JsonNode written = IkanosMappers.json().valueToTree(server);
        assertEquals(3001, written.path("port").asInt());
        assertTrue(written.path("port").isInt());
    }

    @Test
    void anEmptyPortShouldBeNoPort() throws Exception {
        ServerSpec server = read("");

        assertEquals(0, server.getPort());
        assertNull(server.getPortTemplate());
    }

    /** An imported adapter is deep-copied through the serializer, before the port is resolved. */
    @Test
    void aPlaceholderShouldSurviveARoundTrip() throws Exception {
        String written = IkanosMappers.json().writeValueAsString(read("\"{{PORT}}\""));
        ServerSpec copy = IkanosMappers.json().readValue(written, ServerSpec.class);

        assertEquals("{{PORT}}", copy.getPortTemplate());
        assertEquals(0, copy.getPort());
    }

    @Test
    void setPortShouldReplaceThePlaceholder() throws Exception {
        ServerSpec server = read("\"{{PORT}}\"");

        server.setPort(8080);

        assertNull(server.getPortTemplate());
        assertEquals(8080, IkanosMappers.json().valueToTree(server).path("port").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "80.5", "\"80{{PORT}}\"", "\"{{#a}}1{{/a}}\""})
    void anotherTextShouldBeRefused(String port) {
        Exception error = assertThrows(Exception.class, () -> read(port));

        assertTrue(error.getMessage().contains("neither a whole number nor a placeholder"),
                error.getMessage());
    }
}
