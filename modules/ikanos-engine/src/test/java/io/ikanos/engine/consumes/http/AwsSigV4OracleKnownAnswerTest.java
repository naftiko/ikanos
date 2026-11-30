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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Header;
import org.restlet.data.Method;
import org.restlet.util.Series;

/**
 * Anchors {@link AwsSigV4Oracle} on signatures that AWS publishes (the S3 examples of the
 * Signature Version 4 documentation and the {@code get-vanilla} and
 * {@code get-vanilla-query-order-key-case} cases of the AWS SigV4 test suite), so that the oracle
 * is not only a copy of the algorithm it checks: if it drifted, these known answers would fail.
 */
class AwsSigV4OracleKnownAnswerTest {

    private static final String S3_SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";

    private static final String S3_HOST = "examplebucket.s3.amazonaws.com";

    private static final String SUITE_SECRET = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";

    private static final String SUITE_HOST = "example.amazonaws.com";

    private static String sign(
            String url,
            Map<String, String> extraHeaders,
            String host,
            String amzDate,
            boolean s3,
            String secret,
            String region,
            String service) {
        Request request = new Request(Method.GET, url);
        Series<Header> headers = new Series<>(Header.class);
        headers.add("Host", host);
        extraHeaders.forEach(headers::add);
        if (s3) {
            headers.add("x-amz-content-sha256", AwsSigV4Oracle.EMPTY_PAYLOAD_HASH);
        }
        headers.add("x-amz-date", amzDate);
        Map<String, String> canonicalHeaders = AwsSigV4Oracle.getCanonicalHeaders(headers);
        String canonicalRequest =
                AwsSigV4Oracle.getCanonicalRequest(
                        "GET",
                        request.getResourceRef(),
                        !s3,
                        canonicalHeaders,
                        String.join(";", canonicalHeaders.keySet()),
                        AwsSigV4Oracle.EMPTY_PAYLOAD_HASH);
        String date = amzDate.substring(0, 8);
        String stringToSign =
                AwsSigV4Oracle.getStringToSign(
                        amzDate, date + "/" + region + "/" + service + "/aws4_request", canonicalRequest);
        return AwsSigV4Oracle.getSignature(secret.toCharArray(), date, region, service, stringToSign);
    }

    @Test
    void s3GetObjectWithARange() {
        assertEquals(
                "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
                sign(
                        "http://" + S3_HOST + "/test.txt",
                        Map.of("Range", "bytes=0-9"),
                        S3_HOST,
                        "20130524T000000Z",
                        true,
                        S3_SECRET,
                        "us-east-1",
                        "s3"));
    }

    @Test
    void s3GetBucketLifecycle() {
        assertEquals(
                "fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543",
                sign(
                        "http://" + S3_HOST + "/?lifecycle",
                        Map.of(),
                        S3_HOST,
                        "20130524T000000Z",
                        true,
                        S3_SECRET,
                        "us-east-1",
                        "s3"));
    }

    @Test
    void s3ListObjects() {
        assertEquals(
                "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7",
                sign(
                        "http://" + S3_HOST + "/?max-keys=2&prefix=J",
                        Map.of(),
                        S3_HOST,
                        "20130524T000000Z",
                        true,
                        S3_SECRET,
                        "us-east-1",
                        "s3"));
    }

    @Test
    void suiteGetVanilla() {
        assertEquals(
                "5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31",
                sign(
                        "http://" + SUITE_HOST + "/",
                        Map.of(),
                        SUITE_HOST,
                        "20150830T123600Z",
                        false,
                        SUITE_SECRET,
                        "us-east-1",
                        "service"));
    }

    @Test
    void suiteGetVanillaQueryOrderKeyCase() {
        assertEquals(
                "b97d918cfa904a5beff61c982a1b6f458b799221646efd99d3219ec94cdf2500",
                sign(
                        "http://" + SUITE_HOST + "/?Param2=value2&Param1=value1",
                        Map.of(),
                        SUITE_HOST,
                        "20150830T123600Z",
                        false,
                        SUITE_SECRET,
                        "us-east-1",
                        "service"));
    }
}
