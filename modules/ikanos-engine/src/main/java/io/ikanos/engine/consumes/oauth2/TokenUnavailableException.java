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
package io.ikanos.engine.consumes.oauth2;

/**
 * A consumed {@code oauth2} adapter could not get an access token (#260): the token endpoint is
 * unreachable, refused the client, or answered something that is not a bearer token, or a previous
 * failure is still being backed off. The call is not sent. Exposed adapters answer it with
 * {@code 503} and {@code Retry-After} (REST) or an error result (MCP), never as an upstream
 * failure: the API itself was never called.
 *
 * <p>The message names the namespace, never the endpoint's answer, which can echo the submitted
 * secret. It is an {@link IllegalArgumentException}, like
 * {@link io.ikanos.validation.CallerClaimMissingException}, so that every path that handles a bad
 * call already catches it; the adapters then find it in the cause chain ({@link #find}).</p>
 */
public class TokenUnavailableException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    /**
     * The error class under which a journaled action records this failure, so the run that reads
     * it back answers it as a missing token rather than as an upstream failure. The message of
     * that record is {@link #toRecord()}.
     */
    public static final String FAILURE_CLASS = "token-unavailable";

    private final String namespace;
    private final long retryAfterSeconds;

    /**
     * @param namespace         the consumed adapter
     * @param retryAfterSeconds when the next token request may be made, at least 1
     */
    public TokenUnavailableException(String namespace, long retryAfterSeconds) {
        super("Could not get an access token for '" + namespace + "'");
        this.namespace = namespace;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    /** For a failure that waiting does not solve ({@link CallerTokenException}). */
    TokenUnavailableException(String message, String namespace) {
        super(message);
        this.namespace = namespace;
        this.retryAfterSeconds = 1;
    }

    /** @return the consumed adapter's namespace */
    public String getNamespace() {
        return namespace;
    }

    /** @return seconds before the token endpoint is asked again, at least 1 */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    /**
     * @return the message of the journal record of this failure: the wait, then the namespace,
     *         as {@code 4:crm}; {@link #fromRecord} reads it back
     */
    public String toRecord() {
        return retryAfterSeconds + ":" + namespace;
    }

    /**
     * Rebuilds the exception a journaled action recorded under {@link #FAILURE_CLASS}.
     *
     * @param record the record's message, written by {@link #toRecord}
     * @return the exception to throw
     */
    public static TokenUnavailableException fromRecord(String record) {
        long seconds = 1;
        String namespace = "unknown";
        if (record != null) {
            int colon = record.indexOf(':');
            String wait = colon < 0 ? record : record.substring(0, colon);
            if (wait.matches("[0-9]{1,6}")) {
                seconds = Long.parseLong(wait);
            }
            if (colon >= 0 && colon + 1 < record.length()) {
                namespace = record.substring(colon + 1);
            }
        }
        // No namespace has a space
        int space = namespace.indexOf(' ');
        return space < 0 ? new TokenUnavailableException(namespace, seconds)
                : new CallerTokenException(namespace.substring(0, space),
                        namespace.substring(space + 1));
    }

    /**
     * @return the first {@link TokenUnavailableException} in the cause chain of {@code error}, or
     *         {@code null} when there is none
     */
    public static TokenUnavailableException find(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TokenUnavailableException unavailable) {
                return unavailable;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }
}
