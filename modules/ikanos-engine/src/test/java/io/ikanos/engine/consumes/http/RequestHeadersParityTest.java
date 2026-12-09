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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.restlet.Request;
import org.restlet.data.Method;
import io.ikanos.validation.RequestHeaders;

/**
 * Without the engine, {@link RequestHeaders} decides with its own grammar which static header
 * values a capability may declare (#1280). A value it accepts must be one the engine's HTTP
 * client can send: else a capability that passed a tool's validation would load, then fail every
 * call. Checked on values generated from each header's own pieces, so that most of them are
 * well-formed and the rest close to it, mixed with control characters, Unicode spaces and empty
 * or comma-holding quoted strings. With the engine, the client itself decides.
 */
class RequestHeadersParityTest {

    private static final int VALUES_PER_HEADER = 4_000;

    private static final String[] NOISE = {" ", "\t", ",", ";", "=", "\"", "\\", "/", "*", "(",
        ")", "-", ".", ":", "a", "Z", "0", "9", "q", "W/", "é", "\u0001", "{", "}", "@", "?",
        "\u000b", "\u000c", "\u001f", "\u007f", "\u2003", "\u3000", "\u2028", "\"\"", "=\"\"", "\"x,y\"", "\r", "\n"};

    /** The pieces each header's values are made of, well-formed ones first. */
    private static final Map<String, String[]> PIECES = Map.ofEntries(
            Map.entry("Accept", new String[] {"text/html", "application/json", "*/*", "text/*",
                ";q=0.5", "; q=1", ";q=0", ";level=1", ";charset=\"utf-8\"", ", ", ",", " "}),
            Map.entry("Accept-Charset", new String[] {"utf-8", "iso-8859-1", "*", ";q=0.7",
                ", ", ",", " "}),
            Map.entry("Accept-Language", new String[] {"fr", "fr-CA", "en-US", "*", "zh-Hant-TW",
                ";q=0.5", ", ", ",", " "}),
            Map.entry("Access-Control-Request-Headers", new String[] {"X-Trace", "Content-Type",
                "x_y", ", ", ",", " "}),
            Map.entry("Cache-Control", new String[] {"no-cache", "max-age=0", "private=\"x\"",
                "no-store", ", ", ",", " "}),
            Map.entry("Cookie", new String[] {"a=1", "session=abc", "b=\"q\"", "$Version=1",
                "; ", ";", "x=", " "}),
            Map.entry("Content-Type", new String[] {"text/plain", "application/json",
                ";charset=utf-8", "; boundary=\"b\"", "multipart/form-data", " "}),
            Map.entry("If-Match", new String[] {"\"v1\"", "W/\"v2\"", "*", "\"\"", ", ", ",",
                " "}),
            Map.entry("If-None-Match", new String[] {"\"v1\"", "W/\"v2\"", "*", ", ", ",", " "}),
            Map.entry("If-Modified-Since", new String[] {"Sun, 06 Nov 1994 08:49:37 GMT",
                "Tue, 29 Feb 2028 23:59:60 GMT", "Sun", ", ", "06 Nov 1994", " 08:49:37",
                " GMT", " "}),
            Map.entry("If-Unmodified-Since", new String[] {"Mon, 01 Jan 2024 00:00:00 GMT",
                " ", "GMT"}),
            Map.entry("If-Range", new String[] {"\"v1\"", "W/\"v1\"",
                "Sun, 06 Nov 1994 08:49:37 GMT", " "}),
            Map.entry("Max-Forwards", new String[] {"0", "7", "10", "+", "-", " ",
                "2147483647", "99999999999"}),
            Map.entry("Range", new String[] {"bytes=0-9", "bytes=", "Bytes=", "0-9", "-500", "100-", ", ",
                ",", " ", "9-0", "items="}),
            Map.entry("Via", new String[] {"1.1 proxy", "HTTP/1.1 gw:8080", " (comment)",
                " (a, b)", ", ", ",", " "}),
            Map.entry("Warning", new String[] {"110 anderson/1.3.37 \"Response is stale\"",
                "299 - \"x\"", " \"Sun, 06 Nov 1994 08:49:37 GMT\"", ", ", ",", " "}));

    static List<String> headers() {
        return new ArrayList<>(PIECES.keySet());
    }

    @ParameterizedTest
    @MethodSource("headers")
    void everyValueTheModuleAcceptsShouldBeSentByTheEngine(String header) {
        Random random = new Random(header.hashCode());
        String[] pieces = PIECES.get(header);
        int accepted = 0;
        List<String> unsent = new ArrayList<>();
        for (int i = 0; i < VALUES_PER_HEADER; i++) {
            StringBuilder value = new StringBuilder();
            int length = 1 + random.nextInt(5);
            for (int j = 0; j < length; j++) {
                value.append(random.nextInt(8) == 0 ? NOISE[random.nextInt(NOISE.length)]
                        : pieces[random.nextInt(pieces.length)]);
            }
            String candidate = value.toString();
            if (RequestHeaders.strictValueError(header, candidate) != null) {
                continue;
            }
            accepted++;
            try {
                StandardRequestHeaders.set(new Request(Method.GET, "http://localhost/"), header,
                        candidate);
            } catch (IllegalArgumentException e) {
                unsent.add(candidate);
            }
        }
        assertTrue(unsent.isEmpty(), header + ": accepted but not sent: " + unsent.stream()
                .distinct().limit(20).toList());
        assertTrue(accepted > VALUES_PER_HEADER / 50,
                header + ": too few accepted values to compare (" + accepted + ")");
    }

    @ParameterizedTest
    @MethodSource("headers")
    void theFirstPieceOfEachHeaderShouldBeAccepted(String header) {
        assertNull(RequestHeaders.strictValueError(header, PIECES.get(header)[0]));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Accept", "Accept-Charset",
        "Accept-Language", "Access-Control-Request-Headers", "Access-Control-Request-Method",
        "Authorization", "Cache-Control", "Cookie", "Content-Type", "From", "If-Match",
        "If-None-Match", "If-Modified-Since", "If-Unmodified-Since", "If-Range", "Max-Forwards",
        "Range", "Referer", "User-Agent", "Via", "Warning", "X-Trace", "Content-Length",
        "accept", "IF-MATCH"})
    void theModuleShouldParseTheHeadersTheEngineParses(String header) {
        org.junit.jupiter.api.Assertions.assertEquals(
                StandardRequestHeaders.isSetThroughProperty(header),
                RequestHeaders.isSetThroughProperty(header), header);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {"Cookie|a=1;",
        "Max-Forwards|+5", "Accept|text/html ;q=0.5", "If-Range|W/\"x\""})
    void withTheEngineTheClientShouldDecide(String header, String value) {
        // Refused by the grammar, sent by the client: the engine keeps loading them (#1280)
        org.junit.jupiter.api.Assertions.assertNotNull(
                RequestHeaders.strictValueError(header, value));
        assertNull(RequestHeaders.valueError(header, value));
    }

    @org.junit.jupiter.api.Test
    void withTheEngineAnUnsendableValueShouldBeRefused() {
        org.junit.jupiter.api.Assertions.assertEquals("Invalid value for the If-Match header",
                RequestHeaders.valueError("If-Match", "v1"));
    }
}
