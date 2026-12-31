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
package io.ikanos.spec.consumes.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The {@code files} block of a consumed MCP adapter (experimental): the switch of the draft MCP
 * files extension ({@code io.modelcontextprotocol/files}) on the client side. When it is present,
 * Ikanos declares the extension, with its {@code download} setting, on each request to the
 * upstream, so the upstream lists and serves its tools that take or return files. It has no
 * settings yet: {@code files: {}} turns it on. The class annotation lets Jackson write it as
 * {@code {}} (an unannotated class with no properties fails to serialize), which the spec digest
 * and every spec writer need.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class McpClientFilesSpec {
}
