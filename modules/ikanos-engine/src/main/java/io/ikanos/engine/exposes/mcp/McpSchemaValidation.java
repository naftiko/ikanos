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

import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.restlet.Context;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.util.McpServiceLoader;

/**
 * The JSON Schema validator the MCP SDK checks tool arguments and structured content with on
 * Restlet's MCP server.
 *
 * <p>Restlet's {@code McpServerAdapter} builds the SDK's {@code ToolsFeature} without a validator,
 * so the SDK takes {@link McpJsonDefaults#getSchemaValidator()}: the first
 * {@link JsonSchemaValidatorSupplier} the {@link java.util.ServiceLoader} finds, the one of
 * {@code mcp-json-jackson3}, whose {@link DefaultJsonSchemaValidator} is built on networknt
 * json-schema-validator 3.x. A host that embeds the engine with an older networknt (Polychro pins
 * 1.0.87) then cannot start an MCP server: {@code NoClassDefFoundError}. {@link #install()} puts
 * the Ikanos supplier in its place before the server starts. Its validator:</p>
 * <ul>
 *   <li>delegates to the SDK's {@link DefaultJsonSchemaValidator} where networknt 3.x is on the
 *       classpath, as in Ikanos, so tool arguments are checked against {@code inputSchema} and
 *       structured content against {@code outputSchema} as the SDK does by default;</li>
 *   <li>accepts every value elsewhere, and says once, at {@code WARNING}, that these checks are
 *       off. The engine runs a tool's arguments through its own input handling either way, as
 *       the MCP server Ikanos served before Restlet's did, without JSON Schema checks.</li>
 * </ul>
 *
 * <p>This class extends {@link McpJsonDefaults} only to reach its protected validator loader,
 * whose {@link McpServiceLoader#setSupplier} makes the loader answer with that supplier instead
 * of the {@code ServiceLoader}'s first. It is never instantiated: the constructor of
 * {@link McpJsonDefaults} replaces both of its loaders.</p>
 */
final class McpSchemaValidation extends McpJsonDefaults {

    /** The Ikanos supplier: every loader answers the one validator. */
    private static final JsonSchemaValidatorSupplier SUPPLIER = () -> Shared.VALIDATOR;

    /** The one validator, built on first use. */
    private static final class Shared {
        static final Validator VALIDATOR = validator(DefaultJsonSchemaValidator::new);
    }

    /** A schema the probe of the SDK's validator checks a value against. */
    private static final Map<String, Object> PROBE_SCHEMA = Map.of("type", "object",
            "properties", Map.of("probe", Map.of("type", "integer")));

    /**
     * The loader {@link #install()} last set the supplier on, guarded by the class lock of
     * {@link McpJsonDefaults}, which its static accessors also take.
     */
    private static McpServiceLoader<JsonSchemaValidatorSupplier, JsonSchemaValidator> installedOn;

    private McpSchemaValidation() {
    }

    /**
     * Makes {@link McpJsonDefaults#getSchemaValidator()} answer with the Ikanos validator.
     * Called before Restlet's server starts; idempotent and thread-safe. A later call installs
     * the supplier again if something replaced the SDK's loader in between.
     */
    static void install() {
        synchronized (McpJsonDefaults.class) {
            if (mcpValidatorServiceLoader == null) {
                // Creates both loaders, as getSchemaValidator() would, without loading a validator
                McpJsonDefaults.getMapper();
            }
            McpServiceLoader<JsonSchemaValidatorSupplier, JsonSchemaValidator> loader =
                    mcpValidatorServiceLoader;
            if (loader != installedOn) {
                // getDefault() reads the supplier under the loader's lock
                synchronized (loader) {
                    loader.setSupplier(SUPPLIER);
                }
                installedOn = loader;
            }
        }
    }

    /**
     * Checks a tool's arguments against its {@code inputSchema} with the validator, and in the
     * words, of a direct {@code tools/call}, for a call the SDK does not see: one that the call
     * meta-tool runs, or an embedded one. It doesn't {@link #install()} the validator: an
     * application that embeds the engine without a server keeps the one its own MCP SDK uses.
     *
     * @param tool the tool, as advertised
     * @param arguments the arguments, never {@code null}
     * @return why they are refused, or {@code null} when they fit the schema
     */
    static String refusal(McpSchema.Tool tool, Map<String, Object> arguments) {
        JsonSchemaValidator.ValidationResponse response =
                Shared.VALIDATOR.validate(tool.inputSchema(), arguments);
        return response.valid() ? null : "Invalid arguments: " + response.errorMessage();
    }

    /**
     * The Ikanos validator: the SDK's when it links and validates on this classpath, else one
     * that accepts every value.
     *
     * @param sdk builds the SDK's validator
     * @return the validator
     */
    static Validator validator(Supplier<JsonSchemaValidator> sdk) {
        try {
            JsonSchemaValidator validator = sdk.get();
            // Runs the error path too, so a missing networknt class fails here, not in a call
            validator.validate(PROBE_SCHEMA, Map.of("probe", "not an integer"));
            return new Validator(validator);
        } catch (LinkageError incompatible) {
            Context.getCurrentLogger().log(Level.WARNING, "MCP tool arguments and structured "
                    + "content are not validated against their JSON Schema: the MCP SDK's "
                    + "validator needs networknt json-schema-validator 3.x, which this classpath "
                    + "does not have (" + incompatible + ")");
            return new Validator(null);
        }
    }

    /** The validator {@link #SUPPLIER} gives the SDK. */
    static final class Validator implements JsonSchemaValidator {

        /** The SDK's validator, or {@code null} when it cannot run on this classpath. */
        private final JsonSchemaValidator delegate;

        Validator(JsonSchemaValidator delegate) {
            this.delegate = delegate;
        }

        /** @return whether values are validated against their schema */
        boolean validates() {
            return delegate != null;
        }

        @Override
        public ValidationResponse validate(Map<String, Object> schema, Object structuredContent) {
            if (delegate != null) {
                return delegate.validate(schema, structuredContent);
            }
            // What the SDK's validator answers for a valid value: the value as JSON
            try {
                return ValidationResponse.asValid(
                        McpJsonDefaults.getMapper().writeValueAsString(structuredContent));
            } catch (IOException e) {
                return ValidationResponse.asInvalid("Unexpected validation error: " + e);
            }
        }

        @Override
        public ValidationResponse validateSchema(Map<String, Object> schema) {
            return delegate != null ? delegate.validateSchema(schema)
                    : JsonSchemaValidator.super.validateSchema(schema);
        }
    }
}
