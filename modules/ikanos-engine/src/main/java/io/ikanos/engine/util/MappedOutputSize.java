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
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

import io.ikanos.validation.BinarySize;
/**
 * Bounds the result a call builds from its mappings.
 *
 * <p>Many entries (written by hand, or expanded from mapping sets: paths times uses) can each
 * place a large upstream value under their own target: the same node when the entry selects the
 * whole answer ({@code $}), or a copy of it when it selects a field path. Either way the result,
 * its shaped copy and its serialized form grow with every placement. A {@link Budget} is charged
 * each value as it is placed, before the next one is resolved, and fails the call once the result
 * passes {@link BinarySize#DEFAULT_MAX_BINARY_SIZE_BYTES} (the bound a consumed MCP response is
 * held to) plus twice the size of the outputs the entries read, so a large upstream answer mapped
 * once is not refused.</p>
 */
public final class MappedOutputSize {

    /** The most characters a mapped result may add beyond twice the outputs it reads. */
    public static final long MAX_CHARS = BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    /** Saturation of a size, far above any bound, so sums never overflow. */
    private static final long CAP = Long.MAX_VALUE / 4;

    private MappedOutputSize() {
    }

    /**
     * Starts the budget of one mapped result.
     *
     * @param what what builds the result, for the message
     * @param sources the outputs its entries read (more can be added with
     *        {@link Budget#read})
     * @return a fresh budget bounded by {@link #MAX_CHARS}
     */
    public static Budget budget(String what, JsonNode... sources) {
        return budget(what, MAX_CHARS, sources);
    }

    static Budget budget(String what, long max, JsonNode... sources) {
        Budget budget = new Budget(what, max);
        for (JsonNode source : sources) {
            budget.read(source);
        }
        return budget;
    }

    /**
     * The running size of one mapped result. Not thread-safe: one budget per call.
     */
    public static final class Budget {

        private final String what;
        private final long max;
        private final Set<JsonNode> sources = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<JsonNode, Long> known = new IdentityHashMap<>();
        private long total;
        private long limit = -1;

        private Budget(String what, long max) {
            this.what = what;
            this.max = max;
        }

        /**
         * Records an output the entries read: the result may hold twice its size beyond the
         * bound.
         */
        public void read(JsonNode source) {
            if (source != null && sources.add(source)) {
                limit = -1;
            }
        }

        /**
         * Charges a value placed in the result, counted as often as it is placed.
         *
         * @throws TooLargeException once the result passes its limit
         */
        public void charge(JsonNode placed) {
            charge(sizeOf(placed, known));
        }

        /**
         * Charges {@code characters} of the result, such as the key a value is placed under.
         *
         * @throws TooLargeException once the result passes its limit
         */
        public void charge(long characters) {
            total = Math.min(CAP, total + characters);
            if (total <= max) {
                return;
            }
            if (limit < 0) {
                // Computed once the result passes the bound, then again only when an entry
                // reads another output
                Set<JsonNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                long read = 0;
                for (JsonNode source : sources) {
                    read = Math.min(CAP, read + distinctSizeOf(source, seen));
                }
                limit = Math.min(CAP, max + 2 * read);
            }
            if (total > limit) {
                throw new TooLargeException(new IOException(what + " would be more than "
                        + limit + " characters: its mappings place the same values under too"
                        + " many targets. Map fewer targets, or select a smaller value"));
            }
        }
    }

    /** Thrown by a {@link Budget} once the mapped result passes its limit. */
    public static final class TooLargeException extends UncheckedIOException {

        private static final long serialVersionUID = 1L;

        TooLargeException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * About how many characters the distinct nodes of {@code node} serialize to: each container
     * counted once, however often the tree references it.
     */
    static long distinctSizeOf(JsonNode node, Set<JsonNode> seen) {
        if (node == null || !node.isContainer()) {
            return sizeOf(node, Map.of());
        }
        if (!seen.add(node)) {
            return 0;
        }
        long total = 2;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                total = Math.min(CAP, total + member.getKey().length() + 4
                        + distinctSizeOf(member.getValue(), seen));
            }
        } else {
            for (JsonNode element : node) {
                total = Math.min(CAP, total + 1 + distinctSizeOf(element, seen));
            }
        }
        return total;
    }

    /**
     * About how many characters {@code node} serializes to, counting a node as often as the
     * tree references it. Each container is measured once, in {@code known}, so a node placed
     * under many targets costs one walk.
     */
    static long sizeOf(JsonNode node, Map<JsonNode, Long> known) {
        if (node == null) {
            return 4;
        }
        if (!node.isContainer()) {
            return node.isString() ? node.asString().length() + 2L : node.toString().length();
        }
        Long size = known.get(node);
        if (size != null) {
            return size;
        }
        long total = 2;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                total = Math.min(CAP,
                        total + member.getKey().length() + 4 + sizeOf(member.getValue(), known));
            }
        } else {
            for (JsonNode element : node) {
                total = Math.min(CAP, total + 1 + sizeOf(element, known));
            }
        }
        known.put(node, total);
        return total;
    }
}
