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
package io.ikanos.spec.exposes.mcp;

/**
 * The {@code meta} block of an exposed MCP resource, emitted as its {@code _meta} on its
 * {@code resources/list} entry ({@code resources/templates/list} for a templated resource) and on
 * the {@code resources/read} content items. {@code meta.ui} carries the security envelope and
 * rendering preferences of an MCP Apps view (SEP-1865).
 */
public class McpResourceMetaSpec extends McpMetaSpec<McpResourceUiSpec> {
}
