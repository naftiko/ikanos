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
package io.ikanos.script.js;

import java.util.Optional;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import io.ikanos.script.graalvm.GraalLanguage;

/**
 * JavaScript (GraalJS) for {@code language: javascript} script steps, run by
 * {@code ikanos-script-graalvm} (#748). The bindings are declared as a global {@code context}
 * variable, and the result is the global {@code result} variable, if the script declared one.
 */
public class JsLanguage implements GraalLanguage {

    @Override
    public String id() {
        return "js";
    }

    @Override
    public Set<String> names() {
        return Set.of("javascript", "js");
    }

    @Override
    public void bind(Context context, String bindingsJson) {
        // A JSON object is a JavaScript object literal
        context.eval("js", "var context = " + bindingsJson + ";");
    }

    @Override
    public Optional<Value> result(Context context) {
        // Tell "no result assigned" from "result = null": only the first is empty
        Value bindings = context.getBindings("js");
        return bindings.hasMember("result") ? Optional.of(bindings.getMember("result"))
                : Optional.empty();
    }
}
