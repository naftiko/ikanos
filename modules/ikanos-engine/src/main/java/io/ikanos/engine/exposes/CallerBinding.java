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

import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Who may come back for what a call left behind: a run that waits for input, its handle, a hosted
 * file. It is the owner the authentication names (issuer and subject, see
 * {@link io.ikanos.engine.exposes.mcp.AgentIdentityResolver#ownerOf}) and, for an entry that
 * reaches a consumed adapter with {@code propagation: exchange} (#1631), the token too: the same
 * authorized party, and scopes that include those of the token the call started with. What such a
 * call obtained depends on that token, and its finished steps are restored, not run again.
 *
 * <p>A binding is a text: the owner alone, or the owner, a line break and a JSON array of the
 * party and the scopes. An owner is a JSON array on one line, so the two forms never mix. It never
 * holds the token.</p>
 */
public final class CallerBinding {

    private static final char SEPARATOR = '\n';

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private CallerBinding() {
    }

    /**
     * The binding of a call to the token it came with.
     *
     * @param owner  the owner the authentication names
     * @param caller the caller, or {@code null} without a validated token: the owner alone then
     */
    public static String of(String owner, LiveCaller caller) {
        if (caller == null) {
            return owner;
        }
        ArrayNode token = MAPPER.createArrayNode().add(caller.authorizedParty());
        new TreeSet<>(caller.scopes()).forEach(token::add);
        return owner + SEPARATOR + token;
    }

    /**
     * Whether a request may come back for what is bound to {@code bound}.
     *
     * @param bound     the binding of the call that left it
     * @param presented the binding of the request to its own token ({@link #of})
     */
    public static boolean admits(String bound, String presented) {
        if (!owner(bound).equals(owner(presented))) {
            return false;
        }
        if (bound.indexOf(SEPARATOR) < 0) {
            return true;
        }
        if (presented.indexOf(SEPARATOR) < 0) {
            return false;
        }
        JsonNode started = token(bound);
        JsonNode returning = token(presented);
        return started.get(0).equals(returning.get(0))
                && scopes(returning).containsAll(scopes(started));
    }

    /** @return the owner of a binding, without the token */
    public static String owner(String binding) {
        int end = binding.indexOf(SEPARATOR);
        return end < 0 ? binding : binding.substring(0, end);
    }

    private static JsonNode token(String binding) {
        return MAPPER.readTree(binding.substring(binding.indexOf(SEPARATOR) + 1));
    }

    private static Set<String> scopes(JsonNode token) {
        Set<String> scopes = new HashSet<>();
        for (int i = 1; i < token.size(); i++) {
            scopes.add(token.get(i).asString());
        }
        return scopes;
    }
}
