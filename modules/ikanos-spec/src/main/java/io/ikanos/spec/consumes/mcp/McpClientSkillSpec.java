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
package io.ikanos.spec.consumes.mcp;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;

/**
 * One consumed Agent Skill of an upstream MCP server (SEP-2640), keyed under
 * {@code consumes[type=mcp].skills} by the upstream skill name.
 *
 * <p>A fetch reads the skill's {@code SKILL.md} with {@code resources/read}, at {@code uri}, by
 * default {@code skill://<name>/SKILL.md}. Its response document is
 * {@code { name, version, markdown }}: the frontmatter's {@code name} and
 * {@code metadata.version}, and the whole file. With {@code pin}, a skill of another version
 * fails start-up ({@code discovery: verify}) and every fetch. Extends {@link OperationSpec} to
 * reuse {@code name}, {@code description} and consumed {@code outputParameters}; the description
 * is local, never copied from the upstream.</p>
 */
public class McpClientSkillSpec extends OperationSpec {

    /** Scheme of the skill files of SEP-2640. */
    public static final String SCHEME = "skill://";

    /** The entry file of a skill. */
    public static final String SKILL_FILE = "SKILL.md";

    private volatile String uri;
    private volatile String pin;

    public McpClientSkillSpec() {
        super();
    }

    /** @return the declared URI of the skill's {@code SKILL.md}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    /** @return the URI a fetch reads: the declared one, else {@code skill://<name>/SKILL.md} */
    @JsonIgnore
    public String skillUri() {
        return uri != null ? uri : SCHEME + getName() + "/" + SKILL_FILE;
    }

    /** @return the version the upstream must serve ({@code metadata.version}), or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPin() {
        return pin;
    }

    public void setPin(String pin) {
        this.pin = pin;
    }
}
