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

import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.ReplayableBody;
import io.ikanos.engine.observability.TelemetryBootstrap;

/**
 * Sends a request of a consumed {@code oauth2} adapter and, when the API refuses its token with
 * {@code 401}, renews the token once and sends the request once more (#1218). Shared by every
 * consumed path that speaks HTTP through a Restlet client: declared calls
 * ({@code HttpInvocation}), forward mode ({@code ResourceRestlet}) and the MCP client
 * ({@code McpAuthorizationFilter}, in front of {@code RestletUpstreamTransport}).
 *
 * <p>This is the HTTP form of the credential contract the design describes: the token travels as
 * {@code Authorization: Bearer} ({@link #attach}), a {@code 401} means it was refused
 * ({@link #isRejected}), and a request can be sent again unless its body is a stream from the
 * caller ({@link #canReplay}). Only {@code 401} is retried: a {@code 403} means the token lacks
 * a right, which a new token of the same client does not grant. A second {@code 401} is the
 * caller's to answer, as any upstream error.</p>
 */
public final class OAuth2Retry {

    private OAuth2Retry() {
    }

    /**
     * Sends {@code request} through {@code client} into {@code response}, retrying once after a
     * {@code 401} when {@code tokens} is not {@code null}. The retry goes into a new response,
     * so nothing of the refused answer (a header the client appends, such as
     * {@code Cache-Control} or {@code Vary}) reaches the caller.
     *
     * @param client   the adapter's client
     * @param request  the request, already carrying the manager's bearer token
     * @param response the response to fill first
     * @param tokens   the adapter's token manager, or {@code null} for another credential
     * @return the response to read: {@code response}, or the retry's
     * @throws TokenUnavailableException when the token cannot be renewed
     */
    public static Response handle(Restlet client, Request request, Response response,
            OAuth2TokenManager tokens) {
        // Decided and copied before sending: a streamed body reads as unavailable once it was
        // sent, and the client releases what it sent
        ReplayableBody body = tokens != null && canReplay(request)
                ? ReplayableBody.of(request.getEntity()) : null;
        if (body != null && body.hasContent()) {
            request.setEntity(body.nextTransient());
        }
        client.handle(request, response);
        if (body == null || !isRejected(response)) {
            return response;
        }
        String failed = request.getChallengeResponse().getRawValue();
        String renewed;
        try {
            renewed = tokens.renew(CallerKey.SERVICE, failed);
        } catch (RuntimeException e) {
            // Released, so the connection returns to the pool even if renewal fails
            release(response);
            throw e;
        }
        if (renewed == null) {
            // A refusal renewed the token a moment ago: this one is the caller's to answer
            return response;
        }
        release(response);
        TelemetryBootstrap.get().getMetrics().recordOAuth2RetryOn401(tokens.getNamespace());
        attach(request, renewed);
        if (body.hasContent()) {
            request.setEntity(body.nextTransient());
        }
        Response retry = new Response(request);
        client.handle(request, retry);
        return retry;
    }

    private static void release(Response response) {
        if (response.getEntity() != null) {
            response.getEntity().release();
        }
    }

    /** Puts {@code token} on {@code request} as {@code Authorization: Bearer}. */
    static void attach(Request request, String token) {
        ChallengeResponse bearer = new ChallengeResponse(ChallengeScheme.HTTP_OAUTH_BEARER);
        bearer.setRawValue(token);
        request.setChallengeResponse(bearer);
    }

    /** Whether the API refused the token: {@code 401}, and nothing else. */
    static boolean isRejected(Response response) {
        return Status.CLIENT_ERROR_UNAUTHORIZED.equals(response.getStatus());
    }

    /**
     * Whether {@code request} carried a bearer token and can be sent a second time: no body, or
     * a body that can be read again. A body streamed from the caller, as forward mode sends it,
     * cannot, so that call is answered with its {@code 401}.
     */
    static boolean canReplay(Request request) {
        ChallengeResponse sent = request.getChallengeResponse();
        if (sent == null || !ChallengeScheme.HTTP_OAUTH_BEARER.equals(sent.getScheme())
                || sent.getRawValue() == null) {
            return false;
        }
        // A forwarded GET carries the caller's empty, transient entity: nothing to read twice.
        return ReplayableBody.canRead(request.getEntity());
    }
}
