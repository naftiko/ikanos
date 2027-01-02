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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The JSON Schema validator Restlet's MCP server gets from the SDK ({@link McpSchemaValidation}):
 * the Ikanos one, which validates on Ikanos's classpath and does not keep a host with an older
 * networknt json-schema-validator (Polychro) from starting the server.
 */
class McpSchemaValidationTest {

    private static final String CAPABILITY =
            "src/test/resources/mcp/mcp-untyped-input-capability.yaml";

    private static final Map<String, Object> SCHEMA = Map.of("type", "object",
            "properties", Map.of("count", Map.of("type", "integer")),
            "required", List.of("count"));

    @Test
    void getSchemaValidatorShouldAnswerTheIkanosValidatorOnceTheServerStarted() throws Exception {
        // Loaders as the SDK first builds them, which would load mcp-json-jackson3's validator
        new McpJsonDefaults();
        McpServerAdapter adapter = start();
        try {
            JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();

            McpSchemaValidation.Validator installed =
                    assertInstanceOf(McpSchemaValidation.Validator.class, validator);
            assertTrue(installed.validates(), "networknt 3.x is on Ikanos's classpath");
        } finally {
            adapter.stop();
        }
    }

    @Test
    void installShouldKeepTheValidatorItInstalled() {
        McpSchemaValidation.install();
        JsonSchemaValidator first = McpJsonDefaults.getSchemaValidator();

        McpSchemaValidation.install();

        assertSame(first, McpJsonDefaults.getSchemaValidator());
    }

    @Test
    void installedValidatorShouldCheckStructuredContentAgainstItsSchema() {
        McpSchemaValidation.install();
        JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();

        ValidationResponse valid = validator.validate(SCHEMA, Map.of("count", 3));
        ValidationResponse invalid = validator.validate(SCHEMA, Map.of("count", "three"));

        assertTrue(valid.valid(), "valid: " + valid);
        assertEquals("{\"count\":3}", valid.jsonStructuredOutput());
        assertFalse(invalid.valid(), "invalid: " + invalid);
        assertTrue(invalid.errorMessage().contains("count"), "invalid: " + invalid);
    }

    /** Polychro's case: the SDK's validator does not link against networknt 1.0.87. */
    @Test
    void validatorShouldAcceptEveryValueWhenTheSdkValidatorCannotLink() {
        McpSchemaValidation.Validator validator = McpSchemaValidation.validator(() -> {
            throw new NoClassDefFoundError("com/networknt/schema/dialect/Dialects");
        });

        ValidationResponse response = validator.validate(SCHEMA, Map.of("count", "three"));

        assertFalse(validator.validates());
        assertTrue(response.valid(), "response: " + response);
        assertEquals("{\"count\":\"three\"}", response.jsonStructuredOutput());
    }

    @Test
    void refusalShouldSayWhyArgumentsBreakTheInputSchema() {
        McpSchema.Tool tool = McpSchema.Tool.builder("count-items", SCHEMA).build();

        String refusal = McpSchemaValidation.refusal(tool, Map.of("count", "three"));

        assertNotNull(refusal);
        assertTrue(refusal.startsWith("Invalid arguments: "), refusal);
        assertTrue(refusal.contains("/count: string found, integer expected"), refusal);
    }

    @Test
    void refusalShouldBeNullWhenArgumentsFitTheInputSchema() {
        McpSchema.Tool tool = McpSchema.Tool.builder("count-items", SCHEMA).build();

        assertNull(McpSchemaValidation.refusal(tool, Map.of("count", 3)));
    }

    /** An application that embeds the engine may have its own validator in the SDK (#1661). */
    @Test
    void refusalShouldLeaveTheValidatorOfTheSdkInPlace() {
        // Loaders as the SDK first builds them
        new McpJsonDefaults();
        JsonSchemaValidator before = McpJsonDefaults.getSchemaValidator();
        McpSchema.Tool tool = McpSchema.Tool.builder("count-items", SCHEMA).build();

        assertNotNull(McpSchemaValidation.refusal(tool, Map.of("count", "three")));

        assertSame(before, McpJsonDefaults.getSchemaValidator());
        assertFalse(before instanceof McpSchemaValidation.Validator, "not the Ikanos one");
    }

    private static McpServerAdapter start() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml()
                .readValue(Files.readString(Path.of(CAPABILITY)), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        try (ServerSocket socket = new ServerSocket(0)) {
            serverSpec.setPort(socket.getLocalPort());
        }
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = RestletMcpServerIntegrationTest.build(spec);
        adapter.start();
        return adapter;
    }
}
