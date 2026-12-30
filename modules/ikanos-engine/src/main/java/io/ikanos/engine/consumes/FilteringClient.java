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

import java.util.List;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;

/**
 * A {@code Client} that sends through a filter which ends at the adapter's connector, for a Restlet
 * extension that takes a {@code Client} rather than a {@code Restlet}. The connector is the
 * adapter's to start and stop.
 */
public final class FilteringClient extends Client {

    private final Client connector;
    private final Restlet filter;

    public FilteringClient(Client connector, Restlet filter) {
        // No protocol: no connector of its own
        super(connector.getContext(), List.of());
        this.connector = connector;
        this.filter = filter;
    }

    @Override
    public boolean isStarted() {
        return connector.isStarted();
    }

    @Override
    public synchronized void start() {
        // The adapter starts the connector
    }

    @Override
    public synchronized void stop() {
        // The adapter stops the connector
    }

    @Override
    public void handle(Request request, Response response) {
        filter.handle(request, response);
    }
}
