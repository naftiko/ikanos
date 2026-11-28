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

/**
 * Which MCP tools need approval before they run.
 *
 * <p>A tool's {@link io.ikanos.approval.ToolHints} carry its {@code readOnly} and
 * {@code destructive} hints as authored; {@link io.ikanos.approval.ToolApprovalPolicy} applies the
 * MCP defaults for the hints left out. {@link io.ikanos.approval.ToolApprovalMessages} holds the
 * text every approval gate returns or throws, so a tool reads the same to a model whichever
 * framework runs it.</p>
 *
 * <p>This package depends on the JDK only, so the engine and the framework bridges (Spring AI,
 * LangChain4j) share one rule without sharing a dependency. The build enforces it.</p>
 */
package io.ikanos.approval;
