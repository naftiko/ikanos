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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.consumes.mcp.McpClientSkillSpec;
import io.ikanos.spec.util.IkanosMappers;

/** How a consumed skill's {@code SKILL.md} becomes the document of its fetch. */
class McpSkillsTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static final String SKILL_MD = """
            ---
            name: invoicing
            description: How to invoice
            metadata:
              version: "2.1.0"
            ---

            # Invoicing
            """;

    private static McpClientSkillSpec skill(String uri, String pin) {
        McpClientSkillSpec skill = new McpClientSkillSpec();
        skill.setName("invoicing");
        skill.setUri(uri);
        skill.setPin(pin);
        return skill;
    }

    private static JsonNode text(String markdown) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("contents").addObject().put("uri", "skill://invoicing/SKILL.md")
                .put("text", markdown);
        return result;
    }

    @Test
    void documentShouldGiveTheNameVersionAndMarkdownWhenThePinMatches() {
        JsonNode document = McpSkills.document("billing", skill(null, "2.1.0"), text(SKILL_MD));

        assertEquals("invoicing", document.path("name").asString());
        assertEquals("2.1.0", document.path("version").asString());
        assertEquals(SKILL_MD, document.path("markdown").asString());
    }

    @Test
    void documentShouldKeepTheDigitsOfAVersionWrittenAsADecimalNumber() {
        JsonNode document = McpSkills.document("billing", skill(null, "1.10"),
                text(SKILL_MD.replace("version: \"2.1.0\"", "version: 1.10")));

        assertEquals("1.10", document.path("version").asString());
    }

    @Test
    void documentShouldGiveANullVersionWhenTheFrontmatterHasNone() {
        JsonNode document = McpSkills.document("billing", skill(null, null),
                text(SKILL_MD.replace("metadata:\n  version: \"2.1.0\"\n", "")));

        assertTrue(document.path("version").isNull(), document.toString());
    }

    @Test
    void documentShouldFailWhenTheVersionIsNotThePinnedOne() {
        McpClientException error = assertThrows(McpClientException.class,
                () -> McpSkills.document("billing", skill(null, "3.0.0"), text(SKILL_MD)));

        assertTrue(error.getMessage().contains("'2.1.0', not the pinned '3.0.0'"),
                error.getMessage());
    }

    @Test
    void documentShouldFailWhenThePinnedSkillHasNoVersion() {
        McpClientException error = assertThrows(McpClientException.class,
                () -> McpSkills.document("billing", skill(null, "2.1.0"),
                        text(SKILL_MD.replace("metadata:\n  version: \"2.1.0\"\n", ""))));

        assertTrue(error.getMessage().contains("(none)"), error.getMessage());
    }

    @Test
    void documentShouldFailWhenTheFrontmatterNamesAnotherSkill() {
        McpClientException error = assertThrows(McpClientException.class,
                () -> McpSkills.document("billing", skill(null, null),
                        text(SKILL_MD.replace("name: invoicing", "name: refunds"))));

        assertTrue(error.getMessage().contains("'refunds', not 'invoicing'"),
                error.getMessage());
    }

    @Test
    void documentShouldFailWhenTheSkillHasNoFrontmatter() {
        assertThrows(McpClientException.class,
                () -> McpSkills.document("billing", skill(null, null), text("# Invoicing\n")));
    }

    @Test
    void documentShouldFailWhenTheReadHoldsSeveralContents() {
        ObjectNode result = (ObjectNode) text(SKILL_MD);
        result.withArray("contents").addObject().put("text", "more");

        assertThrows(McpClientException.class,
                () -> McpSkills.document("billing", skill(null, null), result));
    }

    @Test
    void markdownShouldDecodeABlobAsUtf8() {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("contents").addObject().put("blob", Base64.getEncoder()
                .encodeToString(SKILL_MD.getBytes(StandardCharsets.UTF_8)));

        assertEquals(SKILL_MD, McpSkills.markdown(result));
    }

    @Test
    void markdownShouldBeNullWhenTheReadHasNoContent() {
        assertNull(McpSkills.markdown(JSON.createObjectNode()));
    }

    @Test
    void expectedNameShouldBeTheLastSegmentOfAPrefixedUri() {
        assertEquals("refunds",
                McpSkills.expectedName(skill("skill://acme/billing/refunds/SKILL.md", null)));
        assertEquals("invoicing", McpSkills.expectedName(skill(null, null)));
    }
}
