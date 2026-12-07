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
package io.ikanos.engine.exposes;

import java.util.function.Consumer;
import java.util.function.Predicate;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Status;

/**
 * Puts an authentication restlet in front of an adapter with {@code authentication.required: false}
 * (#1291): a request that carries a credential goes through the authentication, which checks it and
 * refuses an invalid one as before; a request without one skips it, marked as anonymous
 * ({@link AccessControl#markAnonymous}), and reaches the adapter. When the call it reaches needs a
 * credential ({@link AccessControl#requireCredential}), the response gets the challenge of the
 * authentication's scheme, as a request without a credential does when it is required.
 *
 * <p>For {@code basic}, {@code digest}, {@code bearer} and {@code apikey}. The OAuth 2.1 restlet
 * handles a request without a token itself, since it also serves Protected Resource Metadata.</p>
 */
public class OptionalCredentialRestlet extends Restlet {

    private final Restlet authentication;
    private final Restlet next;
    private final Predicate<Request> hasCredential;
    private final Consumer<Response> challenge;

    /**
     * @param authentication the authentication restlet, whose next restlet is {@code next}
     * @param next the restlet a request without a credential goes to directly
     * @param hasCredential whether a request carries the credential the authentication reads
     * @param challenge adds the scheme's challenge to a {@code 401} response
     */
    public OptionalCredentialRestlet(Restlet authentication, Restlet next,
            Predicate<Request> hasCredential, Consumer<Response> challenge) {
        super(next.getContext());
        this.authentication = authentication;
        this.next = next;
        this.hasCredential = hasCredential;
        this.challenge = challenge;
    }

    @Override
    public void handle(Request request, Response response) {
        if (hasCredential.test(request)) {
            authentication.handle(request, response);
            return;
        }
        AccessControl.markAnonymous(request);
        next.handle(request, response);
        if (AccessControl.isChallengeRequired(response)) {
            // Set again: the Restlet MCP server's JSON-RPC error answer replaces the 401 that
            // requireCredential set with a 400, and schemes with no challenge add nothing
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            challenge.accept(response);
        }
    }

    /** Whether the request sends an {@code Authorization} header, of any scheme. */
    public static boolean hasAuthorizationHeader(Request request) {
        return request.getChallengeResponse() != null
                || request.getHeaders().getFirstValue("Authorization", true) != null;
    }

}
