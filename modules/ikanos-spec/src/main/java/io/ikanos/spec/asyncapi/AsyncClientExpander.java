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
package io.ikanos.spec.asyncapi;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.async.AsyncClientSpec;

/**
 * Expands each {@code consumes: type: async} entry into the adapter its local AsyncAPI 3.x
 * document describes (plan item 36), once, when the capability loads, as
 * {@link io.ikanos.spec.openapi.OasClientExpander} does for OpenAPI: the engine, the load-time
 * checks and {@code ikanos validate} then see an ordinary adapter with ordinary event sources.
 *
 * <p>The mapping itself is {@link AsyncImportConverter}'s, shared with
 * {@code ikanos import asyncapi}. The document is read from the capability's directory only, as
 * the {@code oas} adapter's is. A part of it that has no Ikanos form (a server variable, a
 * parameterized channel address, a payload that is not JSON Schema, a WebSocket source without
 * an {@code eventId} under {@code events}) fails the load, as do an {@code include} or a
 * {@code from} that names no operation.</p>
 */
public final class AsyncClientExpander {

    /**
     * @param errors one message per problem, each naming the adapter
     * @param warnings one message per part of the document that is left out
     */
    public record Result(List<String> errors, List<String> warnings) {
    }

    private AsyncClientExpander() {
    }

    /**
     * Replace every {@code type: async} entry of {@code capability.consumes} and of a standalone
     * file's root {@code consumes} with its expanded adapter.
     *
     * @param spec the spec, changed in place; {@code null} is a no-op
     * @param capabilityDir the directory the document resolves against, or {@code null} for the
     *        working directory
     * @return the errors and warnings; on an error, the entry in error is left as it was
     */
    public static Result expandAll(IkanosSpec spec, Path capabilityDir) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (spec == null) {
            return new Result(errors, warnings);
        }
        CapabilitySpec capability = spec.getCapability();
        if (capability != null) {
            expandList(capability.getConsumes(), capabilityDir, errors, warnings);
        }
        expandList(spec.getConsumes(), capabilityDir, errors, warnings);
        return new Result(List.copyOf(errors), List.copyOf(warnings));
    }

    /**
     * As {@link #expandAll}, failing on the first adapter in error.
     *
     * @return the warnings
     * @throws IllegalArgumentException listing the errors
     */
    public static List<String> expand(IkanosSpec spec, Path capabilityDir) {
        Result result = expandAll(spec, capabilityDir);
        if (!result.errors().isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", result.errors()));
        }
        return result.warnings();
    }

    private static void expandList(List<ClientSpec> consumes, Path capabilityDir,
            List<String> errors, List<String> warnings) {
        if (consumes == null) {
            return;
        }
        for (int i = 0; i < consumes.size(); i++) {
            if (consumes.get(i) instanceof AsyncClientSpec async) {
                List<String> own = new ArrayList<>();
                ClientSpec expanded = AsyncImportConverter.convert(async, capabilityDir, own,
                        warnings, null);
                if (own.isEmpty() && expanded != null) {
                    consumes.set(i, expanded);
                }
                errors.addAll(own);
            }
        }
    }
}
