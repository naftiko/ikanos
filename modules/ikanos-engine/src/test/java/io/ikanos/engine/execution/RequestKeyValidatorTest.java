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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * The engine checks a {@code requestKey} at load with its own copy of the schema's format, since
 * the load reads the YAML without the schema: the copy must stay equal to the schema's.
 */
class RequestKeyValidatorTest {

    private static JsonNode requestKeySchema() throws Exception {
        try (InputStream in = RequestKeyValidatorTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            JsonNode elicit = IkanosMappers.json().readTree(in).path("$defs")
                    .path("OperationStepElicit").path("allOf");
            for (JsonNode part : elicit) {
                JsonNode requestKey = part.path("properties").path("requestKey");
                if (!requestKey.isMissingNode()) {
                    return requestKey;
                }
            }
            throw new AssertionError("OperationStepElicit declares no requestKey");
        }
    }

    @Test
    void formatShouldEqualTheSchemaPattern() throws Exception {
        assertEquals(requestKeySchema().path("pattern").asString(),
                RequestKeyValidator.FORMAT.pattern());
    }

    @Test
    void maxLengthShouldEqualTheSchemaMaxLength() throws Exception {
        assertEquals(requestKeySchema().path("maxLength").asInt(),
                RequestKeyValidator.MAX_LENGTH);
    }
}
