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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** The load-time refusals that concern a flow's {@code upload} block. */
class McpFileUploadLoadChecksTest {

    private static final String CONSUMES = """
              consumes:
              - namespace: storage
                type: http
                baseUri: https://storage.example.org
                resources:
                  upload-urls:
                    path: /upload-urls/{{key}}
                    operations:
                      create-upload-url:
                        method: POST
                  objects:
                    path: /objects/{{key}}
                    operations:
                      head-object:
                        method: HEAD
            """;

    private static String refusalOf(String flowBody) {
        Throwable refused = assertThrows(Exception.class, () -> new Capability(
                IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  aggregates:
                  - namespace: documents
                    flows:
                      import-scan:
                        description: Import a scan.
                %s
                %s
                  exposes:
                  - type: mcp
                    port: 0
                    namespace: documents-mcp
                    files: {}
                    tools:
                      import-scan:
                        description: Import a scan.
                        ref: documents.import-scan
                """.formatted(VersionHelper.getSchemaVersion(), flowBody.indent(8).stripTrailing(),
                        CONSUMES.indent(2).stripTrailing()), IkanosSpec.class)));
        while (refused.getCause() != null && !(refused instanceof IllegalArgumentException)) {
            refused = refused.getCause();
        }
        return refused.getMessage();
    }

    @Test
    void constructorShouldRefuseAnUploadWhoseInputAcceptsATypeWithoutAPeekCall() {
        String message = refusalOf("""
                inputParameters:
                  scan:
                    type: file
                    accept: ["application/pdf"]
                    description: The scan.
                upload:
                  presign:
                    call: storage.create-upload-url
                    expiresAt: "$.expiresAt"
                  verify:
                    call: storage.head-object
                call: storage.head-object
                """);

        assertTrue(message.contains("peek"), message);
    }

    @Test
    void constructorShouldRefuseAToolThatTakesFilesOutOfBandAndMayAskForInput() {
        String message = refusalOf("""
                inputParameters:
                  scan:
                    type: file
                    description: The scan.
                upload:
                  presign:
                    call: storage.create-upload-url
                    expiresAt: "$.expiresAt"
                  verify:
                    call: storage.head-object
                steps:
                  - name: confirm
                    type: elicit
                    message: Confirm the import?
                    fields:
                      confirmed:
                        type: boolean
                        description: Whether the import is confirmed
                mappings:
                - target: confirmed
                  value: $.confirm.confirmed
                outputParameters:
                  confirmed:
                    type: boolean
                """);

        assertTrue(message.contains("elicit"), message);
    }

    @Test
    void constructorShouldAcceptAnUploadWhoseTypeCheckHasAPeekCall() throws Exception {
        String flow = """
                inputParameters:
                  scan:
                    type: file
                    accept: ["application/pdf"]
                    description: The scan.
                upload:
                  presign:
                    call: storage.create-upload-url
                    expiresAt: "$.expiresAt"
                  verify:
                    call: storage.head-object
                    peek:
                      call: storage.head-object
                call: storage.head-object
                """;
        new Capability(IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  aggregates:
                  - namespace: documents
                    flows:
                      import-scan:
                        description: Import a scan.
                %s
                %s
                  exposes:
                  - type: mcp
                    port: 0
                    namespace: documents-mcp
                    files: {}
                    tools:
                      import-scan:
                        description: Import a scan.
                        ref: documents.import-scan
                """.formatted(VersionHelper.getSchemaVersion(), flow.indent(8).stripTrailing(),
                        CONSUMES.indent(2).stripTrailing()), IkanosSpec.class));
    }
}
