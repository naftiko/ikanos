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
package io.ikanos.engine.exposes;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Status;
import io.ikanos.engine.util.BoundedReader;

/**
 * One HTTP exchange a request waits on, from the connection to the last byte of the body, under
 * one overall deadline, with a body of bounded size (#1444). The connector's idle timeout starts
 * again on every byte, so it cannot stop an answer that trickles in: this deadline does.
 *
 * <p>Used by the exposed {@code oauth2} token introspection and, in that mode, by the metadata
 * discovery that finds its endpoint.</p>
 */
final class BoundedExchange {

    /** What came back: its status, and its body unless it had none or was too long. */
    record Result(Status status, String body, boolean tooLarge) {
    }

    private BoundedExchange() {
    }

    /**
     * Sends {@code request} and reads the whole answer within {@code deadlineMillis}.
     *
     * @return the answer, read whole
     * @throws TimeoutException when the whole answer did not come within the deadline: the
     *         exchange is abandoned and its connection released
     * @throws IOException when the connection fails, or the body ends before its declared size or
     *         cannot be read
     */
    static Result exchange(Client client, Request request, long deadlineMillis, int maxBytes)
            throws IOException, TimeoutException {
        AtomicReference<Response> answered = new AtomicReference<>();
        FutureTask<Result> task = new FutureTask<>(() -> {
            Response response = client.handle(request);
            answered.set(response);
            Status status = response.getStatus();
            if (status.isConnectorError()) {
                throw new IOException("HTTP " + status.getCode() + " from the connector");
            }
            try {
                return new Result(status,
                        BoundedReader.readEntityWhole(response.getEntity(), maxBytes), false);
            } catch (BoundedReader.TooLargeException e) {
                return new Result(status, null, true);
            }
        });
        Thread.ofVirtual().name("ikanos-bounded-exchange").start(task);
        try {
            return task.get(deadlineMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            abandon(task, answered);
            throw e;
        } catch (InterruptedException e) {
            abandon(task, answered);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the answer", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException(cause != null ? cause.getClass().getSimpleName() : "failure",
                    cause);
        }
    }

    /** Stops waiting, and releases the answer so that its connection is closed, not reused. */
    private static void abandon(FutureTask<Result> task, AtomicReference<Response> answered) {
        task.cancel(true);
        Response response = answered.get();
        if (response != null && response.getEntity() != null) {
            response.getEntity().release();
        }
    }
}
