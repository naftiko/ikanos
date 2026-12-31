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
package io.ikanos.engine.exposes.mcp;

import java.util.function.Supplier;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.exposes.CallerBinding;

/**
 * The principal of the MCP request being dispatched, for state that must be bound to it: a
 * multi round-trip {@code requestState}, a task. It is the caller the authentication names (see
 * {@link AgentIdentityResolver#ownerOf}), or {@value #ANONYMOUS} when it names none.
 */
public final class McpCallContext {

    /** The principal of a request without a resolved identity. */
    public static final String ANONYMOUS = "anonymous";

    private static final ThreadLocal<String> PRINCIPAL = new ThreadLocal<>();

    private McpCallContext() {
    }

    /** Runs {@code work} on behalf of {@code principal}. */
    static <T> T as(String principal, Supplier<T> work) {
        String previous = PRINCIPAL.get();
        PRINCIPAL.set(principal);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                PRINCIPAL.remove();
            } else {
                PRINCIPAL.set(previous);
            }
        }
    }

    /** The principal of the current request. */
    public static String principal() {
        String principal = PRINCIPAL.get();
        return principal != null ? principal : ANONYMOUS;
    }

    /** The binding of the current request to its caller's token: what it may come back for. */
    public static String presented() {
        return CallerBinding.of(principal(), LiveCaller.current());
    }

    /**
     * What a call of the current request leaves behind is bound to.
     *
     * @param toToken whether the entry called reaches a consumed adapter with
     *        {@code propagation: exchange} (#1631): bound to the token then, not to its owner only
     */
    public static String binding(boolean toToken) {
        return toToken ? presented() : principal();
    }
}
