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
package io.ikanos.engine.exposes.rest;

import java.io.IOException;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Response;
import org.restlet.data.Encoding;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.exposes.mcp.files.McpFileDownloads;
import io.ikanos.engine.exposes.mcp.files.OriginAllowlist;
import io.ikanos.spec.exposes.rest.RestOperationDownloadSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Pass-through downloads of a REST operation that declares {@code download} (#1206): its mapped
 * output names a file the consumed API already serves, such as a presigned storage URL, and the
 * operation answers {@code 303 See Other} to it, so the bytes never pass through Ikanos.
 *
 * <p>The REST counterpart of {@link McpFileDownloads#passThrough}, with the same checks: an
 * absolute {@code https} URL without user info, on an origin of {@code files.allowedOrigins} when
 * the adapter declares it. An output that does not describe a file is returned as it is; a URL
 * outside the allowlist is refused, since the output would hand it over all the same.</p>
 */
final class RestFileDownloads {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** What to do with an answer of an operation that declares {@code download}. */
    enum Outcome {
        /** Send the answer as it is. */
        AS_IS,
        /** The answer is now a {@code 303} to the file. */
        REDIRECTED,
        /**
         * The URL is outside {@code files.allowedOrigins}, or cannot be read to be checked against
         * it (a content-encoded output): send neither it nor the output.
         */
        REFUSED
    }

    private RestFileDownloads() {}

    /**
     * Turns a successful JSON answer of {@code operation} into a redirect to the file its
     * {@code download} property names, when it names a usable one. A body read to decide is put
     * back, so an answer sent as it is keeps it.
     *
     * @param where how warnings name the operation, such as {@code GET /exports}
     * @param allowedOrigins where the URL may point, or {@code null} for any {@code https} origin
     * @param redirect whether a usable URL becomes a redirect: {@code false} in a round of input
     *        requests, whose journal keeps only a status and a body, where the answer is sent as
     *        it is unless {@code allowedOrigins} refuses its URL
     */
    static Outcome apply(RestOperationDownloadSpec download, String where, Response response,
            OriginAllowlist allowedOrigins, boolean redirect) {
        if (download == null || response.getStatus() == null
                || !response.getStatus().isSuccess()) {
            return Outcome.AS_IS;
        }
        Representation entity = response.getEntity();
        if (entity == null || !entity.isAvailable() || !isJson(entity.getMediaType())) {
            return Outcome.AS_IS;
        }
        if (entity.getEncodings().stream().anyMatch(e -> !Encoding.IDENTITY.equals(e))) {
            if (allowedOrigins != null) {
                // Its URL cannot be read, so it cannot be checked: fail closed
                Context.getCurrentLogger().log(Level.WARNING, "REST operation '" + where
                        + "' returned a content-encoded output, whose download URL cannot be"
                        + " checked against files.allowedOrigins: refusing it");
                // Nothing will read it, and the refusal replaces it: release it, so the client
                // connection goes back to its pool
                entity.release();
                return Outcome.REFUSED;
            }
            warn(where, "it is content-encoded");
            return Outcome.AS_IS;
        }
        String text;
        try {
            text = entity.getText();
        } catch (IOException e) {
            warn(where, "it cannot be read");
            return Outcome.AS_IS;
        }
        if (!(entity instanceof StringRepresentation)) {
            response.setEntity(copyOf(entity, text));
        }
        JsonNode output;
        try {
            output = text != null ? JSON.readTree(text) : null;
        } catch (JacksonException e) {
            warn(where, "it is not JSON");
            return Outcome.AS_IS;
        }
        if (output == null || !output.isObject()) {
            warn(where, "it is not a JSON object");
            return Outcome.AS_IS;
        }
        JsonNode value = output.get(download.getUrl());
        String url = value != null && value.isString() && !value.asString().isBlank()
                ? value.asString() : null;
        if (url != null && allowedOrigins != null && !allowedOrigins.allows(url)) {
            Context.getCurrentLogger().log(Level.WARNING, "REST operation '" + where
                    + "' returned a download URL outside files.allowedOrigins: refusing it");
            return Outcome.REFUSED;
        }
        if (!redirect) {
            return Outcome.AS_IS;
        }
        if (url == null || !McpFileDownloads.isHttps(url)) {
            warn(where, "property '" + download.getUrl() + "' is not an absolute https URL");
            return Outcome.AS_IS;
        }
        response.setStatus(Status.REDIRECTION_SEE_OTHER);
        response.setLocationRef(ForwardResponseHeaders.verbatim(url));
        response.setEntity(null);
        return Outcome.REDIRECTED;
    }

    /** Whether {@code type} is JSON: {@code application/json} or a {@code +json} type. */
    static boolean isJson(MediaType type) {
        if (type == null) {
            return false;
        }
        String name = type.getName();
        return MediaType.APPLICATION_JSON.equals(type, true) || name.endsWith("+json");
    }

    /** The answer's body, read once, as a body that can be sent with its metadata. */
    private static Representation copyOf(Representation entity, String text) {
        StringRepresentation copy = new StringRepresentation(text, entity.getMediaType());
        copy.setCharacterSet(entity.getCharacterSet());
        copy.setTag(entity.getTag());
        copy.setLanguages(entity.getLanguages());
        copy.setLocationRef(entity.getLocationRef());
        copy.setModificationDate(entity.getModificationDate());
        return copy;
    }

    private static void warn(String where, String reason) {
        Context.getCurrentLogger().log(Level.WARNING, "REST operation '" + where
                + "' declares download, but its output does not describe a file (" + reason
                + "): returning it as it is");
    }
}
