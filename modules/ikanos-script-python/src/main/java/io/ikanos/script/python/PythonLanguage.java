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
package io.ikanos.script.python;

import java.util.Optional;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import io.ikanos.script.graalvm.GraalLanguage;

/**
 * Python (GraalPy) for {@code language: python} script steps, run by
 * {@code ikanos-script-graalvm} (#748).
 */
public class PythonLanguage implements GraalLanguage {

    @Override
    public String id() {
        return "python";
    }

    @Override
    public Set<String> names() {
        return Set.of("python");
    }

    @Override
    public void configure(Context.Builder builder) {
        // No site import: scripts run without site-packages
        builder.option("python.ForceImportSite", "false");
    }

    /**
     * Python cannot parse a JSON literal as source (true, false and null are not Python), so the
     * JSON text is bound as a variable and parsed with {@code json.loads()}.
     */
    @Override
    public void bind(Context context, String bindingsJson) {
        context.getBindings("python").putMember("__ctx_json", bindingsJson);
        context.eval("python", "import json as __json\n"
                + "context = __json.loads(__ctx_json)\n"
                + "del __ctx_json\n"
                + "del __json");
    }

    /**
     * Module-level variables are not exposed through {@code getBindings()}, so {@code result} is
     * looked up in the module's globals by an expression, which yields an empty list when the
     * script assigned none. The value is read inside a list: GraalPy evaluates a source whose
     * value is {@code None} to the module itself, which would turn {@code result = None} into
     * the module's variables.
     */
    @Override
    public Optional<Value> result(Context context) {
        Value found = context.eval("python",
                "[globals()['result']] if 'result' in globals() else []");
        return found.getArraySize() > 0 ? Optional.of(found.getArrayElement(0))
                : Optional.empty();
    }
}
