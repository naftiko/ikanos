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
package io.ikanos.engine.util;

import java.io.IOException;
import java.util.IdentityHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Bounds the result a call builds from its mappings.
 *
 * <p>A mapping writes the node it selects under its target without copying it, so many entries
 * (written by hand, or expanded from mapping sets: paths times uses) can place one large upstream
 * value under thousands of targets. The tree stays small, but its serialized form, and any deep
 * copy of it, grows with every reference. {@link #require} measures that form before anything
 * copies or serializes it, each node once, and fails the call past
 * {@link BinarySize#DEFAULT_MAX_BINARY_SIZE_BYTES}, the bound a consumed MCP response is held
 * to, when the result repeats its nodes: more than twice the size of its distinct nodes. A large
 * upstream answer mapped once is not refused.</p>
 */
public final class MappedOutputSize {

    /** The most characters a call's mapped result may serialize to. */
    public static final long MAX_CHARS = BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    private MappedOutputSize() {
    }

    /**
     * Fails when {@code result} would serialize to more than {@link #MAX_CHARS} characters.
     *
     * @param result the mapped result, before it is shaped or serialized
     * @param what what built it, for the message
     * @throws IOException when the result is too large
     */
    public static void require(JsonNode result, String what) throws IOException {
        require(result, what, MAX_CHARS);
    }

    static void require(JsonNode result, String what, long max) throws IOException {
        long size = sizeOf(result, new IdentityHashMap<>(), max + 1);
        // A large answer mapped once (or twice) is not an amplification: only a result that
        // repeats its own nodes more than that is refused
        if (size > max && size > 2 * distinctSizeOf(result,
                java.util.Collections.newSetFromMap(new IdentityHashMap<>()))) {
            throw new IOException(what + " would be more than " + max + " characters: its"
                    + " mappings place the same values under too many targets. Map fewer"
                    + " targets, or select a smaller value");
        }
    }

    /**
     * About how many characters the distinct nodes of {@code node} serialize to: each container
     * counted once, however often the tree references it.
     */
    static long distinctSizeOf(JsonNode node, java.util.Set<JsonNode> seen) {
        if (node == null || !node.isContainer()) {
            return sizeOf(node, Map.of(), Long.MAX_VALUE);
        }
        if (!seen.add(node)) {
            return 0;
        }
        long total = 2;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                total += member.getKey().length() + 4 + distinctSizeOf(member.getValue(), seen);
            }
        } else {
            for (JsonNode element : node) {
                total += 1 + distinctSizeOf(element, seen);
            }
        }
        return total;
    }

    /**
     * About how many characters {@code node} serializes to, counting a node as often as the
     * tree references it, and at most {@code cap}. Each container is measured once, in
     * {@code known}, so a node shared by many targets costs one walk.
     */
    static long sizeOf(JsonNode node, Map<JsonNode, Long> known, long cap) {
        if (node == null) {
            return 4;
        }
        if (!node.isContainer()) {
            return Math.min(node.isString() ? node.asString().length() + 2
                    : node.toString().length(), cap);
        }
        Long size = known.get(node);
        if (size != null) {
            return size;
        }
        long total = 2;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                if (total >= cap) {
                    break;
                }
                total += member.getKey().length() + 4 + sizeOf(member.getValue(), known, cap);
            }
        } else {
            for (JsonNode element : node) {
                if (total >= cap) {
                    break;
                }
                total += 1 + sizeOf(element, known, cap);
            }
        }
        total = Math.min(total, cap);
        known.put(node, total);
        return total;
    }
}
