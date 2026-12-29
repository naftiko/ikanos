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

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.restlet.data.Reference;
import tools.jackson.databind.JsonNode;

import io.ikanos.spec.exposes.rest.RestResponseSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.validation.DeclaredResponseValidator;
import io.ikanos.validation.StepGuard;

/**
 * Selects the declared response of a REST operation from its successful result (#1546), and
 * reads the headers that response sets.
 *
 * <ol>
 * <li>The responses with {@code when} are tried in ascending status order: the first whose
 * guard holds wins.</li>
 * <li>Otherwise the one {@code 2xx} or {@code 3xx} response without {@code when}, the default,
 * applies when its status is concrete.</li>
 * <li>Otherwise none applies, and the operation answers its status as before.</li>
 * </ol>
 *
 * <p>An operation none of whose responses has {@code when}, a body or headers never selects:
 * {@link #applies} is {@code false} and its answer is unchanged.</p>
 */
final class ResponseSelection {

    /** The name under which a guard reads the operation's output. */
    static final String OUTPUT = "output";

    /** A selected response and its status. */
    record Selected(int status, String code, RestResponseSpec response) {
    }

    private ResponseSelection() {
    }

    /** @return whether the operation selects its answer from its declared responses */
    static boolean applies(RestServerOperationSpec operation) {
        return operation != null && DeclaredResponseValidator.selectsAnswer(operation);
    }

    /**
     * Select the response that answers.
     *
     * @param variables what each {@code when} reads, {@link #OUTPUT} included
     * @param evaluationLimit the most sub-expressions one guard evaluates
     * @return the selected response, or {@code null} when none applies
     * @throws IllegalArgumentException when a {@code when} cannot be evaluated
     */
    static Selected select(RestServerOperationSpec operation, Map<String, Object> variables,
            long evaluationLimit) {
        List<Selected> guarded = new ArrayList<>();
        Selected fallback = null;
        for (Map.Entry<String, RestResponseSpec> entry : operation.getResponses().entrySet()) {
            RestResponseSpec response = entry.getValue();
            String code = entry.getKey();
            if (response == null || !isConcrete(code)) {
                continue;
            }
            Selected candidate = new Selected(Integer.parseInt(code), code, response);
            if (response.getWhen() != null) {
                guarded.add(candidate);
            } else if (candidate.status() < 400 && fallback == null) {
                fallback = candidate;
            }
        }
        guarded.sort(Comparator.comparingInt(Selected::status));
        for (Selected candidate : guarded) {
            if (StepGuard.holdsAs("The 'when' of response '" + candidate.code() + "'",
                    candidate.response().getWhen(), variables, evaluationLimit)) {
                return candidate;
            }
        }
        return fallback;
    }

    /** A status the engine can answer: three digits from 200 to 599. */
    private static boolean isConcrete(String code) {
        return code != null && code.matches("[2-5][0-9]{2}");
    }

    /**
     * The scalar a header reads from a JSON value: a string or a number as is, a list of one
     * scalar as that scalar; {@code null} for anything else.
     */
    static Object scalar(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isArray() && value.size() == 1) {
            return scalar(value.get(0));
        }
        if (value.isNumber()) {
            return value.numberValue();
        }
        if (value.isString()) {
            return value.asString();
        }
        return null;
    }

    /**
     * The date to send as {@code Retry-After}: a number of seconds from now, or the HTTP date
     * the value names. Restlet writes it as an HTTP date.
     *
     * @return the date, or {@code null} when the value is neither
     */
    static Date retryAfter(Object value, long nowMillis) {
        Long seconds = DeclaredResponseValidator.retryAfterSeconds(value);
        if (seconds != null) {
            return new Date(nowMillis + seconds * 1000L);
        }
        Instant date = DeclaredResponseValidator.retryAfterDate(value);
        return date != null ? Date.from(date) : null;
    }

    /**
     * The {@code Location} to send for a value, or {@code null} to send none. A relative
     * reference is sent as it is. An absolute URL on the origin the request reached (same
     * scheme, host and port) is sent as its path and query, so the answer never names a host.
     * Anything else, such as a URL on another host, a scheme-relative reference or a value with
     * spaces, control characters or a backslash, is not sent
     * ({@link DeclaredResponseValidator#locationError}).
     *
     * @param value the value, a string
     * @param requestRef the reference of the request, or {@code null} when unknown
     */
    static String location(Object value, Reference requestRef) {
        if (!(value instanceof String text)) {
            return null;
        }
        String candidate = text;
        if (DeclaredResponseValidator.locationError(candidate) != null) {
            candidate = sameOriginPath(text, requestRef);
            if (candidate == null) {
                return null;
            }
        }
        return DeclaredResponseValidator.locationError(candidate) == null ? candidate : null;
    }

    /**
     * @return the path and query of an absolute {@code http} or {@code https} URL on the
     *         request's origin, or {@code null} for any other value
     */
    private static String sameOriginPath(String text, Reference requestRef) {
        if (requestRef == null || requestRef.getScheme() == null
                || requestRef.getHostDomain() == null) {
            return null;
        }
        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null || uri.getRawUserInfo() != null
                || !scheme.equalsIgnoreCase(requestRef.getScheme())) {
            return null;
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        if (!lower.equals("http") && !lower.equals("https")) {
            return null;
        }
        if (!uri.getHost().equalsIgnoreCase(requestRef.getHostDomain())
                || port(uri.getPort(), lower) != port(requestRef.getHostPort(), lower)) {
            return null;
        }
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/"
                : uri.getRawPath();
        return uri.getRawQuery() != null ? path + "?" + uri.getRawQuery() : path;
    }

    private static int port(int port, String scheme) {
        if (port > 0) {
            return port;
        }
        return scheme.equals("https") ? 443 : 80;
    }
}
