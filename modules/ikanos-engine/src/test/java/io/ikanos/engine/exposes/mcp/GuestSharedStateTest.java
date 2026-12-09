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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.validation.GuestSharedState;

/**
 * The load warning about the state callers without a credential share on an MCP adapter with
 * {@code authentication.required: false} (#1291), and its {@code ikanos validate} twin.
 */
class GuestSharedStateTest {

    private static final String HEADER_KEY = """
            type: "apikey"
            key: "X-MCP-Key"
            value: "abc-key-456"
            required: false""";

    private static final String BASIC = """
            type: "basic"
            username: "mcp-user"
            password: "mcp-pass"
            required: false""";

    private static final String MEMORY = "    durability:\n      mode: memory";

    /** {@code files} with a header apikey: binary results stay inline, no download link. */
    private static final String HEADER_FILES = "    files: {}";

    private final Logger logger = Logger.getLogger(McpServerAdapter.class.getName());
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    /**
     * Loads a capability once before any handler is added: the first load configures logging,
     * which drops the handlers added before it.
     */
    @BeforeAll
    static void configureLogging() throws Exception {
        new Capability(parse(yaml(HEADER_KEY, "access: authenticated", HEADER_FILES, "")));
    }

    @BeforeEach
    void captureLogs() {
        logger.addHandler(capture);
    }

    @AfterEach
    void releaseLogs() {
        logger.removeHandler(capture);
    }

    @Test
    void loadingAnAnonymousTaskToolShouldWarnThatGuestsShareTasks() throws Exception {
        String yaml = yaml(HEADER_KEY, "access: anonymous", HEADER_FILES, MEMORY);

        List<String> warnings = load(yaml);

        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.get(0);
        assertTrue(warning.contains("'shared-mcp'") && warning.contains("create tasks:")
                && warning.contains("every caller without a credential shares them")
                && warning.contains("bearer capabilities"), warning);
        assertEquals(warnings, GuestSharedState.findWarnings(parse(yaml)),
                "ikanos validate reports what the load logs");
    }

    @Test
    void loadingAnonymousToolsWithHostedFilesShouldWarnThatGuestsShareLinksAndSlots()
            throws Exception {
        String yaml = yaml(BASIC, "access: anonymous",
                "    files:\n      uploads:\n        hosted: true", "");

        List<String> warnings = load(yaml);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("create download links and upload slots:"),
                warnings.get(0));
        assertEquals(warnings, GuestSharedState.findWarnings(parse(yaml)));
    }

    @Test
    void loadingShouldNotWarnWhenGuestsCannotCreateState() throws Exception {
        // No anonymous tool: guests only discover
        assertTrue(load(yaml(HEADER_KEY, "access: authenticated", HEADER_FILES, MEMORY)).isEmpty(),
                logged.toString());
        // Without a durable mode, a task tool runs inline: no task is kept; and a header apikey
        // cannot authenticate download links: binary results stay inline
        assertTrue(load(yaml(HEADER_KEY, "access: anonymous", HEADER_FILES, "")).isEmpty(),
                logged.toString());
        assertTrue(GuestSharedState.findWarnings(parse(yaml(HEADER_KEY, "access: anonymous",
                HEADER_FILES, ""))).isEmpty());
    }

    /** The warnings the MCP adapter logged while the capability loaded. */
    private List<String> load(String yaml) throws Exception {
        logged.clear();
        new Capability(parse(yaml));
        return logged.stream().filter(record -> record.getLevel() == Level.WARNING)
                .map(LogRecord::getMessage).filter(message -> message.contains("guest owner"))
                .toList();
    }

    private static IkanosSpec parse(String yaml) throws Exception {
        return IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
    }

    private static String yaml(String authentication, String authorization, String files,
            String durability) {
        assertFalse(authentication.isBlank());
        return """
                ikanos: "%s"
                info:
                  title: "Guest state"
                  description: "Tools callers without a credential may call"
                capability:
                  aggregates:
                  - namespace: "departure"
                    flows:
                      clear:
                        description: "Clears a voyage."
                        semantics:
                          interaction:
                            mode: task
                        outputParameters:
                          status:
                            type: string
                            value: cleared
                      file-manifest:
                        description: "Files a manifest."
                        inputParameters:
                          manifest:
                            type: file
                            maxSize: 64KiB
                            required: true
                            description: "The manifest."
                        outputParameters:
                          status:
                            type: string
                            value: filed
                  exposes:
                  - type: "mcp"
                    address: "127.0.0.1"
                    port: 9231
                    namespace: "shared-mcp"
                    description: "Anonymous tools"
                    authentication:
                %s
                    authorization:
                      %s
                %s
                    tools:
                      clear:
                        description: "Clears a voyage."
                        ref: "departure.clear"
                      file-manifest:
                        description: "Files a manifest."
                        ref: "departure.file-manifest"
                  - type: "control"
                    address: "127.0.0.1"
                    port: 0
                %s
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(),
                authentication.indent(6).stripTrailing(), authorization, files, durability);
    }
}
