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
 * Runs the MCP tools of Ikanos capabilities inside an application's JVM, with no MCP server.
 *
 * <p>{@link io.ikanos.embedded.EmbeddedCapabilities} loads capabilities and starts and stops their
 * outbound clients; it never starts a server adapter or binds a port.
 * {@link io.ikanos.embedded.EmbeddedToolCatalog} lists the tools of their {@code type: mcp}
 * exposes, under the names a framework shows to its model, and
 * {@link io.ikanos.embedded.EmbeddedTool#call} runs one, returning a
 * {@link io.ikanos.embedded.ToolOutcome}: a result, an error the capability wrote for the model, or
 * a failure whose details stay in the log.</p>
 *
 * <p>{@link io.ikanos.embedded.EmbeddedCodeMode} offers declarative code mode over a catalog
 * (experimental): three meta-tools through which a model submits an Ikanos flow, which runs in the
 * process within {@link io.ikanos.embedded.CodeModeLimits}, after the application approves it
 * when it needs approval.</p>
 *
 * <p>Framework bridges (Spring AI Ikanos, LangChain4j Ikanos) build on these types and add only
 * their framework's adapters. The {@code ikanos-embedded-tck} module holds the conformance cases
 * every bridge runs.</p>
 */
package io.ikanos.embedded;
