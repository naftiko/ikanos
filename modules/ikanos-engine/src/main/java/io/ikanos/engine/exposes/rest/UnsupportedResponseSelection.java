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
package io.ikanos.engine.exposes.rest;

import java.util.ArrayList;
import java.util.List;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.validation.DeclaredResponseValidator;

/**
 * Refuses, when a capability loads, a REST operation whose declared responses select the
 * answer ({@code when}, a response body, {@code headers}): the schema and the spec model accept
 * these fields (#1546), but the REST port does not select a response from them yet, and a
 * capability must never load with fields the engine would silently ignore.
 *
 * <p><b>Temporary.</b> The runtime selection removes this class and its one call in
 * {@code Capability}.</p>
 */
public final class UnsupportedResponseSelection {

    static final String MESSAGE = "declared response selection ('when', headers, a response"
            + " body) is not supported yet";

    private UnsupportedResponseSelection() {
    }

    /**
     * @throws IllegalArgumentException naming each REST operation that declares response
     *         selection
     */
    public static void refuse(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        DeclaredResponseValidator.forEachOperation(spec, (where, operation) -> {
            if (DeclaredResponseValidator.selectsAnswer(operation)) {
                errors.add(where + ": " + MESSAGE + ". Remove 'when', the response body and"
                        + " the headers from its responses.");
            }
        });
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }
}
