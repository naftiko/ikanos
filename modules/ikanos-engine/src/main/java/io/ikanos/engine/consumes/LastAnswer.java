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
package io.ikanos.engine.consumes;

import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Status;

/**
 * The upstream's answer to the last request of a call sent through a Restlet client extension (MCP,
 * GraphQL), which words it in its failures without the headers: read by the retry (#384). Written on
 * the thread that sends the request, which may be a worker of the extension.
 */
public final class LastAnswer {

    /** Request attribute of the instance the answer to a request is recorded in. */
    private static final String ATTRIBUTE = "io.ikanos.consumed.last-answer";

    /** The answer of a request while it is in flight, as when its time runs out. */
    private static final RetryPolicy.Answer NONE = new RetryPolicy.Answer(
            Status.CONNECTOR_ERROR_COMMUNICATION.getCode(), null, null);

    private volatile RetryPolicy.Answer value;

    /** @return the answer, or {@code null} when nothing was sent */
    public RetryPolicy.Answer get() {
        return value;
    }

    /** Records here the answer to {@code request}. */
    public void attach(Request request) {
        request.getAttributes().put(ATTRIBUTE, this);
    }

    /**
     * What sends through {@code next} and records each answer where its request says.
     *
     * @param other where the answer to a request that says nothing is recorded
     */
    public static Restlet recording(Client next, LastAnswer other) {
        return new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                LastAnswer last = request.getAttributes().get(ATTRIBUTE) instanceof LastAnswer own
                        ? own : other;
                last.value = NONE;
                next.handle(request, response);
                last.value = new RetryPolicy.Answer(response.getStatus().getCode(),
                        response.getHeaders().getFirstValue("Retry-After", true),
                        response.getStatus().getThrowable());
            }
        };
    }
}
