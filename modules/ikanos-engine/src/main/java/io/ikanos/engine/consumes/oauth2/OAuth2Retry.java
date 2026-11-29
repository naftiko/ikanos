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
import org.restlet.representation.Representation;
import io.ikanos.engine.observability.TelemetryBootstrap;

/**
 * Sends a request of a consumed {@code oauth2} adapter and, when the API refuses its token with
 * {@code 401}, renews the token once and sends the request once more (#1218). Shared by every
 * consumed path that speaks HTTP through a Restlet client: declared calls
 * ({@code HttpInvocation}), forward mode ({@code ResourceRestlet}) and the MCP client
 * ({@code McpStreamableHttpTransport}).
 *
 * <p>This is the HTTP form of the credential contract the design describes: the token travels as
 * {@code Authorization: Bearer} ({@link #attach}), a {@code 401} means it was refused
 * ({@link #isRejected}), and a request can be sent again unless its body is a stream
 * ({@link #canReplay}). Only {@code 401} is retried: a {@code 403} means the token lacks a right,
 * which a new token of the same client does not grant. A second {@code 401} is the caller's to
 * answer, as any upstream error.</p>
 */
public final class OAuth2Retry {

    private OAuth2Retry() {
    }

    /**
     * Sends {@code request} through {@code client} into {@code response}, retrying once after a
     * {@code 401} when {@code tokens} is not {@code null}.
     *
     * @param client   the adapter's client
     * @param request  the request, already carrying the manager's bearer token
     * @param response the response to fill
     * @param tokens   the adapter's token manager, or {@code null} for another credential
     * @throws TokenUnavailableException when the token cannot be renewed
     */
    public static void handle(Restlet client, Request request, Response response,
            OAuth2TokenManager tokens) {
        // Decided before sending: a streamed body reads as unavailable once it was sent
        boolean replayable = tokens != null && canReplay(request);
        client.handle(request, response);
        if (!replayable || !isRejected(response)) {
            return;
        }
        String failed = request.getChallengeResponse().getRawValue();
        String renewed = tokens.renew(CallerKey.SERVICE, failed);
        TelemetryBootstrap.get().getMetrics().recordOAuth2RetryOn401(tokens.getNamespace());
        attach(request, renewed);
        reset(response);
        client.handle(request, response);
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
        Representation entity = request.getEntity();
        // A forwarded GET carries the caller's empty, transient entity: nothing to read twice
        return entity == null || !entity.isAvailable() || entity.getSize() == 0
                || !entity.isTransient();
    }

    /** Clears what the refused answer left in {@code response}, so the retry fills it anew. */
    private static void reset(Response response) {
        if (response.getEntity() != null) {
            response.getEntity().release();
        }
        response.setEntity(null);
        response.setStatus(Status.SUCCESS_OK);
        response.getHeaders().clear();
        response.getChallengeRequests().clear();
        response.getCookieSettings().clear();
        response.setLocationRef((String) null);
    }
}
