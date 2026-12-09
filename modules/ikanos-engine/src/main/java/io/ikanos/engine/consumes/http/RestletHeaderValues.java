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

import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.engine.header.ContentType;
import io.ikanos.validation.HeaderValues;

/**
 * Checks static header values with the engine's own HTTP client (#1001), for the load-time checks
 * of {@code ikanos-validation} (#1280): the engine and {@code ikanos validate} refuse exactly the
 * values {@link StandardRequestHeaders#set} cannot send. Found with
 * {@link java.util.ServiceLoader}.
 */
public final class RestletHeaderValues implements HeaderValues {

    @Override
    public String valueError(String name, String value) {
        if (!StandardRequestHeaders.isSetThroughProperty(name)) {
            return null;
        }
        try {
            StandardRequestHeaders.set(new Request(Method.GET, "http://localhost/"), name, value);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    @Override
    public String mediaTypeName(String value) {
        if (value == null) {
            return null;
        }
        try {
            MediaType mediaType = new ContentType(value.trim()).getMediaType();
            return mediaType == null ? null : mediaType.getMainType() + "/" + mediaType.getSubType();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
