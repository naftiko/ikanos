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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
/**
 * The standard request headers the engine sends, and which static values it can send (#1001),
 * decided without the engine (#1280). The engine's {@code RequestHeadersParityTest} checks the
 * values against its HTTP client.
 */
class RequestHeadersTest {

    @Test
    void elementsShouldCountQuotedCommaAsPartOfOneElement() {
        assertEquals(2, RequestHeaders.elements("\"a,b\", \"c\"",
                RequestHeaders.Syntax.LIST));
    }

    @Test
    void elementsShouldSkipEmptyElements() {
        assertEquals(2, RequestHeaders.elements("a, , b,",
                RequestHeaders.Syntax.LIST));
    }

    @Test
    void elementsShouldCountRepeatedElements() {
        assertEquals(2, RequestHeaders.elements("a, a",
                RequestHeaders.Syntax.LIST));
    }

    @Test
    void elementsShouldSplitOnSemicolonWhenSyntaxIsCookie() {
        assertEquals(2, RequestHeaders.elements("a=1; b=2",
                RequestHeaders.Syntax.COOKIE));
    }

    @Test
    void elementsShouldSkipDollarAttributesWhenSyntaxIsCookie() {
        assertEquals(1, RequestHeaders.elements("$Version=1; a=1; $Path=/",
                RequestHeaders.Syntax.COOKIE));
    }

    @Test
    void elementsShouldKeepEscapedQuoteInsideQuotedString() {
        assertEquals(2, RequestHeaders.elements("\"a\\\"b, c\", d",
                RequestHeaders.Syntax.LIST));
    }

    @Test
    void elementsShouldCloseQuotedStringAfterEscapedBackslash() {
        // "a\\" is a quoted string ending with one escaped backslash, then ", b" is a new element
        assertEquals(2, RequestHeaders.elements("\"a\\\\\", b",
                RequestHeaders.Syntax.LIST));
    }

    @Test
    void elementsShouldTreatCommentAsOneElementWhenSyntaxIsVia() {
        assertEquals(2, RequestHeaders.elements("1.1 proxy (x, y), 1.0 other",
                RequestHeaders.Syntax.VIA));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Accept|text/html, application/json;q=0.5",
        "Accept-Language|fr-CA, en;q=0.5",
        "Cache-Control|no-cache, max-age=0",
        "Cookie|a=1; b=2",
        "Content-Type|application/json; charset=utf-8",
        "If-Match|*",
        "If-None-Match|W/\"a\", \"b\"",
        "If-Modified-Since|Sun, 06 Nov 1994 08:49:37 GMT",
        "If-Range|\"v1\"",
        "Max-Forwards|10",
        "Range|bytes=0-99, 200-",
        "Via|1.1 proxy (x, y)",
        "Warning|110 - \"Response is stale\"",
        "User-Agent|anything at all",
        "X-Custom|not parsed"})
    void valueErrorShouldAcceptAValueTheEngineCanSend(String name, String value) {
        assertNull(RequestHeaders.valueError(name, value));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "If-Match|v1",
        "If-None-Match|\"a,b\"",
        "If-Modified-Since|yesterday",
        "Max-Forwards|secret-42",
        "Range|items=0-9",
        "Range|bytes=9-0",
        "Accept|text/html,, application/json",
        "Cookie|;a=1",
        "Warning|110 - \"a\", 111 - \"b\""})
    void valueErrorShouldRefuseAValueTheEngineCannotSend(String name, String value) {
        String error = RequestHeaders.valueError(name, value);

        assertNotNull(error);
        assertTrue(error.contains(name), error);
        assertFalse(error.contains(value), "the reason never carries the value: " + error);
    }

    @Test
    void notSendableReasonShouldNameWhatSetsTheHeader() {
        assertEquals("is set by the HTTP connector",
                RequestHeaders.notSendableReason("content-length"));
        assertNull(RequestHeaders.notSendableReason("X-Trace"));
    }

    @Test
    void describesEncodedBodyShouldMatchTheBodyTheEngineEncodes() {
        java.util.Map<String, Object> multipart = java.util.Map.of("type", "multipartForm");
        java.util.Map<String, Object> form = java.util.Map.of("type", "formUrlEncoded");

        assertTrue(RequestHeaders.describesEncodedBody(multipart,
                RequestHeaders.mediaTypeName("multipart/form-data; boundary=b")));
        assertTrue(RequestHeaders.describesEncodedBody(form,
                RequestHeaders.mediaTypeName("application/x-www-form-urlencoded")));
        assertFalse(RequestHeaders.describesEncodedBody(form,
                RequestHeaders.mediaTypeName("application/json")));
    }
}
