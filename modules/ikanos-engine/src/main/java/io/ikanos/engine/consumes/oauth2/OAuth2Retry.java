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

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Status;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;
import io.ikanos.engine.observability.TelemetryBootstrap;

/**
 * Sends a request of a consumed {@code oauth2} adapter and, when the API refuses its token, gets
 * another one and sends the request again: once after a {@code 401}, with a renewed token (#1218),
 * and once after a {@code 403} with {@code error="insufficient_scope"} (RFC 6750 §3.1), with a
 * token that has the scopes the API asks for (#1611). Shared by every
 * consumed path that speaks HTTP through a Restlet client: declared calls
 * ({@code HttpInvocation}), forward mode ({@code ResourceRestlet}), the Smithy adapter and the MCP
 * client ({@code McpAuthorizationFilter}, in front of {@code RestletUpstreamTransport}).
 *
 * <p>With {@code lazy: true} (#1611), a request goes without a token until the API answers a first
 * {@code 401}; that request is then sent again with one, as is every later one.</p>
 *
 * <p>This is the HTTP form of the credential contract the design describes: the token travels as
 * {@code Authorization: Bearer} ({@link #attach}), a {@code 401} means it was refused
 * ({@link #isRejected}), and a request can be sent again unless its body is a stream from the
 * caller ({@link #canReplay}). Any other {@code 403} means the client lacks
 * a right, which no token of the same client grants. The same refusal a second time is the
 * caller's to answer, as any upstream error.</p>
 */
public final class OAuth2Retry {

    /** Marks a request of a {@code lazy} adapter sent without a token, for {@link #handle}. */
    private static final String WITHOUT_TOKEN = "io.ikanos.oauth2.without-token";

    /** Whose token a request carries, under {@code propagation: exchange}, for {@link #handle}. */
    private static final String SENDER = "io.ikanos.oauth2.sender";

    /** The manager of one caller's token, and that caller. */
    private record Sender(OAuth2TokenManager tokens, LiveCaller caller) {
    }

    private OAuth2Retry() {
    }

    /** Lets {@code request} go without a token, one being sent only if the API asks for it. */
    private static void sendWithoutToken(Request request) {
        request.getAttributes().put(WITHOUT_TOKEN, Boolean.TRUE);
    }

    /**
     * Puts the token of an adapter on {@code request}, or lets it go without one while a
     * {@code lazy} adapter's API has not asked for it (#1611). Under {@code propagation: exchange}
     * it is that of the caller of this thread, whom {@link #handle} renews it for.
     *
     * @throws TokenUnavailableException when no token can be obtained now
     */
    public static void authorize(Request request, OAuth2TokenManager tokens) {
        OAuth2TokenManager own = tokens.forCaller();
        if (own.exchangesCallerToken()) {
            request.getAttributes().put(SENDER, new Sender(own, LiveCaller.current()));
        }
        if (own.awaitsChallenge()) {
            sendWithoutToken(request);
        } else {
            attach(request, own.token(own.owner()));
        }
    }

    /**
     * Sends {@code request} through {@code client} into {@code response}, retrying as the class
     * says when {@code adapter} is not {@code null}. A retry goes into a new response,
     * so nothing of the refused answer (a header the client appends, such as
     * {@code Cache-Control} or {@code Vary}) reaches the caller.
     *
     * @param client   the adapter's client
     * @param request  the request, already carrying the manager's bearer token
     * @param response the response to fill first
     * @param adapter  the adapter's token manager, or {@code null} for another credential
     * @return the response to read: {@code response}, or the last retry's
     * @throws TokenUnavailableException when the token cannot be renewed
     */
    public static Response handle(Restlet client, Request request, Response response,
            OAuth2TokenManager adapter) {
        // Only the caller this request was authorized for can have its token renewed
        Sender sender = adapter != null && adapter.exchangesCallerToken()
                && request.getAttributes().remove(SENDER) instanceof Sender found ? found : null;
        OAuth2TokenManager tokens = sender != null ? sender.tokens()
                : adapter == null || adapter.exchangesCallerToken() ? null : adapter;
        // Decided before sending: a streamed body reads as unavailable once it was sent
        boolean anonymous = tokens != null
                && request.getAttributes().remove(WITHOUT_TOKEN) != null;
        boolean replayable = tokens != null && (canReplay(request)
                || (anonymous && canRepeat(request.getEntity())));
        // And the body is copied before sending: the client releases what it sent, and an
        // in-memory byte array (a multipart body) can be read only once, so the first send
        // gets a copy too
        Representation original = request.getEntity();
        byte[] body = replayable ? snapshot(original) : null;
        if (replayable && body == null && original != null && original.isAvailable()
                && original.getSize() != 0) {
            replayable = false;
        }
        if (body != null) {
            request.setEntity(copy(original, body));
        }
        client.handle(request, response);
        if (anonymous && isRejected(response)) {
            // Even when this request cannot be sent again: the next ones carry a token
            tokens.challenged(BearerChallenge.parameters(response));
        }
        Response answer = response;
        // Each at most once, in either order, after the first token of a lazy adapter
        boolean renewed = false;
        boolean steppedUp = false;
        while (replayable) {
            boolean rejected = isRejected(answer);
            boolean first = request.getChallengeResponse() == null;
            if (first && !rejected) {
                break;
            }
            if (rejected ? renewed : steppedUp || !BearerChallenge.isInsufficientScope(answer)) {
                break;
            }
            Response refusal = answer;
            String next = sender == null ? another(request, refusal, tokens, rejected)
                    : LiveCaller.runAs(sender.caller(),
                            () -> another(request, refusal, tokens, rejected));
            if (next == null) {
                break;
            }
            release(answer);
            if (!rejected) {
                steppedUp = true;
            } else if (!first) {
                renewed = true;
                TelemetryBootstrap.get().getMetrics().recordOAuth2RetryOn401(tokens.getNamespace());
            }
            attach(request, next);
            if (body != null) {
                request.setEntity(copy(original, body));
            }
            answer = new Response(request);
            client.handle(request, answer);
        }
        if (tokens != null && request.getChallengeResponse() != null
                && BearerChallenge.isInsufficientScope(answer)) {
            tokens.reportInsufficientScope(asked(answer));
        }
        return answer;
    }

    /**
     * The token to send {@code request} again with, or {@code null} when the refusal is the
     * caller's to answer: a refusal renewed the token a moment ago, or no token with the scopes
     * asked for can be had.
     */
    private static String another(Request request, Response answer, OAuth2TokenManager tokens,
            boolean rejected) {
        try {
            if (request.getChallengeResponse() == null) {
                return tokens.tokenAfterChallenge();
            }
            String refused = request.getChallengeResponse().getRawValue();
            return rejected ? tokens.renew(tokens.owner(), refused)
                    : tokens.stepUp(tokens.owner(), refused, asked(answer));
        } catch (RuntimeException e) {
            // Released, so the connection returns to the pool even if no token can be had
            release(answer);
            throw e;
        }
    }

    private static List<String> asked(Response answer) {
        return BearerChallenge.scopes(BearerChallenge.parameters(answer).get("scope"));
    }

    private static void release(Response response) {
        if (response.getEntity() != null) {
            response.getEntity().release();
        }
    }

    /** The bytes of a body that can be read again, or {@code null} for none or unreadable. */
    private static byte[] snapshot(Representation entity) {
        if (entity == null || !entity.isAvailable() || entity.getSize() == 0) {
            return null;
        }
        try (InputStream in = entity.getStream()) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * A new body with {@code bytes} and the metadata of {@code original}, with its size set, so
     * it is sent with {@code Content-Length} rather than chunked.
     */
    private static Representation copy(Representation original, byte[] bytes) {
        ByteArrayRepresentation copy =
                new ByteArrayRepresentation(bytes, original.getMediaType());
        copy.setSize(bytes.length);
        copy.setCharacterSet(original.getCharacterSet());
        copy.setLanguages(original.getLanguages());
        copy.setEncodings(original.getEncodings());
        copy.setDisposition(original.getDisposition());
        return copy;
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
        return canRepeat(request.getEntity());
    }

    private static boolean canRepeat(Representation entity) {
        // A forwarded GET carries the caller's empty, transient entity: nothing to read twice.
        // A byte array is in memory, whatever it says: only a caller's stream is refused.
        return entity == null || !entity.isAvailable() || entity.getSize() == 0
                || !entity.isTransient() || entity instanceof ByteArrayRepresentation;
    }
}
