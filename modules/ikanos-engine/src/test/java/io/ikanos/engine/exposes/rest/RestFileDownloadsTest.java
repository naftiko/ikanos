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

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Encoding;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;
import io.ikanos.engine.exposes.mcp.files.OriginAllowlist;
import io.ikanos.spec.exposes.rest.RestOperationDownloadSpec;

/**
 * {@link RestFileDownloads#apply} on an output it cannot read (#1206): a content-encoded body is
 * returned as it is without an allowlist, and refused with one, since its URL cannot be checked.
 */
class RestFileDownloadsTest {

    private static final OriginAllowlist ALLOWED = OriginAllowlist.of("REST namespace 'test'",
            List.of("https://bucket.example.org"));

    @Test
    void contentEncodedOutputShouldBeReturnedAsItIsWithoutAnAllowlist() {
        Response response = encodedAnswer();
        Representation entity = response.getEntity();

        RestFileDownloads.Outcome outcome = RestFileDownloads.apply(download(), "GET /exports",
                response, null, true);

        assertThat(outcome).isEqualTo(RestFileDownloads.Outcome.AS_IS);
        assertThat(response.getEntity()).isSameAs(entity);
        assertThat(response.getStatus()).isEqualTo(Status.SUCCESS_OK);
    }

    @Test
    void contentEncodedOutputShouldBeRefusedWithAnAllowlistAndReleased() {
        Response response = encodedAnswer();
        Representation entity = response.getEntity();

        RestFileDownloads.Outcome outcome = RestFileDownloads.apply(download(), "GET /exports",
                response, ALLOWED, true);

        assertThat(outcome).isEqualTo(RestFileDownloads.Outcome.REFUSED);
        assertThat(entity.isAvailable())
                .as("A refused body is released, so its connection goes back to the pool")
                .isFalse();
    }

    @Test
    void contentEncodedOutputShouldBeRefusedWithAnAllowlistInARound() {
        RestFileDownloads.Outcome outcome = RestFileDownloads.apply(download(), "GET /exports",
                encodedAnswer(), ALLOWED, false);

        assertThat(outcome).isEqualTo(RestFileDownloads.Outcome.REFUSED);
    }

    private static RestOperationDownloadSpec download() {
        RestOperationDownloadSpec download = new RestOperationDownloadSpec();
        download.setUrl("url");
        return download;
    }

    /** A JSON answer whose bytes are still encoded, as an upstream's unsolicited encoding. */
    private static Response encodedAnswer() {
        Response response = new Response(new Request());
        response.setStatus(Status.SUCCESS_OK);
        Representation entity = new ByteArrayRepresentation(new byte[] {0x1B, 0x2A, 0x00},
                MediaType.APPLICATION_JSON);
        entity.getEncodings().add(Encoding.valueOf("br"));
        response.setEntity(entity);
        return response;
    }
}
