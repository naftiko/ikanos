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

import java.util.concurrent.Callable;
import java.util.function.Function;
import io.ikanos.bootstrap.CapabilityRuntime;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(
    name = "serve",
    mixinStandardHelpOptions = true,
    aliases = {"s"},
    description = "Run a YAML capability and block until the process is stopped"
)
public class ServeCommand implements Callable<Integer> {

    /** Set to {@code true}, it serves an invalid file as {@code --allow-invalid} does. */
    static final String ALLOW_INVALID_VARIABLE = "IKANOS_ALLOW_INVALID";

    private final CapabilityRuntime runtime;
    private final Function<String, String> environment;

    @Parameters(index = "0", arity = "0..1",
        description = "Path to the YAML capability configuration file to run",
        defaultValue = "ikanos.yaml")
    private String filePath;

    @Option(names = "--address", paramLabel = "<address>",
        description = "Address every exposed adapter listens on, the control port included, "
            + "in place of the file's, such as 0.0.0.0 in a container. "
            + "Default: the IKANOS_EXPOSE_ADDRESS environment variable, else the file's.")
    private String address;

    @Option(names = "--allow-invalid",
        description = "Serve the file even when it fails validation (as ikanos validate "
            + "checks it), logging its errors as warnings. An error the engine itself "
            + "refuses at load still stops it. By default an invalid file is refused. "
            + "IKANOS_ALLOW_INVALID=true does the same, for a container.")
    private boolean allowInvalid;

    public ServeCommand() {
        this(new CapabilityRuntime());
    }

    ServeCommand(CapabilityRuntime runtime) {
        this(runtime, System::getenv);
    }

    ServeCommand(CapabilityRuntime runtime, Function<String, String> environment) {
        this.runtime = runtime;
        this.environment = environment;
    }

    @Override
    public Integer call() {
        return runtime.serve(filePath, address, allowInvalid || allowInvalidInEnvironment());
    }

    /** Only {@code true} opts out of the refusal, so a typo keeps the check on. */
    private boolean allowInvalidInEnvironment() {
        String value = environment.apply(ALLOW_INVALID_VARIABLE);
        return value != null && "true".equalsIgnoreCase(value.trim());
    }
}
