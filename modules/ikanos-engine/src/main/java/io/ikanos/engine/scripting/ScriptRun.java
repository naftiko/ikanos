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

import java.util.List;
import java.util.Map;

/**
 * One script step to run, as {@link ScriptStepExecutor} hands it to a {@link ScriptRuntime}:
 * everything is resolved, so the runtime makes no decision of its own about defaults or
 * permissions.
 *
 * @param stepName the step's name, for error messages
 * @param language the language, as the step (or the control adapter's default) names it
 * @param main the main script
 * @param dependencies the scripts to run before the main one, in order; never {@code null}
 * @param bindings the values the script reads as {@code context}: runtime parameters, previous
 *        step outputs and the step's {@code with} values, as plain Java maps, lists and scalars
 * @param statementLimit the maximum number of statements, for runtimes that can count them
 * @param timeoutMs the maximum duration of the run, in milliseconds; {@code 0} or less for none
 */
public record ScriptRun(String stepName, String language, ScriptSource main,
        List<ScriptSource> dependencies, Map<String, Object> bindings, long statementLimit,
        int timeoutMs) {

    public ScriptRun {
        dependencies = dependencies != null ? List.copyOf(dependencies) : List.of();
    }
}
