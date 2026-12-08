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

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.restlet.Context;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/**
 * The address every exposed adapter listens on, set by whoever runs the capability rather than by
 * its file: {@code IKANOS_EXPOSE_ADDRESS}, or {@code ikanos serve --address}, which takes its
 * place. A server in a container must listen on {@code 0.0.0.0} to be reached from outside, while
 * the same file run locally keeps {@code localhost}: the override lets one file serve in both,
 * without editing it.
 *
 * <p>It replaces the address of every HTTP adapter, the control port included, in the spec the
 * engine runs; the file is never written. An MCP adapter over stdio has no address and is left
 * as it is. Without the override, each adapter keeps the address its file gives, or its default.
 */
public final class ExposeAddressOverride {

    /** The environment variable an operator sets, such as Skipper or a {@code docker run -e}. */
    public static final String VARIABLE = "IKANOS_EXPOSE_ADDRESS";

    /** Where the address comes from, for the messages that name it, here and in {@code Capability}. */
    public static final String SOURCES = VARIABLE + " or ikanos serve --address";

    /** A host name, without the wildcard {@link ServerHost#HOST_PATTERN} allows. */
    static final Pattern HOST_NAME = Pattern.compile(
            "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$");

    private ExposeAddressOverride() {
    }

    /**
     * The override in {@code environment}, if it holds one: a blank value is none.
     *
     * @param environment the value of an environment variable by name, or {@code null}
     * @return the address, checked
     * @throws IllegalArgumentException if the value is neither an IP address nor a host name
     */
    public static Optional<String> from(Function<String, String> environment) {
        String value = environment.apply(VARIABLE);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(check(value.strip()));
    }

    /**
     * The address as a listener takes it: an IP literal (IPv6 with or without brackets) or a host
     * name. Nothing is looked up.
     */
    static String check(String address) {
        String bare = address.startsWith("[") && address.endsWith("]")
                ? address.substring(1, address.length() - 1) : address;
        try {
            InetAddress.ofLiteral(bare);
            return bare;
        } catch (IllegalArgumentException notAnIp) {
            if (HOST_NAME.matcher(bare).matches()) {
                return bare;
            }
        }
        throw new IllegalArgumentException("The expose address '" + address + "' ("
                + SOURCES + ") is neither an IP address nor a host name. Set it to an address to"
                + " listen on, such as 0.0.0.0, or leave it unset to keep the capability's own.");
    }

    /**
     * Sets {@code address} on every adapter that listens on HTTP, and logs the ones it changed.
     *
     * @return whether an adapter listens on HTTP, so the override applies
     */
    public static boolean apply(IkanosSpec spec, String address) {
        List<String> changed = new ArrayList<>();
        boolean applies = false;
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof McpServerSpec mcp && mcp.isStdio()) {
                continue;
            }
            applies = true;
            if (!address.equalsIgnoreCase(String.valueOf(server.getAddress()))) {
                changed.add(describe(server) + " (" + (server.getAddress() != null
                        ? server.getAddress() : "no address") + ")");
            }
            server.setAddress(address);
        }
        if (!changed.isEmpty()) {
            Context.getCurrentLogger().log(Level.INFO, () -> "Listening on " + address
                    + " (" + SOURCES + ") instead of the capability file's address for "
                    + String.join(", ", changed) + ".");
        }
        return applies;
    }

    private static String describe(ServerSpec server) {
        String namespace = server.getNamespace();
        return namespace != null ? server.getType() + " '" + namespace + "'" : server.getType();
    }
}
