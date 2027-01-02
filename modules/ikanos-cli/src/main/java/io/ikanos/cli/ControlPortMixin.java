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
package io.ikanos.cli;

import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.ServerSpec;
import picocli.CommandLine.Option;
import tools.jackson.core.JacksonException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Shared options for CLI commands that connect to a running control port. Discovery cascade:
 * explicit flag → environment variable → local YAML parse → default.
 */
public class ControlPortMixin {

    static final int DEFAULT_PORT = 9090;
    static final String DEFAULT_ADDRESS = "localhost";

    @Option(names = "--port", description = "Control port to connect to (default: 9090)")
    Integer port;

    @Option(names = "--address", description = "Control port address (default: localhost)")
    String address;

    @Option(names = "--tls", arity = "0..1", fallbackValue = "true",
            description = "Connect to the control port over HTTPS (default: when the control"
                    + " adapter of a capability in the current directory declares tls)")
    Boolean tls;

    /** Whether the user was told that the port in the capability file is a placeholder. */
    private boolean portTemplateReported;

    String resolveAddress() {
        if (address != null) {
            return address;
        }
        String env = System.getenv("IKANOS_CONTROL_ADDRESS");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return DEFAULT_ADDRESS;
    }

    int resolvePort() {
        if (port != null) {
            return port;
        }
        String env = System.getenv("IKANOS_CONTROL_PORT");
        if (env != null && !env.isBlank()) {
            try {
                return Integer.parseInt(env.trim());
            } catch (NumberFormatException ignored) {
                // fall through to YAML discovery
            }
        }
        ControlServerSpec control = discoverControlFromYaml();
        if (control == null) {
            return DEFAULT_PORT;
        }
        if (control.getPortTemplate() != null) {
            reportPortTemplate(control.getPortTemplate());
            return DEFAULT_PORT;
        }
        return control.getPort();
    }

    /**
     * Whether to connect over HTTPS (#744): explicit flag, then {@code IKANOS_CONTROL_TLS}, then
     * whether the control adapter of a capability in the current directory declares {@code tls}.
     */
    boolean resolveTls() {
        if (tls != null) {
            return tls;
        }
        String env = System.getenv("IKANOS_CONTROL_TLS");
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.trim());
        }
        ControlServerSpec control = discoverControlFromYaml();
        return control != null && control.getTls() != null;
    }

    String baseUrl() {
        return (resolveTls() ? "https://" : "http://") + resolveAddress() + ":" + resolvePort();
    }

    /**
     * Says once, on stderr, that the port is a guess: its placeholder is resolved where the
     * capability runs, which may not be this environment (#1646).
     */
    private void reportPortTemplate(String template) {
        if (!portTemplateReported) {
            portTemplateReported = true;
            System.err.println("Warning: the control adapter in the current directory takes its"
                    + " port from " + template + ", which this command does not resolve. Trying"
                    + " port " + DEFAULT_PORT + "; give another with --port or"
                    + " IKANOS_CONTROL_PORT.");
        }
    }

    int discoverPortFromYaml() {
        ControlServerSpec control = discoverControlFromYaml();
        return control != null && control.getPort() > 0 ? control.getPort() : -1;
    }

    /**
     * @return the first control adapter with a port, a number or a placeholder, declared by a
     *         capability in the current directory, or {@code null}
     */
    ControlServerSpec discoverControlFromYaml() {
        Path cwd = Path.of(System.getProperty("user.dir"));
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cwd, "*.{yml,yaml}")) {
            ObjectMapper mapper = IkanosMappers.lenientYaml();
            for (Path path : stream) {
                try {
                    IkanosSpec spec = mapper.readValue(path.toFile(), IkanosSpec.class);
                    if (spec.getCapability() != null && spec.getCapability().getExposes() != null) {
                        for (ServerSpec server : spec.getCapability().getExposes()) {
                            if (server instanceof ControlServerSpec control
                                    && (control.getPort() > 0
                                            || control.getPortTemplate() != null)) {
                                return control;
                            }
                        }
                    }
                } catch (JacksonException ignored) {
                    // Not a valid Ikanos YAML — skip
                }
            }
        } catch (IOException ignored) {
            // CWD not readable — fall through
        }
        return null;
    }

    static String padRight(String text, int length) {
        if (text.length() >= length) {
            return text;
        }
        return text + " ".repeat(length - text.length());
    }

    static void printUnreachableError(String baseUrl) {
        System.err.println("Error: Cannot connect to control port at " + baseUrl);
        System.err.println("Hint: Ensure your capability is running with a control adapter:");
        System.err.println("  exposes:");
        System.err.println("    - type: control");
        System.err.println("      port: 9090");
        if (baseUrl.startsWith("https://")) {
            System.err.println("Over HTTPS, the CLI must trust the control port's certificate:"
                    + " for a private CA, set"
                    + " JAVA_TOOL_OPTIONS=\"-Djavax.net.ssl.trustStore=<file>\".");
        }
    }
}
