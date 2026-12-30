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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.CharacterSet;
import org.restlet.data.MediaType;
import org.restlet.representation.ByteArrayRepresentation;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.consumes.DelimitedSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;

/**
 * The {@code delimited} and {@code charset} options of a consumed HTTP operation (#74), read
 * through the converter the {@code file} adapter shares.
 */
class HttpConsumedResultTextOptionsTest {

    private static HttpConsumedResult result(HttpClientOperationSpec op, byte[] body,
            CharacterSet upstreamCharset) {
        Response response = new Response(new Request());
        ByteArrayRepresentation entity = new ByteArrayRepresentation(body,
                MediaType.TEXT_CSV);
        entity.setCharacterSet(upstreamCharset);
        response.setEntity(entity);
        return new HttpConsumedResult(op, response);
    }

    private static HttpClientOperationSpec csvOperation() {
        HttpClientOperationSpec op = new HttpClientOperationSpec();
        op.setName("read-products");
        op.setOutputRawFormat("csv");
        return op;
    }

    @Test
    void documentShouldDecodeTheBodyWithTheDeclaredCharsetOverTheUpstreamOne() throws Exception {
        HttpClientOperationSpec op = csvOperation();
        op.setCharset("windows-1252");
        byte[] body = "sku,name\nA1,Cr\u00e8me br\u00fbl\u00e9e\n"
                .getBytes(java.nio.charset.Charset.forName("windows-1252"));

        JsonNode rows = result(op, body, CharacterSet.UTF_8).document();

        assertEquals("Cr\u00e8me br\u00fbl\u00e9e", rows.get(0).get("name").asString());
    }

    @Test
    void textShouldKeepTheUpstreamCharsetWhenNoneIsDeclared() throws Exception {
        byte[] body = "sku,name\nA1,\u00e9\n".getBytes(StandardCharsets.UTF_8);

        String text = result(csvOperation(), body, CharacterSet.UTF_8).text();

        assertTrue(text.endsWith("\u00e9\n"), text);
    }

    @Test
    void documentShouldReadTheDeclaredDelimitedDialect() throws Exception {
        HttpClientOperationSpec op = csvOperation();
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSeparator(";");
        dialect.setSkipLines(1);
        dialect.setNullValue("");
        op.setDelimited(dialect);
        byte[] body = "Export of 2026-12-22\nsku;price\nA1;\n".getBytes(StandardCharsets.UTF_8);

        JsonNode rows = result(op, body, CharacterSet.UTF_8).document();

        assertTrue(rows.get(0).get("price").isNull(), rows.toString());
    }

    @Test
    void adapterShouldRefuseAnUnknownCharsetWhenTheCapabilityLoads() {
        HttpClientOperationSpec op = csvOperation();
        op.setCharset("klingon-1");
        HttpClientResourceSpec resource = new HttpClientResourceSpec("/products", "products",
                null);
        resource.setOperations(java.util.Map.of("read-products", op));
        HttpClientSpec spec = new HttpClientSpec("catalog", "https://example.com", null);
        spec.setResources(java.util.Map.of("products", resource));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HttpClientAdapter.checkCharsets(spec));

        assertTrue(e.getMessage().contains("klingon-1"), e.getMessage());
    }
}
