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

import java.util.Map;

import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpec;

/**
 * Reads the port of each exposed adapter that takes it from a {@code binds} variable
 * ({@code port: "{{PORT}}"}), as a platform that gives a process its port in the environment needs
 * (#1646).
 *
 * <p>It runs once at load, when the bindings are known and before any adapter is built. Only the
 * spec in memory changes.</p>
 */
public final class ExposePorts {

    private ExposePorts() {
    }

    /**
     * Sets the port of every adapter that declares a placeholder.
     *
     * @throws IllegalArgumentException if a placeholder is not bound, or bound to something else
     *         than a port
     */
    public static void resolve(IkanosSpec spec, Map<String, Object> bindings) {
        for (ServerSpec server : spec.getCapability().getExposes()) {
            String template = server.getPortTemplate();
            if (template != null) {
                server.setPort(port(server, template, bindings));
            }
        }
    }

    private static int port(ServerSpec server, String template, Map<String, Object> bindings) {
        String label = "The port of the exposed adapter '" + (server.getNamespace() != null
                ? server.getNamespace() : server.getType()) + "' (" + template + ")";
        if (!Resolver.emptyVariables(template, bindings).isEmpty()) {
            throw new IllegalArgumentException(label + " has no value: declare its variable in"
                    + " capability.binds, and set it.");
        }
        String value = Resolver.resolveMustacheTemplate(template, bindings).strip();
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException notANumber) {
            // reported below, without the value: a variable bound by mistake may hold a secret
        }
        throw new IllegalArgumentException(label + " is not bound to a whole number from 1 to"
                + " 65535.");
    }
}
