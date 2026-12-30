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
package io.ikanos.bootstrap;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ExposeAddressOverride;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.observability.ObservabilitySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.YamlAliases;
import io.ikanos.validation.CapabilityValidation;

public class CapabilityRuntime {

    private static final Logger logger = LoggerFactory.getLogger(CapabilityRuntime.class);

    /** How many validation errors a refusal to serve prints; {@code ikanos validate} lists all. */
    static final int ERRORS_SHOWN = 20;

    /** What an {@code ikanos} field holds in the file of any release, such as 1.0.0-beta12. */
    private static final Pattern RELEASE_VERSION =
            Pattern.compile("\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.-]+)?");

    public int serve(String filePath) {
        return serve(filePath, null);
    }

    /** Runs the capability in {@code filePath}, refusing it when it is not valid. */
    public int serve(String filePath, String address) {
        return serve(filePath, address, false);
    }

    /**
     * Runs the capability in {@code filePath} until the process stops. The file is validated
     * first, as {@code ikanos validate} does it: an invalid file is not served unless
     * {@code allowInvalid} is set, and then its errors are logged as warnings.
     *
     * @param address the address every exposed adapter listens on, in place of
     *        {@code IKANOS_EXPOSE_ADDRESS} and of the file's, or {@code null} to keep them
     * @param allowInvalid serve a file that fails validation
     * @return the exit code
     */
    public int serve(String filePath, String address, boolean allowInvalid) {
        try {
            Capability capability = load(filePath, address, allowInvalid);
            runUntilShutdown(capability);
            return 0;
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : "unexpected runtime error";
            System.err.println("Error: " + message);
            logger.error("Capability runtime failed", e);
            return 1;
        }
    }

    Capability load(String filePath) throws Exception {
        return load(filePath, null);
    }

    Capability load(String filePath, String address) throws Exception {
        return load(filePath, address, false);
    }

    Capability load(String filePath, String address, boolean allowInvalid) throws Exception {
        configureLogging();

        File file = new File(filePath);
        if (!file.exists()) {
            throw new IllegalArgumentException("File not found: " + filePath);
        }

        logger.info("Reading configuration from: {}", file.getAbsolutePath());

        byte[] content = YamlAliases.reject(Files.readAllBytes(file.toPath()));
        validate(filePath, IkanosMappers.yaml().readTree(content),
                file.getAbsoluteFile().toPath().getParent(), allowInvalid);

        ObjectMapper mapper = IkanosMappers.lenientYaml();
        IkanosSpec spec = mapper.readValue(content, IkanosSpec.class);

        String serviceName = "ikanos";
        if (spec.getInfo() != null && spec.getInfo().getTitle() != null) {
            serviceName = "ikanos-" + spec.getInfo().getTitle();
        }
        TelemetryBootstrap.init(serviceName, resolveObservabilitySpec(spec));

        return new Capability(spec, file.getParent(), environment(address));
    }

    /**
     * Validate a capability as {@code ikanos validate} does. Warnings are logged. Errors refuse
     * the file, unless {@code allowInvalid} is set: then they are logged as warnings.
     *
     * <p>One difference: a file that declares another release's {@code ikanos} version is checked
     * as if it declared this one's, with a warning. The schema accepts a single version, which
     * changes with every release, so each upgrade would otherwise refuse every file.</p>
     *
     * @throws IllegalArgumentException listing the first {@value #ERRORS_SHOWN} errors
     */
    static void validate(String filePath, JsonNode document, Path directory,
            boolean allowInvalid) {
        long started = System.nanoTime();
        String otherVersion = otherVersion(document);
        CapabilityValidation.Report report = CapabilityValidation.validate(
                otherVersion == null ? document : withCurrentVersion(document), directory);
        logger.info("Validated {} in {} ms", filePath, (System.nanoTime() - started) / 1_000_000);
        if (otherVersion != null) {
            logger.warn("{} declares ikanos: {} and was checked against {}, the version of this "
                    + "release. Set the field to {}, then run ikanos validate.", filePath,
                    otherVersion, VersionHelper.getSchemaVersion(),
                    VersionHelper.getSchemaVersion());
        }
        for (String warning : report.warnings()) {
            logger.warn("{}: {}", filePath, warning);
        }
        List<CapabilityValidation.Problem> errors = report.errors();
        if (errors.isEmpty()) {
            return;
        }
        if (allowInvalid) {
            logger.warn("Serving {} although it fails validation with {} error(s) "
                    + "(--allow-invalid or IKANOS_ALLOW_INVALID)", filePath, errors.size());
            for (CapabilityValidation.Problem error : errors) {
                logger.warn("{}: {}", filePath, describe(error));
            }
            return;
        }
        StringBuilder message = new StringBuilder(filePath)
                .append(" is not a valid capability (").append(errors.size())
                .append(errors.size() == 1 ? " error" : " errors").append("):");
        for (int i = 0; i < Math.min(errors.size(), ERRORS_SHOWN); i++) {
            message.append("\n  [").append(i + 1).append("] ").append(describe(errors.get(i)));
        }
        if (errors.size() > ERRORS_SHOWN) {
            // ikanos validate reports another release's version and stops at the schema
            message.append("\n  ... and ").append(errors.size() - ERRORS_SHOWN).append(" more: ")
                    .append(otherVersion == null ? ""
                            : "set ikanos to " + VersionHelper.getSchemaVersion() + ", then ")
                    .append("run ikanos validate ").append(filePath).append(" for all");
        }
        if (otherVersion != null) {
            message.append("\nThe file declares ikanos: ").append(otherVersion)
                    .append(" and was checked against ").append(VersionHelper.getSchemaVersion())
                    .append(", so the errors may come from changes between the two.");
        }
        message.append("\nFix the file, or serve it anyway with --allow-invalid"
                + " (IKANOS_ALLOW_INVALID=true in a container).");
        throw new IllegalArgumentException(message.toString());
    }

    /** The version {@code document} declares when it is another release's, else {@code null}. */
    private static String otherVersion(JsonNode document) {
        JsonNode version = document.path("ikanos");
        return version.isString() && RELEASE_VERSION.matcher(version.asString()).matches()
                && !version.asString().equals(VersionHelper.getSchemaVersion())
                        ? version.asString() : null;
    }

    private static JsonNode withCurrentVersion(JsonNode document) {
        ObjectNode copy = (ObjectNode) document.deepCopy();
        return copy.put("ikanos", VersionHelper.getSchemaVersion());
    }

    private static String describe(CapabilityValidation.Problem problem) {
        return problem.path() != null
                ? problem.message() + " (at " + problem.path() + ")"
                : problem.message();
    }

    /** The process environment, with {@code address}, when given, as the expose address. */
    static Function<String, String> environment(String address) {
        if (address == null || address.isBlank()) {
            return System::getenv;
        }
        return name -> ExposeAddressOverride.VARIABLE.equals(name) ? address : System.getenv(name);
    }

    void runUntilShutdown(Capability capability) throws Exception {
        CountDownLatch shutdownLatch = new CountDownLatch(1);
        AtomicBoolean stopped = new AtomicBoolean(false);
        Thread shutdownHook = new Thread(() -> {
            stopOnce(capability, stopped);
            shutdownLatch.countDown();
        }, "ikanos-shutdown");

        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            capability.start();
            logger.info("Capability started successfully.");
            // A stdio client that closes its end is done: exit, as MCP asks of a stdio server
            capability.stdioEnded().thenRun(() -> {
                logger.info("MCP stdio input closed; stopping.");
                shutdownLatch.countDown();
            });
            shutdownLatch.await();
            stopOnce(capability, stopped);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopOnce(capability, stopped);
        } catch (Exception e) {
            stopOnce(capability, stopped);
            throw e;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown already in progress.
            }
        }
    }

    ObservabilitySpec resolveObservabilitySpec(IkanosSpec spec) {
        if (spec.getCapability() == null || spec.getCapability().getExposes() == null) {
            return null;
        }

        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof ControlServerSpec controlSpec) {
                return controlSpec.getObservability();
            }
        }
        return null;
    }

    void configureLogging() {
        System.setProperty("org.restlet.engine.loggerFacadeClass",
                "org.restlet.ext.slf4j.Slf4jLoggerFacade");
        try {
            SLF4JBridgeHandler.removeHandlersForRootLogger();
            SLF4JBridgeHandler.install();
        } catch (NoClassDefFoundError e) {
            logger.debug("JUL-to-SLF4J bridge not available on the classpath", e);
        }
    }

    void stopOnce(Capability capability, AtomicBoolean stopped) {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }

        try {
            capability.stop();
        } catch (Exception e) {
            logger.error("Error while stopping capability", e);
        }
    }
}
