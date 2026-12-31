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
 * A consumed adapter with {@code propagation: exchange} (#1631) has no token for this caller, and
 * that is the caller's to solve: there is none, its token cannot be exchanged, or the authorization
 * server refused it. Unlike other {@link TokenUnavailableException}s, waiting does not help: exposed
 * adapters answer {@code 403}, or {@code 401} to an anonymous caller. The call was not sent, and
 * never goes under the adapter's own identity instead.
 */
public final class CallerTokenException extends TokenUnavailableException {

    private static final long serialVersionUID = 1L;

    /** No request of an authenticated caller is being served. */
    static final String NO_CALLER = "no-caller";

    /** The caller's token does not say who issued it or for whom. */
    static final String NO_IDENTITY = "no-identity";

    /** The caller's token expired since the request came. */
    static final String EXPIRED = "expired";

    private final String reason;

    /** @param reason one of the constants above, or the server's RFC 6749 error code */
    CallerTokenException(String namespace, String reason) {
        super(message(namespace, reason), namespace);
        this.reason = reason;
    }

    private static String message(String namespace, String reason) {
        return switch (reason) {
            case NO_CALLER -> "'" + namespace + "' is called with the identity of the caller, and"
                    + " this call has no caller with an access token";
            case NO_IDENTITY -> "'" + namespace + "' is called with the identity of the caller,"
                    + " whose access token has no iss or no sub claim";
            case EXPIRED -> "The caller's access token expired before the call to '" + namespace
                    + "'";
            case "interaction_required", "consent_required", "login_required" ->
                "The authorization server of '" + namespace + "' needs the user to sign in or"
                        + " consent again (" + reason + ")";
            default -> "The authorization server of '" + namespace + "' refused the caller's"
                    + " access token (" + reason + ")";
        };
    }

    /** @return why, one of the constants of this class or an RFC 6749 error code */
    public String getReason() {
        return reason;
    }

    /** @return the record of {@link TokenUnavailableException#toRecord}, then the reason */
    @Override
    public String toRecord() {
        return super.toRecord() + " " + reason;
    }
}
