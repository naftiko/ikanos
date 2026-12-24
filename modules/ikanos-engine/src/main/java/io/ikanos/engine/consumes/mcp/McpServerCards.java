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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Reads the MCP Server Card (SEP-2127) a consumed MCP adapter names in {@code discovery.card},
 * when the capability loads: what it takes from it is the endpoint of the first
 * {@code streamable-http} remote, the revisions it supports, and whether it asks for a credential.
 *
 * <p>A card is untrusted: its remote URL must be {@code https://} unless it targets the loopback
 * interface, must take no variables, and nothing of the card but these three facts is used. A
 * card never gives a credential: it only says one is needed.</p>
 */
final class McpServerCards {

    /** The largest card read: a card is a small document. */
    static final int MAX_CARD_BYTES = 256 * 1024;

    private static final MediaType CARD_MEDIA_TYPE =
            MediaType.valueOf("application/mcp-server-card+json");

    /**
     * What a consumed adapter takes from a card.
     *
     * @param endpoint the URL of the first {@code streamable-http} remote
     * @param versions the revisions that remote supports; empty when it lists none
     * @param asksForCredential whether that remote declares headers or variables, such as an
     *        {@code Authorization} header, that a client fills with a credential
     */
    record Card(String endpoint, List<String> versions, boolean asksForCredential) {
    }

    private McpServerCards() {
    }

    /**
     * Reads the card at {@code url} through {@code client}, which must be started.
     *
     * @throws IllegalArgumentException when the card cannot be read, or gives no usable remote
     */
    static Card read(Client client, String namespace, String url) {
        if (!SecureUris.isHttpsOrLoopback(url)) {
            throw new IllegalArgumentException("consumes '" + namespace + "' discovery.card must"
                    + " be an https:// URI unless it targets localhost");
        }
        Request request = new Request(Method.GET, url);
        request.getClientInfo().setAcceptedMediaTypes(List.of(
                new Preference<>(CARD_MEDIA_TYPE), new Preference<>(MediaType.APPLICATION_JSON)));
        Response response = client.handle(request);
        String text;
        try {
            if (!response.getStatus().isSuccess() || response.getEntity() == null) {
                throw new IllegalArgumentException("consumes '" + namespace + "' cannot read its"
                        + " server card " + url + ": " + response.getStatus());
            }
            long size = response.getEntity().getSize();
            if (size > MAX_CARD_BYTES) {
                throw tooLarge(namespace, url);
            }
            text = bounded(response.getEntity().getStream(), namespace, url);
        } catch (IOException e) {
            throw new IllegalArgumentException("consumes '" + namespace + "' cannot read its"
                    + " server card " + url + ": " + e.getMessage(), e);
        } finally {
            response.release();
        }
        if (text.isBlank()) {
            throw new IllegalArgumentException("consumes '" + namespace + "' server card " + url
                    + " is empty");
        }
        return parse(namespace, url, text);
    }

    /**
     * The text of a card, read up to {@link #MAX_CARD_BYTES} bytes: a body that goes on is
     * refused without being held whole, whatever its {@code Content-Length} said.
     */
    static String bounded(InputStream stream, String namespace, String url) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            byte[] bytes = in.readNBytes(MAX_CARD_BYTES + 1);
            if (bytes.length > MAX_CARD_BYTES) {
                throw tooLarge(namespace, url);
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static IllegalArgumentException tooLarge(String namespace, String url) {
        return new IllegalArgumentException("consumes '" + namespace + "' server card " + url
                + " is larger than " + MAX_CARD_BYTES + " bytes");
    }

    /** What {@link #read} takes from the text of a card. */
    static Card parse(String namespace, String url, String text) {
        JsonNode card;
        try {
            card = IkanosMappers.json().readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("consumes '" + namespace + "' server card " + url
                    + " is not JSON");
        }
        for (JsonNode remote : card.path("remotes")) {
            if (!"streamable-http".equals(remote.path("type").asString(null))) {
                continue;
            }
            String endpoint = remote.path("url").asString(null);
            if (endpoint == null || endpoint.isBlank()) {
                break;
            }
            if (endpoint.contains("{")) {
                throw new IllegalArgumentException("consumes '" + namespace + "' server card "
                        + url + " gives a remote URL with variables: declare endpoint");
            }
            if (!SecureUris.isHttpsOrLoopback(endpoint)) {
                throw new IllegalArgumentException("consumes '" + namespace + "' server card "
                        + url + " gives a remote that is not https:// outside localhost");
            }
            if (SecureUris.isLoopback(endpoint) && !SecureUris.isLoopback(url)) {
                // A card from elsewhere must not point the adapter at a local listener
                throw new IllegalArgumentException("consumes '" + namespace + "' server card "
                        + url + " gives a loopback remote, which only a loopback card may give");
            }
            List<String> versions = new ArrayList<>();
            remote.path("supportedProtocolVersions").forEach(version -> {
                if (version.isString()) {
                    versions.add(version.asString());
                }
            });
            boolean asks = !remote.path("headers").isEmpty()
                    || !remote.path("variables").isEmpty();
            return new Card(endpoint, List.copyOf(versions), asks);
        }
        throw new IllegalArgumentException("consumes '" + namespace + "' server card " + url
                + " lists no streamable-http remote");
    }
}
