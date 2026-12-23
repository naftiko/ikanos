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

import java.util.List;
import java.util.Map;

import io.ikanos.engine.exposes.mcp.files.McpFiles;
import io.ikanos.validation.BinarySize;
import io.ikanos.validation.InputSchemas;
import io.ikanos.spec.InputParameterSpec;

/**
 * Builds the JSON Schema advertised as a tool's {@code inputSchema} in {@code tools/list} from its
 * declared input parameters.
 */
final class McpToolInputSchema {

    private McpToolInputSchema() {}

    static Map<String, Object> forParameters(List<InputParameterSpec> inputParams) {
        return InputSchemas.forParameters(inputParams, McpToolInputSchema::fileSchema);
    }

    static Map<String, Object> propertySchema(InputParameterSpec param) {
        return InputSchemas.propertySchema(param, McpToolInputSchema::fileSchema);
    }

    /** Files extension (experimental): the draft's file object, marked x-mcp-file. */
    private static Map<String, Object> fileSchema(InputParameterSpec param) {
        return McpFiles.fileInputSchema(param.getDescription(), param.getAccept(),
                param.getMaxSize() != null ? BinarySize.parse(param.getMaxSize()) : null);
    }
}
