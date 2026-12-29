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

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Client ID Metadata Document of a sign-in (#1336): the operator hosts it over HTTPS, its
 * address is the client ID, and the authorization server reads it there.
 */
public final class ClientMetadataDocument {

    private ClientMetadataDocument() {
    }

    /**
     * The metadata of the public, native client {@code ikanos auth login} is.
     *
     * @param redirectUri the address it listens on
     */
    static ObjectNode metadata(String clientName, String redirectUri) {
        ObjectNode node = IkanosMappers.json().createObjectNode();
        node.put("client_name", clientName);
        node.putArray("redirect_uris").add(redirectUri);
        node.putArray("grant_types").add("authorization_code").add("refresh_token");
        node.putArray("response_types").add("code");
        // The redirect address is on the user's machine: "web", the default, may refuse it
        node.put("application_type", "native");
        node.put("token_endpoint_auth_method", "none");
        return node;
    }

    /**
     * The document to host at {@code url}.
     *
     * @return its JSON text
     */
    public static String generate(String url, String clientName, String redirectUri) {
        ObjectNode document = IkanosMappers.json().createObjectNode();
        document.put("client_id", url);
        document.setAll(metadata(clientName, redirectUri));
        return IkanosMappers.json().writerWithDefaultPrettyPrinter().writeValueAsString(document);
    }

    /**
     * Checks the hosted document before the user is sent to a server that would refuse it.
     *
     * @return {@code false} when it could not be read from here, which does not say whether the
     *         authorization server can
     * @throws SignInException when it was read and cannot work, saying why
     */
    static boolean check(Restlet http, String url, String redirectUri) {
        Request request = new Request(Method.GET, url);
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        // An authorization server follows none either
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        Response response = http.handle(request);
        String body = ClientAuthenticator.readBody(response);
        if (response.getStatus() == null || response.getStatus().getCode() != 200) {
            return false;
        }
        String where = "the Client ID Metadata Document at " + url;
        String fix = ". Host the one ikanos auth login --print-client-metadata generates";
        JsonNode document = ClientAuthenticator.object(body);
        if (document == null) {
            throw new SignInException(where + " is not a JSON object" + fix);
        }
        if (!url.equals(document.path("client_id").asString(null))) {
            throw new SignInException(where + " has another client_id than its own address" + fix);
        }
        if (document.path("client_name").asString("").isBlank()) {
            throw new SignInException(where + " has no client_name" + fix);
        }
        List<String> redirects = new ArrayList<>();
        document.path("redirect_uris").forEach(uri -> redirects.add(uri.asString("")));
        if (redirects.stream().noneMatch(listed -> sameRedirect(listed, redirectUri))) {
            throw new SignInException(where + " does not list the redirect address " + redirectUri
                    + " in redirect_uris" + fix + ", or name a listed one with --redirect-uri");
        }
        return true;
    }

    /** Whether they are the same, whatever the port on a loopback address (RFC 8252 §7.3). */
    static boolean sameRedirect(String listed, String used) {
        if (listed.equals(used)) {
            return true;
        }
        try {
            URI one = URI.create(listed);
            URI other = URI.create(used);
            return SecureUris.isLoopback(listed) && SecureUris.isLoopback(used)
                    && one.getScheme().equals(other.getScheme())
                    && one.getHost().equalsIgnoreCase(other.getHost())
                    && String.valueOf(one.getRawPath()).equals(String.valueOf(other.getRawPath()))
                    && one.getRawQuery() == null && other.getRawQuery() == null;
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }
}
