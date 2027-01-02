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
package io.ikanos.engine.consumes;

import java.io.IOException;
import tools.jackson.databind.JsonNode;

/**
 * Protocol-neutral result of one consumed invocation.
 *
 * <p>Every reader in the engine (step orchestration, aggregate flows, the MCP tool and resource
 * handlers, the REST resource restlet) consumes this interface instead of a protocol-specific type.
 * Each client adapter keeps its native body form and converts lazily:</p>
 *
 * <ul>
 *   <li>{@link #text()} reads the body once and memoizes it, so it can be read again;</li>
 *   <li>{@link #document()} returns the body as a JSON tree. Adapters whose native result is
 *       already a tree (MCP {@code structuredContent}, SQL rows, an in-process flow) return it
 *       directly; the HTTP adapter converts using the operation's {@code outputRawFormat};</li>
 *   <li>{@link #bytes(long)} returns the body as bounded raw bytes for the binary-content path.
 *       Reading bytes and reading text from the same streamed body are mutually exclusive.</li>
 * </ul>
 *
 * <p>Implementations are used by a single request thread and need not be thread-safe.</p>
 */
public interface ConsumedResult {

    /** @return the protocol-neutral outcome; never {@code null} */
    Outcome outcome();

    /**
     * HTTP-equivalent status code. Non-HTTP adapters map their native outcome to the nearest HTTP
     * code at the source, so the REST exposer can put it on the wire without a translation table.
     *
     * @return the status code
     */
    int status();

    /** @return a human-readable reason for {@link #status()}, or {@code null} */
    String reason();

    /**
     * Strict success test: {@code true} only when {@link #status()} is 2xx (200-299).
     *
     * <p>Unlike {@link Outcome#SUCCESS}, which means "not an error", a 3xx and a missing status
     * ({@code 0}) are not successful. Step orchestration uses this test so a call step only
     * feeds later steps when the upstream answered 2xx (#739).</p>
     *
     * @return whether the status is in the 2xx range
     */
    default boolean isSuccessful() {
        int status = status();
        return status >= 200 && status < 300;
    }

    /**
     * Whether the call got no HTTP answer at all: a connection failure, which Restlet reports with
     * a connector code (1000-1099) instead of an HTTP status, or no status. Exposed adapters then
     * answer that the upstream call failed rather than forwarding the code (#873).
     *
     * @return whether no HTTP response was received
     */
    default boolean noResponseReceived() {
        return noResponseReceived(status());
    }

    /**
     * @param status a consumed status code
     * @return whether it means no HTTP response was received: 0 or a Restlet connector code
     */
    static boolean noResponseReceived(int status) {
        return status <= 0 || (status >= 1000 && status <= 1099);
    }

    /**
     * Why the call failed without an answer, such as a refused connection, a timeout or a DNS
     * failure. The log line under an error reference carries it, so an operator can tell these
     * cases apart (#873).
     *
     * @return the failure cause, or {@code null} when the adapter has none
     */
    default Throwable failureCause() {
        return null;
    }

    /**
     * A generic reason for a failure, written by the adapter and safe to show a caller: it never
     * quotes the upstream answer, SQL text, schema or constraint names, or bound values. Exposed
     * adapters use it as the public message of an error answer when the failure has no body.
     *
     * @return the reason, or {@code null} when the adapter has none for this result (the
     *         default), as for an HTTP call, whose reason phrase is the upstream's
     */
    default String publicReason() {
        return null;
    }

    /**
     * Whether the adapter chose the failure's {@link #status()} knowing its cause, as one the
     * caller can act on: a value the caller sent (400), a constraint the caller's request breaks
     * (409), a missing row (404), a database that is busy (503) or too slow (504). An exposed REST
     * operation then answers that status, with {@link #publicReason()} as its message, rather
     * than {@code 502} (#1546). An upstream HTTP error is never caller-facing: its {@code 400} is
     * as often Ikanos's own request as the caller's, and its {@code 401} or {@code 403} names
     * Ikanos's credential.
     *
     * @return {@code false} by default
     */
    default boolean callerFacing() {
        return false;
    }

    /**
     * The protocol-neutral outcome of the call ({@code StepOutcomes}), when the adapter can tell
     * it better than its status, such as a SQL connection failure reported as 502; {@code null}
     * to derive it from the status.
     */
    default String stepOutcome() {
        return null;
    }

    /** @return {@code true} when the result carries a non-empty body */
    boolean hasBody();

    /**
     * Effective contract media type of the body. For a binary operation this applies the
     * binary-content precedence (declared {@code outputMediaType}, then a specific upstream type,
     * then the upstream type, then {@code application/octet-stream}).
     *
     * @return the media type, or {@code null} when unknown
     */
    String mediaType();

    /**
     * The body as text, read once and memoized.
     *
     * @return the text, or {@code null} when there is no body
     * @throws IOException if the body cannot be read
     */
    String text() throws IOException;

    /**
     * The body as a JSON tree.
     *
     * @return the tree, or {@code null} when the body is absent, empty, or binary
     * @throws IOException if the body cannot be read or converted
     */
    JsonNode document() throws IOException;

    /**
     * Whether {@link #document()} is the adapter's native tree rather than a conversion of
     * {@link #text()}. Steps then read the tree directly, so values that JSON text would round,
     * such as SQL decimals, keep their precision.
     *
     * @return {@code true} when the tree is native; {@code false} by default
     */
    default boolean nativeDocument() {
        return false;
    }

    /**
     * The body as raw bytes, enforcing a hard size cap while reading. Idempotent.
     *
     * @param maxBytes the cap in bytes
     * @return the bytes, or {@code null} when there is no body
     * @throws io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException if the body
     *         exceeds {@code maxBytes}
     * @throws IOException if the body cannot be read
     */
    byte[] bytes(long maxBytes) throws IOException;

    /** @return the output declarations of the operation that produced this result */
    ConsumedOperationView operation();

    /**
     * Release the upstream body without reading it, for example when a failed step discards
     * the result. Calling it more than once, or on a result without a body, is harmless.
     * The default does nothing, for results that hold no releasable resource.
     */
    default void release() {
        // nothing to release by default
    }

    /**
     * A header of the answer, such as the {@code Content-Length} of a {@code HEAD}: what a check
     * reads when the answer has no body.
     *
     * @param name the header name, compared without case
     * @return its first value, or {@code null} when the answer has none or the protocol carries
     *         no headers
     */
    default String header(String name) {
        return null;
    }

    /**
     * How long the upstream says this answer stays fresh, from its caching headers. Used when an
     * exposed resource opts in with {@code ttlFromUpstream}.
     *
     * @return the freshness; {@link Freshness#UNKNOWN} when the protocol carries none
     */
    default Freshness freshness() {
        return Freshness.UNKNOWN;
    }
}
