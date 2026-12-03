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
package io.ikanos.script.graalvm;

import java.util.Optional;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;

/**
 * What {@link GraalScriptRuntime} needs to know about one GraalVM language, found with
 * {@link java.util.ServiceLoader} (#748). Each {@code ikanos-script-<language>} module implements
 * it beside the GraalVM language's own jars; the runtime offers a language only when both are on
 * the class path. Everything a language does not override (the sandbox, the limits, running the
 * sources, converting the result) is shared.
 */
public interface GraalLanguage {

    /** @return the GraalVM language id, such as {@code js} or {@code python} */
    String id();

    /** @return the names a script step's {@code language} may use for it */
    Set<String> names();

    /**
     * Set language options on a context being built, after the shared sandbox options.
     *
     * @param builder the context builder
     */
    default void configure(Context.Builder builder) {
        // no language option by default
    }

    /**
     * Make the bindings available to the script as {@code context}.
     *
     * @param context the context, before any source is evaluated
     * @param bindingsJson the bindings, as a JSON object
     */
    void bind(Context context, String bindingsJson);

    /**
     * @param context the context, after the main source is evaluated
     * @return the value the script assigned to {@code result}, or empty when it assigned none
     */
    Optional<Value> result(Context context);
}
