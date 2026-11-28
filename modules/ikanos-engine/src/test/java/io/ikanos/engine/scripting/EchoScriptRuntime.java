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
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in runtime for the engine tests, which have no scripting library on their class path
 * (#748): it runs nothing and returns what it was handed, so a test can check what
 * {@link ScriptStepExecutor} resolved. A main script whose text contains {@code FAIL} fails, and
 * one whose text contains {@code NO-RESULT} returns no result. Registered for the engine tests
 * in {@code src/test/resources/META-INF/services}.
 */
public class EchoScriptRuntime implements ScriptRuntime {

    private final ObjectMapper mapper = IkanosMappers.json();

    @Override
    public Set<String> languages() {
        return Set.of("javascript", "groovy");
    }

    @Override
    public JsonNode run(ScriptRun run) {
        if (run.main().text().contains("FAIL")) {
            throw new IllegalArgumentException("Script step '" + run.stepName() + "' failed");
        }
        if (run.main().text().contains("NO-RESULT")) {
            return null;
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("language", run.language());
        result.put("main", run.main().path());
        ArrayNode dependencies = result.putArray("dependencies");
        run.dependencies().forEach(dependency -> dependencies.add(dependency.path()));
        result.put("statementLimit", run.statementLimit());
        result.put("timeoutMs", run.timeoutMs());
        result.set("context", mapper.valueToTree(run.bindings()));
        return result;
    }
}
