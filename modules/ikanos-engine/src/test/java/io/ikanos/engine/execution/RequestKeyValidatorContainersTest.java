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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@link RequestKeyValidator} walks the container steps (#1306): a {@code sequence}'s steps, the
 * {@code then} and {@code else} of a {@code choice} as alternatives, the {@code do} of a
 * {@code forEach} and the tracks of a {@code parallel}. A fixed {@code requestKey} reached inside
 * a {@code forEach} or a {@code parallel} track is refused, directly or through a called flow.
 */
class RequestKeyValidatorContainersTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String ASK_NAME = """
            type: call
            what: crew.ask-name
            """;

    private static final String ASK_RANK = """
            type: call
            what: crew.ask-rank
            """;

    /** A tool whose steps are {@code steps}, over a flow that asks under {@code user_name}. */
    private static String capability(String steps) {
        return """
                ikanos: "%s"
                info:
                  title: "Crew greeting"
                  description: "Container steps and requestKey"
                capability:
                  aggregates:
                  - namespace: crew
                    flows:
                      ask-rank:
                        description: Ask the crew member's rank, under the path key.
                        steps:
                          - name: rank
                            type: elicit
                            message: What is your rank?
                            fields:
                              rank:
                                type: string
                      ask-name:
                        description: Ask the crew member's name.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: crew-desk
                    description: Crew desk.
                    tools:
                      greet:
                        description: Ask for a name.
                        inputParameters:
                          names:
                            type: array
                            description: The names
                        steps:
                %s
                """.formatted(IKANOS, steps.stripTrailing().indent(8).stripTrailing());
    }

    /** One step named {@code name} of the given body, as an item of a steps list. */
    private static String step(String name, String body) {
        return "- name: " + name + "\n" + body.stripTrailing().indent(2);
    }

    /** A container step of the given type, whose body lines are {@code containerBody}. */
    private static String container(String name, String type, String containerBody) {
        return "- name: " + name + "\n  type: " + type + "\n"
                + containerBody.stripTrailing().indent(2);
    }

    private static Capability load(String yaml) throws Exception {
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private static IllegalArgumentException refused(String steps) {
        return assertThrows(IllegalArgumentException.class, () -> load(capability(steps)));
    }

    @Test
    void aSequenceInABranchShouldBeWalkedAndAcceptAKeyItReachesOnce() {
        String steps = container("route", "choice", "if: \"names\"\nthen:\n"
                + "  type: sequence\n  steps:\n" + step("one", ASK_NAME).indent(4));
        assertDoesNotThrow(() -> load(capability(steps)));
    }

    @Test
    void theBranchesOfAChoiceShouldBeAlternativesThatMayShareAKey() {
        String steps = container("route", "choice", "if: \"names\"\nthen:\n"
                + ASK_NAME.indent(2) + "else:\n" + ASK_NAME.indent(2));
        assertDoesNotThrow(() -> load(capability(steps)));
    }

    @Test
    void aKeyReachedTwiceInOneBranchOfAChoiceShouldBeRefused() {
        String steps = container("route", "choice", "if: \"names\"\nthen:\n"
                + "  type: sequence\n  steps:\n"
                + step("one", ASK_NAME).indent(4) + step("two", ASK_NAME).indent(4)
                + "else:\n" + ASK_NAME.indent(2));
        IllegalArgumentException e = refused(steps);
        assertTrue(e.getMessage().contains("twice")
                && e.getMessage().contains("steps/route/then/one/steps/user-name"),
                e.getMessage());
    }

    @Test
    void aKeyInAChoiceAndAKeyAfterItShouldBeRefused() {
        String steps = container("route", "choice", "if: \"names\"\nthen:\n"
                + ASK_NAME.indent(2))
                + "\n" + step("again", ASK_NAME);
        assertTrue(refused(steps).getMessage().contains("twice"));
    }

    @Test
    void aKeyInAForEachCalledFlowShouldBeRefused() {
        String steps = container("each", "forEach", "items: names\nas: name\ndo:\n"
                + ASK_NAME.indent(2));
        IllegalArgumentException e = refused(steps);
        assertTrue(e.getMessage().contains("forEach")
                && e.getMessage().contains("'user_name'")
                && e.getMessage().contains("steps/each/do/steps/user-name"), e.getMessage());
    }

    @Test
    void aForEachBodyWithoutAKeyShouldKeepItsPathKey() {
        String steps = container("each", "forEach", "items: names\nas: name\ndo:\n"
                + ASK_RANK.indent(2));
        assertDoesNotThrow(() -> load(capability(steps)));
    }

    @Test
    void aKeyInAForEachInsideAChoiceShouldBeRefused() {
        String steps = container("route", "choice", "if: \"names\"\nthen:\n"
                + "  type: forEach\n  items: names\n  as: name\n  do:\n" + ASK_NAME.indent(4));
        assertTrue(refused(steps).getMessage().contains("forEach"));
    }

    @Test
    void twoTracksCallingAFlowWithAKeyShouldBeRefused() {
        String steps = container("both", "parallel", "tracks:\n"
                + step("first", ASK_NAME).indent(2) + step("second", ASK_NAME).indent(2));
        IllegalArgumentException e = refused(steps);
        assertTrue(e.getMessage().contains("parallel")
                && e.getMessage().contains("'user_name'")
                && e.getMessage().contains("steps/both/first/steps/user-name")
                && e.getMessage().contains("steps/both/second/steps/user-name"),
                e.getMessage());
    }

    @Test
    void aSingleTrackWithAKeyShouldBeRefusedToo() {
        String steps = container("both", "parallel", "tracks:\n"
                + step("first", ASK_NAME).indent(2));
        assertTrue(refused(steps).getMessage().contains("parallel"));
    }

    @Test
    void tracksWithoutAKeyShouldKeepTheirPathKeys() {
        String steps = container("both", "parallel", "tracks:\n"
                + step("first", ASK_RANK).indent(2) + step("second", ASK_RANK).indent(2));
        assertDoesNotThrow(() -> load(capability(steps)));
    }

    @Test
    void aKeyDeclaredInASequenceInATrackShouldBeRefused() {
        String steps = container("both", "parallel", "tracks:\n"
                + "  - name: only\n    type: sequence\n    steps:\n"
                + step("ask", ASK_NAME).indent(6));
        assertTrue(refused(steps).getMessage().contains("parallel"));
    }
}
