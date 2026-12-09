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
package io.ikanos.validation;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The standard request headers the engine sends through its HTTP client, and which values it can
 * send (#1001). The engine refuses at load a consumed {@code in: header} input it could never
 * send, and these rules let a tool refuse the same inputs without the engine.
 *
 * <p>A value is checked by the engine's own HTTP client when the engine is on the class path
 * ({@link HeaderValues}), so the engine and {@code ikanos validate} refuse exactly what that
 * client cannot send. Without the engine, it is checked with the grammar of RFC 9110 (RFC 9111
 * for {@code Cache-Control}, RFC 6265 for {@code Cookie}), stricter where the client is: the
 * engine's tests check, on generated values, that every value this grammar accepts is one the
 * client can send. A header whose value the engine sends whatever it is, such as
 * {@code User-Agent}, accepts any value.</p>
 */
public final class RequestHeaders {

    /** How the elements of a list-valued header are separated, for {@link #elements}. */
    public enum Syntax {
        /** Comma-separated, with quoted strings. */
        LIST(','),
        /** Comma-separated, with quoted strings and {@code (…)} comments ({@code Via}). */
        VIA(','),
        /** Semicolon-separated, where {@code $}-prefixed attributes are not cookies. */
        COOKIE(';');

        private final char separator;

        Syntax(char separator) {
            this.separator = separator;
        }

        /** @return the character between two elements */
        public char separator() {
            return separator;
        }
    }

    /**
     * Standard headers the engine sets through a typed property of its HTTP client rather than as
     * a raw header, so their value is parsed, and may be refused.
     */
    private static final Set<String> SET_THROUGH_PROPERTY =
            new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    /** Standard headers whose value is a list, so that repeated lines can be joined. */
    private static final Set<String> LIST_HEADERS = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    /** Standard headers that are never sent from a request property, with the reason. */
    private static final Map<String, String> NOT_SENDABLE =
            new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    /** Standard headers that describe the request body. */
    private static final Set<String> ENTITY_HEADERS = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    /** Preconditions that guard a write: dropping one would turn it into an unconditional one. */
    private static final Set<String> CONDITIONAL_HEADERS =
            new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    /** {@code tchar} of RFC 9110 §5.6.2. */
    private static final String TCHAR = "!#$%&'*+.^_`|~0-9A-Za-z-";

    private static final String TOKEN = "[" + TCHAR + "]+";

    /**
     * A quoted string, RFC 9110 §5.6.4, not empty and without a comma, which the engine's client
     * refuses in a parameter.
     */
    private static final String QUOTED =
            "\"(?:[ \\x21\\x23-\\x2B\\x2D-\\x5B\\x5D-\\x7E]|\\\\[ \\x21-\\x2B\\x2D-\\x7E])+\"";

    /** Spaces, without the tab RFC 9110 also allows, which the engine's client refuses. */
    private static final String OWS = " *";

    /** A parameter, RFC 9110 §5.6.6. */
    private static final String PARAMETER = TOKEN + "=(?:" + TOKEN + "|" + QUOTED + ")";

    /** A weight, RFC 9110 §12.4.2. */
    private static final String WEIGHT = ";" + OWS + "[qQ]=(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)";

    private static final Pattern TOKEN_PATTERN = Pattern.compile(TOKEN);

    /** A media type, with no space before a {@code ;}, which the engine's client refuses. */
    private static final Pattern MEDIA_TYPE = Pattern.compile(
            TOKEN + "/" + TOKEN + "(?:;" + " *" + PARAMETER + ")*");

    private static final Pattern MEDIA_RANGE = Pattern.compile("(?:\\*/\\*|" + TOKEN + "/\\*|"
            + TOKEN + "/" + TOKEN + ")(?:;" + OWS + "(?![qQ]=)" + PARAMETER + ")*(?:"
            + WEIGHT + ")?");

    private static final Pattern CHARSET = Pattern.compile("(?:\\*|" + TOKEN + ")(?:" + WEIGHT
            + ")?");

    private static final Pattern LANGUAGE_RANGE = Pattern.compile(
            "(?:\\*|[A-Za-z]{1,8}(?:-[A-Za-z0-9]{1,8})*)(?:" + WEIGHT + ")?");

    private static final Pattern CACHE_DIRECTIVE =
            Pattern.compile(TOKEN + "(?:=(?:" + TOKEN + "|" + QUOTED + "))?");

    /** An entity tag, RFC 9110 §8.8.3, without a comma, which the engine's client splits on. */
    private static final Pattern ENTITY_TAG =
            Pattern.compile("(?:W/)?\"[\\x21\\x23-\\x2B\\x2D-\\x7E\\x80-\\xFF]*\"");

    private static final Pattern STRONG_ENTITY_TAG =
            Pattern.compile("\"[\\x21\\x23-\\x2B\\x2D-\\x7E\\x80-\\xFF]*\"");

    /** IMF-fixdate, RFC 9110 §5.6.7: the only date form the engine's client reads. */
    private static final Pattern HTTP_DATE = Pattern.compile("(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun), "
            + "(?:0[1-9]|[12][0-9]|3[01]) (?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) "
            + "[0-9]{4} (?:[01][0-9]|2[0-3]):[0-5][0-9]:(?:[0-5][0-9]|60) GMT");

    /** A cookie pair, RFC 6265 §4.2.1. */
    private static final Pattern COOKIE_PAIR = Pattern.compile(TOKEN + "=(?:"
            + "[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*"
            + "|\"[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*\")");

    /** A byte range, RFC 9110 §14.1.2. */
    private static final Pattern RANGE_SPEC =
            Pattern.compile(OWS + "(?:([0-9]{1,18})-([0-9]{0,18})|-([0-9]{1,18}))" + OWS);

    /** A {@code Via} element, RFC 9110 §7.6.3, with an optional comment. */
    private static final Pattern VIA = Pattern.compile("(?:" + TOKEN + "/)?" + TOKEN + "[ \\t]+"
            + "[\\x21-\\x27\\x2A-\\x2B\\x2D-\\x7E]+(?:[ \\t]+\\((?:[\\t \\x21-\\x27\\x2A-\\x5B"
            + "\\x5D-\\x7E]|\\\\[\\t \\x21-\\x7E])*\\))?");

    /** A {@code Warning} element, RFC 7234 §5.5. */
    private static final Pattern WARNING = Pattern.compile("[0-9]{3} "
            + "[\\x21-\\x2B\\x2D-\\x7E]+ " + QUOTED + "(?: \"" + HTTP_DATE.pattern() + "\")?");

    static {
        SET_THROUGH_PROPERTY.addAll(Set.of("Accept", "Accept-Charset", "Accept-Language",
                "Access-Control-Request-Headers", "Access-Control-Request-Method",
                "Authorization", "Cache-Control", "Cookie", "Content-Type", "From", "If-Match",
                "If-None-Match", "If-Modified-Since", "If-Unmodified-Since", "If-Range",
                "Max-Forwards", "Range", "Referer", "User-Agent", "Via", "Warning"));

        LIST_HEADERS.addAll(Set.of("Accept", "Accept-Charset", "Accept-Language",
                "Access-Control-Request-Headers", "Cache-Control", "Cookie", "If-Match",
                "If-None-Match", "Via", "Warning"));

        String connector = "is set by the HTTP connector";
        for (String name : new String[] {"Content-Length", "Host"}) {
            NOT_SENDABLE.put(name, connector);
        }
        String restlet = "is set by Restlet itself";
        for (String name : new String[] {"Date", "Expect"}) {
            NOT_SENDABLE.put(name, restlet);
        }
        String hopByHop = "is a hop-by-hop header (RFC 9110 §7.6.1), which applies to a "
                + "single connection";
        for (String name : new String[] {"Connection", "Keep-Alive", "Proxy-Connection", "TE",
                "Trailer", "Transfer-Encoding", "Upgrade"}) {
            NOT_SENDABLE.put(name, hopByHop);
        }
        // The HTTP client advertises gzip itself and decodes the response before the engine
        // sees it, so a copied value would be sent twice and never reach the caller as asked
        NOT_SENDABLE.put("Accept-Encoding",
                "is set by the HTTP connector, which decodes compressed responses itself");
        NOT_SENDABLE.put("Proxy-Authorization",
                "is meant for the proxy that receives it, not for the upstream");
        String response = "is a response header";
        for (String name : new String[] {"Accept-Patch", "Accept-Ranges",
                "Access-Control-Allow-Credentials", "Access-Control-Allow-Headers",
                "Access-Control-Allow-Methods", "Access-Control-Allow-Origin",
                "Access-Control-Expose-Headers", "Access-Control-Max-Age", "Age", "Allow",
                "Authentication-Info", "ETag", "Expires", "Last-Modified", "Location",
                "Proxy-Authenticate", "Retry-After", "Server", "Set-Cookie", "Vary",
                "WWW-Authenticate"}) {
            NOT_SENDABLE.put(name, response);
        }

        ENTITY_HEADERS.addAll(Set.of("Content-Disposition", "Content-Encoding",
                "Content-Language", "Content-Location", "Content-MD5", "Content-Range",
                "Content-Type"));

        CONDITIONAL_HEADERS.addAll(
                Set.of("If-Match", "If-None-Match", "If-Unmodified-Since", "If-Range"));
    }

    /** The engine's check, looked up on first use: {@code null} without the engine. */
    private static final class Provided {
        static final HeaderValues CHECK = java.util.ServiceLoader
                .load(HeaderValues.class, RequestHeaders.class.getClassLoader()).findFirst()
                .orElse(null);
    }

    private RequestHeaders() {
    }

    /**
     * @return {@code true} when {@code name} is sent through a typed property of the engine's
     *         HTTP client rather than as a raw header
     */
    public static boolean isSetThroughProperty(String name) {
        return name != null && SET_THROUGH_PROPERTY.contains(name);
    }

    /** @return {@code true} when the value of {@code name} is a list */
    public static boolean isListValued(String name) {
        return name != null && LIST_HEADERS.contains(name);
    }

    /** @return {@code true} when {@code name} describes the request body */
    public static boolean isEntityHeader(String name) {
        return name != null && ENTITY_HEADERS.contains(name);
    }

    /** @return {@code true} when {@code name} is a precondition that guards a write */
    public static boolean isConditional(String name) {
        return name != null && CONDITIONAL_HEADERS.contains(name);
    }

    /**
     * @return why the engine can never send {@code name}, or {@code null} when it can
     */
    public static String notSendableReason(String name) {
        return name == null ? null : NOT_SENDABLE.get(name);
    }

    /**
     * Checks a static value of a header the engine sets through a typed property.
     *
     * @param name the header name, in any letter case
     * @param value the value, as written
     * @return {@code null} when the engine can send the value, else the reason, which names the
     *         header and never the value, as the engine reports it
     */
    public static String valueError(String name, String value) {
        if (!isSetThroughProperty(name) || value == null) {
            return null;
        }
        HeaderValues provided = Provided.CHECK;
        return provided != null ? provided.valueError(name, value) : strictValueError(name, value);
    }

    /**
     * The grammar applied without the engine: it accepts only values the engine's HTTP client can
     * send, and may refuse a few odd ones that client accepts.
     *
     * @see #valueError
     */
    public static String strictValueError(String name, String value) {
        if (!isSetThroughProperty(name) || value == null || isValid(name, value)) {
            return null;
        }
        return "Invalid value for the " + name + " header";
    }

    private static boolean isValid(String name, String value) {
        // Control characters, and what is not ASCII, are refused by the engine's client
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c > 0x7E) {
                return false;
            }
        }
        String header = name.toLowerCase(java.util.Locale.ROOT);
        String trimmed = value.trim();
        return switch (header) {
            case "accept" -> everyElement(value, Syntax.LIST, MEDIA_RANGE);
            case "accept-charset" -> everyElement(value, Syntax.LIST, CHARSET);
            case "accept-language" -> everyElement(value, Syntax.LIST, LANGUAGE_RANGE);
            case "access-control-request-headers" ->
                everyElement(value, Syntax.LIST, TOKEN_PATTERN);
            case "cache-control" -> everyElement(value, Syntax.LIST, CACHE_DIRECTIVE);
            case "cookie" -> cookies(value);
            case "content-type" -> MEDIA_TYPE.matcher(trimmed).matches();
            case "if-match", "if-none-match" -> "*".equals(trimmed)
                    || everyElement(value, Syntax.LIST, ENTITY_TAG);
            case "if-modified-since", "if-unmodified-since" ->
                HTTP_DATE.matcher(trimmed).matches();
            case "if-range" -> STRONG_ENTITY_TAG.matcher(trimmed).matches()
                    || HTTP_DATE.matcher(trimmed).matches();
            case "max-forwards" -> trimmed.matches("[0-9]{1,9}");
            case "range" -> ranges(trimmed);
            case "via" -> everyElement(value, Syntax.VIA, VIA);
            // The engine's client reads one warning only
            case "warning" -> everyElement(value, Syntax.LIST, WARNING)
                    && elements(value, Syntax.LIST) == 1;
            // The engine sends any value of these as written
            default -> true;
        };
    }

    /**
     * @return {@code true} when {@code value} has at least one element, and each element matches
     *         {@code element}. Stricter than RFC 9110 §5.6.1 where the engine's HTTP client is:
     *         no empty element, no tab, and no space before a separator
     */
    private static boolean everyElement(String value, Syntax syntax, Pattern element) {
        java.util.List<String> parts = strictElements(value, syntax);
        if (parts == null || parts.isEmpty()) {
            return false;
        }
        for (String part : parts) {
            if (!element.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return the elements of {@code value} without the spaces that follow a separator, or
     *         {@code null} when one is empty, ends with a space or holds a tab
     */
    private static java.util.List<String> strictElements(String value, Syntax syntax) {
        if (value.indexOf('\t') >= 0) {
            return null;
        }
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (String raw : rawElements(value, syntax)) {
            String element = raw.replaceFirst("^ +", "");
            if (element.isEmpty() || element.endsWith(" ")) {
                return null;
            }
            parts.add(element);
        }
        return parts;
    }

    private static boolean cookies(String value) {
        java.util.List<String> parts = strictElements(value, Syntax.COOKIE);
        if (parts == null) {
            return false;
        }
        int cookies = 0;
        for (String part : parts) {
            if (part.startsWith("$")) {
                continue;
            }
            if (!COOKIE_PAIR.matcher(part).matches()) {
                return false;
            }
            cookies++;
        }
        return cookies > 0;
    }

    private static boolean ranges(String value) {
        // Range unit names are case-insensitive (RFC 9110 §14.1)
        if (!value.regionMatches(true, 0, "bytes=", 0, "bytes=".length())) {
            return false;
        }
        int count = 0;
        for (String element : value.substring("bytes=".length()).split(",", -1)) {
            if (element.isBlank()) {
                continue;
            }
            java.util.regex.Matcher spec = RANGE_SPEC.matcher(element);
            if (!spec.matches()) {
                return false;
            }
            if (spec.group(1) != null && !spec.group(2).isEmpty()
                    && Long.parseLong(spec.group(2)) < Long.parseLong(spec.group(1))) {
                return false;
            }
            count++;
        }
        return count > 0;
    }

    /** The non-empty elements of {@code value}, trimmed, as {@link #elements} counts them. */
    private static java.util.List<String> split(String value, Syntax syntax) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (String raw : rawElements(value, syntax)) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !(syntax == Syntax.COOKIE && trimmed.startsWith("$"))) {
                parts.add(trimmed);
            }
        }
        return parts;
    }

    /** Every element of {@code value}, as written, empty ones included. */
    private static java.util.List<String> rawElements(String value, Syntax syntax) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        int comment = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((quoted || comment > 0) && c == '\\' && i + 1 < value.length()) {
                current.append(c).append(value.charAt(++i));
                continue;
            }
            if (c == '"' && comment == 0) {
                quoted = !quoted;
            } else if (!quoted && syntax == Syntax.VIA && c == '(') {
                comment++;
            } else if (!quoted && comment > 0 && c == ')') {
                comment--;
            }
            if (c == syntax.separator() && !quoted && comment == 0) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    /**
     * @return the number of non-empty elements of {@code value}, split on the separator of
     *         {@code syntax} outside quoted strings (with {@code \} escapes) and, for
     *         {@link Syntax#VIA}, outside {@code (…)} comments. RFC 9110 §5.6.1 allows empty
     *         elements. For {@link Syntax#COOKIE}, a {@code $}-prefixed attribute is not counted
     */
    public static int elements(String value, Syntax syntax) {
        return split(value, syntax).size();
    }

    /**
     * @return the main type and subtype of a {@code Content-Type} value, such as
     *         {@code multipart/form-data}, or {@code null} when it is not a media type
     */
    public static String mediaTypeName(String value) {
        HeaderValues provided = Provided.CHECK;
        return provided != null ? provided.mediaTypeName(value) : strictMediaTypeName(value);
    }

    /** {@link #mediaTypeName} without the engine. */
    public static String strictMediaTypeName(String value) {
        if (value == null || !isValid("Content-Type", value)) {
            return null;
        }
        String type = value.trim();
        int semicolon = type.indexOf(';');
        return (semicolon < 0 ? type : type.substring(0, semicolon)).trim();
    }

    /**
     * @param body an operation's {@code body}, may be null
     * @return {@code true} when the engine encodes the body itself ({@code multipartForm},
     *         {@code formUrlEncoded}) and sets its media type
     */
    public static boolean encodesBody(Object body) {
        if (!(body instanceof Map<?, ?> bodyMap)) {
            return false;
        }
        String type = String.valueOf(bodyMap.get("type"));
        return "multipartForm".equalsIgnoreCase(type) || "formUrlEncoded".equalsIgnoreCase(type);
    }

    /**
     * @param body an operation's {@code body}, may be null
     * @param mediaType the main type and subtype of a {@code Content-Type}, from
     *        {@link #mediaTypeName}, may be null
     * @return {@code true} when {@code mediaType} describes the body the engine encodes: any
     *         {@code multipart} type for {@code multipartForm},
     *         {@code application/x-www-form-urlencoded} for {@code formUrlEncoded}
     */
    public static boolean describesEncodedBody(Object body, String mediaType) {
        if (!(body instanceof Map<?, ?> bodyMap) || mediaType == null) {
            return false;
        }
        String type = String.valueOf(bodyMap.get("type"));
        int slash = mediaType.indexOf('/');
        String mainType = slash < 0 ? mediaType : mediaType.substring(0, slash);
        if ("multipartForm".equalsIgnoreCase(type)) {
            return "multipart".equalsIgnoreCase(mainType);
        }
        return "formUrlEncoded".equalsIgnoreCase(type)
                && "application/x-www-form-urlencoded".equals(mediaType);
    }
}
