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
package io.ikanos.engine.scripting;

import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * A runtime that runs the script steps of one or more languages, found with
 * {@link java.util.ServiceLoader} when its module is on the class path (#748). The engine itself
 * holds no scripting library: Groovy comes from {@code ikanos-script-groovy}, and the GraalVM
 * languages from {@code ikanos-script-graalvm} plus one module per language.
 *
 * <p>{@link ScriptStepExecutor} decides whether a step may run, resolves its language, limits and
 * sources, and builds its bindings; the runtime only runs it. An implementation must be
 * thread-safe: one instance runs every script step of every capability in the JVM.</p>
 */
public interface ScriptRuntime {

    /**
     * Called once, when the runtimes are first needed: a runtime may list only the languages
     * whose own runtime jars it finds.
     *
     * @return the names a script step's {@code language} may use for this runtime, such as
     *         {@code groovy}, or {@code javascript} and {@code js}
     */
    Set<String> languages();

    /**
     * Run the dependencies in their order, then the main source, in a sandbox, with the run's
     * bindings available to the script as {@code context}.
     *
     * @param run the script to run, its language and its limits
     * @return the value the script assigned to {@code result}, as JSON, or {@code null} when it
     *         assigned none
     * @throws IllegalArgumentException when the script fails, is refused by the sandbox, or
     *         exceeds its timeout or statement limit, with a message naming the step
     */
    JsonNode run(ScriptRun run);
}
