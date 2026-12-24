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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import io.ikanos.engine.exposes.mcp.SkillMarkdownRenderer;
import io.ikanos.spec.consumes.mcp.McpClientSkillSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The skills of an upstream MCP server (SEP-2640), as a consumed adapter reads them: a skill is
 * its {@code SKILL.md}, read with {@code resources/read}, whose frontmatter names it and may give
 * its version ({@code metadata.version}).
 */
final class McpSkills {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** Reads a frontmatter with its decimals as written, {@code 1.10} not {@code 1.1}. */
    private static final ObjectMapper DECIMALS = IkanosMappers.yamlBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private McpSkills() {
    }

    /**
     * The response document of the fetch of {@code skill}: {@code { name, version, markdown }}.
     *
     * @param namespace the consumed namespace, which failures name
     * @param result the {@code resources/read} result of the skill's {@code SKILL.md}
     * @throws McpClientException when the result holds no {@code SKILL.md} with a frontmatter,
     *         when its frontmatter names another skill, or when its version is not the pinned one
     */
    static JsonNode document(String namespace, McpClientSkillSpec skill, JsonNode result) {
        String what = "Upstream MCP skill " + namespace + "." + skill.getName();
        String markdown = markdown(result);
        if (markdown == null) {
            throw new McpClientException(what + " (" + skill.skillUri()
                    + ") answered no SKILL.md: a single text content is expected");
        }
        Map<String, Object> frontmatter = SkillMarkdownRenderer.parseAuthored(markdown)
                .frontmatter();
        if (frontmatter == null) {
            throw new McpClientException(what + " has a SKILL.md without a YAML frontmatter");
        }
        Object name = frontmatter.get("name");
        String expected = expectedName(skill);
        if (!(name instanceof String named) || !named.equals(expected)) {
            throw new McpClientException(what + " has a SKILL.md whose frontmatter names the"
                    + " skill '" + name + "', not '" + expected + "'");
        }
        String version = version(frontmatter, markdown);
        if (skill.getPin() != null && !skill.getPin().equals(version)) {
            throw new McpClientException(what + " is of version "
                    + (version == null ? "(none)" : "'" + version + "'")
                    + ", not the pinned '" + skill.getPin() + "'");
        }
        ObjectNode document = JSON.createObjectNode();
        document.put("name", named);
        if (version == null) {
            document.putNull("version");
        } else {
            document.put("version", version);
        }
        document.put("markdown", markdown);
        return document;
    }

    /**
     * The name a skill's frontmatter must give: the last segment of its path before
     * {@code /SKILL.md}, as SEP-2640 says, else the declared name.
     */
    static String expectedName(McpClientSkillSpec skill) {
        String uri = skill.skillUri();
        String suffix = "/" + McpClientSkillSpec.SKILL_FILE;
        if (uri.endsWith(suffix)) {
            String path = uri.substring(0, uri.length() - suffix.length());
            int slash = path.lastIndexOf('/');
            String last = path.substring(slash + 1);
            if (!last.isEmpty()) {
                return last;
            }
        }
        return skill.getName();
    }

    /**
     * The {@code metadata.version} of the frontmatter of {@code markdown}, as written, or
     * {@code null}: a number keeps the digits it was written with ({@code 1.10} stays
     * {@code 1.10}), which the parsed {@code frontmatter} has lost.
     */
    static String version(Map<String, Object> frontmatter, String markdown) {
        if (!(frontmatter.get("metadata") instanceof Map<?, ?> metadata)
                || metadata.get("version") == null) {
            return null;
        }
        Object version = metadata.get("version");
        if (version instanceof Number) {
            Object written = writtenVersion(markdown);
            if (written instanceof BigDecimal decimal) {
                return decimal.toPlainString();
            }
        }
        return Objects.toString(version);
    }

    /** The {@code metadata.version} of the frontmatter of {@code markdown}, a decimal kept so. */
    private static Object writtenVersion(String markdown) {
        String text = markdown.replace("\r\n", "\n").replace('\r', '\n');
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        int end = text.indexOf("\n---", 3);
        if (!text.startsWith("---\n") || end < 0) {
            return null;
        }
        try {
            Map<String, Object> frontmatter = DECIMALS.readValue(text.substring(4, end + 1),
                    new TypeReference<Map<String, Object>>() {});
            return frontmatter != null && frontmatter.get("metadata") instanceof Map<?, ?> m
                    ? m.get("version") : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The text of the single content of a read: {@code text}, or a UTF-8 {@code blob}. */
    static String markdown(JsonNode result) {
        JsonNode contents = result.path("contents");
        if (!contents.isArray() || contents.size() != 1) {
            return null;
        }
        JsonNode content = contents.get(0);
        if (content.path("text").isString()) {
            return content.path("text").asString();
        }
        if (content.path("blob").isString()) {
            try {
                return new String(Base64.getDecoder().decode(content.path("blob").asString()),
                        StandardCharsets.UTF_8);
            } catch (IllegalArgumentException notBase64) {
                return null;
            }
        }
        return null;
    }
}
