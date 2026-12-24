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
package io.ikanos.engine.exposes.mcp.codemode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Removes secrets from what a submitted flow returns: the values of the capability's bindings,
 * which hold its credentials, and text shaped like a token or a private key, whichever tool
 * echoed them. Applied to the mapped output of {@code run-flow} and to its error text.
 *
 * <p>The patterns are linear (no nested quantifier) and run on text already bounded by
 * {@code maxResultSize}.</p>
 */
public final class SecretScrubber {

    /** What a removed secret is replaced with. */
    public static final String REDACTED = "[redacted]";

    /** A binding value shorter than this is too common a string to be told from data. */
    static final int MIN_SECRET_LENGTH = 8;

    private static final List<Pattern> TOKEN_PATTERNS = List.of(
            // A JSON Web Token: three base64url parts, the first a JSON header
            Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*"),
            // An authorization header value
            Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"),
            // A PEM private key block
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?"
                    + "-----END [A-Z ]*PRIVATE KEY-----"),
            // Common API key prefixes: OpenAI and Anthropic, GitHub, AWS, Slack, Stripe, Google
            Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}"),
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}"),
            Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b"),
            Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
            Pattern.compile("\\b[rs]k_(live|test)_[A-Za-z0-9]{16,}"),
            Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}"));

    private final List<String> secrets;

    /**
     * @param secrets the values to remove wherever they appear; those shorter than
     *        {@link #MIN_SECRET_LENGTH} are ignored
     */
    public SecretScrubber(Collection<String> secrets) {
        Set<String> kept = new LinkedHashSet<>();
        for (String secret : secrets) {
            if (secret != null && secret.length() >= MIN_SECRET_LENGTH) {
                kept.add(secret);
            }
        }
        // The longest first, so a secret that contains another is removed whole
        List<String> sorted = new ArrayList<>(kept);
        sorted.sort(Comparator.comparingInt(String::length).reversed());
        this.secrets = List.copyOf(sorted);
    }

    /**
     * The scrubber of a capability: the string values of its resolved bindings.
     *
     * @param bindings the capability's bindings, may be null
     */
    public static SecretScrubber ofBindings(Map<String, Object> bindings) {
        List<String> values = new ArrayList<>();
        if (bindings != null) {
            for (Object value : bindings.values()) {
                if (value instanceof String text) {
                    values.add(text);
                }
            }
        }
        return new SecretScrubber(values);
    }

    /**
     * @param text the text to scrub, may be null
     * @return the text without secrets
     */
    public String scrub(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (String secret : secrets) {
            if (result.contains(secret)) {
                result = result.replace(secret, REDACTED);
            }
        }
        for (Pattern pattern : TOKEN_PATTERNS) {
            Matcher matcher = pattern.matcher(result);
            if (matcher.find()) {
                result = matcher.replaceAll(REDACTED);
            }
        }
        return result;
    }

    /**
     * Scrubs every string of a JSON tree, object keys included, in place where it can.
     *
     * @param node the tree, may be null
     * @return the scrubbed tree: {@code node} itself, or a new node for a string root
     */
    public JsonNode scrub(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isString()) {
            String scrubbed = scrub(node.asString());
            return scrubbed.equals(node.asString()) ? node : StringNode.valueOf(scrubbed);
        }
        if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, scrub(array.get(i)));
            }
        } else if (node instanceof ObjectNode object) {
            for (String key : new ArrayList<>(object.propertyNames())) {
                JsonNode value = scrub(object.get(key));
                String scrubbedKey = scrub(key);
                if (!scrubbedKey.equals(key)) {
                    object.remove(key);
                }
                object.set(scrubbedKey, value);
            }
        }
        return node;
    }
}
