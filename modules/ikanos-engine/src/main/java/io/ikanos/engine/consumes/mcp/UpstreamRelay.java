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
package io.ikanos.engine.consumes.mcp;

import java.util.function.Function;
import io.ikanos.engine.execution.Progress;
import io.modelcontextprotocol.modern.McpSchema;
import reactor.core.publisher.Mono;

/**
 * The bridge from what an upstream MCP server sends during a request to the exposed-side request
 * that caused it. It carries the upstream's progress ({@code notifications/progress}); the log
 * messages and the server-to-client requests of later waves come here too.
 *
 * <p>Nothing is relayed to a caller that did not ask: an upstream request asks for progress (the
 * SDK sends a {@code progressToken} and listens) only when the caller of the exposed request sent
 * one ({@link Progress#relayTarget()}). The progress is the caller's: inside a flow, each upstream
 * call moves the bar within its step's slice; a single re-exposed tool passes it on as the upstream
 * reported it. A relayed message names the consumed namespace, never the upstream's own server
 * name, as upstream text is untrusted.</p>
 */
final class UpstreamRelay {

    private UpstreamRelay() {
    }

    /**
     * The SDK progress listener of an upstream request sent now, on the caller's thread, or
     * {@code null} when the caller does not listen.
     *
     * @param namespace the consumed namespace, which prefixes the upstream's message, or
     *        {@code null}
     */
    static Function<McpSchema.ProgressParams, Mono<Void>> progress(String namespace) {
        Progress.Relay target = Progress.relayTarget();
        if (target == null) {
            return null;
        }
        return params -> {
            if (params.progress() != null) {
                target.relay(params.progress(), params.total(),
                        message(namespace, params.message()));
            }
            return Mono.empty();
        };
    }

    /** The upstream's message, named after the consumed namespace, or {@code null}. */
    static String message(String namespace, String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        return namespace == null ? message : namespace + ": " + message;
    }
}
